package com.personalserver.app.device

import com.personalserver.app.FileClassifier
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.OfflineState
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageInfo
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.WriteSession
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Whether a paired device can be used right now. */
enum class LinkState { UNKNOWN, CONNECTING, CONNECTED, UNREACHABLE }

/** Supplies a working [RpcClient] for one paired device, connecting (or reconnecting) when needed. */
fun interface ClientSource { fun client(): RpcClient }

/**
 * Whether the other device lets this one change its files, as that device last said (it says so with every listing).
 * [YES]: allowed. [ASK]: this version of Personal Server can be changed, but its owner has not allowed it yet (a change asks them).
 * [NO]: it cannot be changed from here (an older Personal Server, or nothing there can be changed). [UNKNOWN]: not asked yet.
 */
enum class ChangeState(val code: String) {
    UNKNOWN(""), NO("no"), ASK("ask"), YES("1");

    /** Whether change actions are offered: when the owner has not allowed them yet, they are still tried, which asks the owner. */
    val offersChanges: Boolean get() = this == YES || this == ASK

    companion object { fun of(code: String?): ChangeState = values().firstOrNull { it.code == code && it != UNKNOWN } ?: UNKNOWN }
}

/**
 * A paired phone or tablet as a storage location: browse, search, open (streamed in ranges), copy out and, when its owner allows it,
 * change: new folders, rename, move, delete (to that device's Recently deleted) and files sent to it. What the other device allows is
 * learned from its listings ([changeState]) and remembered through [onChangeLearned], so the right buttons show before the first
 * listing of a new session. Ids are the relative path on that phone.
 */
class RemoteDeviceProvider(
    val device: TrustedDevice,
    initialChange: ChangeState = ChangeState.UNKNOWN,
    private val onChangeLearned: (ChangeState) -> Unit = { },
    private val source: ClientSource
) : StorageProvider {
    /** Compatibility: a provider that remembers nothing (tests and the older call shape). */
    constructor(device: TrustedDevice, source: ClientSource) : this(device, ChangeState.UNKNOWN, { }, source)

    override val id: String = idFor(device.deviceId)
    override val label: String = device.name
    override val kind = LocationKind.DEVICE
    override val rootId: String = ""
    override val resumable: Boolean get() = true

    /** What the other device said last about changes. Read-only until it says otherwise. */
    @Volatile var changeState: ChangeState = initialChange
        private set

    /** True when the other device's root lists its storages (internal storage, SD card): nothing can be made or removed at that level. */
    @Volatile private var rootListsStorages: Boolean? = null

    private val caps: Capabilities get() = if (changeState.offersChanges) Capabilities.FULL else Capabilities.READ_ONLY

    private fun learn(frame: Frame, path: String) {
        val state = when (frame["write"]) { "1" -> ChangeState.YES; "ask" -> ChangeState.ASK; else -> ChangeState.NO }
        setChange(state)
        if (path.isEmpty()) rootListsStorages = frame["top"] == "1"
    }

    private fun setChange(state: ChangeState) {
        if (changeState == state) return
        changeState = state
        try { onChangeLearned(state) } catch (_: Exception) { }
    }

    /** The names a phone gave its storages ("Internal storage", "SD card"), by the key that starts every path inside them. */
    private val storageNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var previewsUnsupported = false

    private fun client() = source.client()

    /** One request to the other phone; its answer is turned into a sentence that says what to do (for example, that it is not sharing yet). */
    private fun rpc(type: Int, fields: Map<String, String> = emptyMap(), timeoutMs: Long = LIST_TIMEOUT_MS): Frame =
        try { client().call(type, fields, timeoutMs = timeoutMs) } catch (e: StorageException) { throw RemoteErrors.explain(e, device.name) }

    private fun item(e: RemoteEntry, parent: String?): StorageItem {
        // A top-level folder is either a storage of that phone (a name like "SD card" for the key in its path) or an ordinary folder.
        if (e.isDirectory && e.path.isNotEmpty() && '/' !in e.path) storageNames[e.path] = e.name
        return build(e, parent)
    }

    private fun build(e: RemoteEntry, parent: String?) = StorageItem(
        storageId = id, itemId = e.path, parentId = parent ?: parentOf(e.path), name = e.name.ifEmpty { device.name }, isDirectory = e.isDirectory,
        size = if (e.isDirectory) -1 else e.size, modifiedAt = e.modifiedAt, mime = if (e.isDirectory) null else FileClassifier.mimeForName(e.name),
        isHidden = e.hidden, capabilities = capsFor(e.path, e.isDirectory), relativePath = e.path, offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true
    )

    private fun parentOf(path: String): String? = if (path.isEmpty()) null else path.substringBeforeLast('/', "")

    /** Where a phone lists its storages, the storages themselves can't be renamed, moved or removed, and nothing can be made beside them. */
    /** What a folder of that device allows right now, as last learned from it (no request is made). */
    fun folderCapabilities(path: String): Capabilities = capsFor(path, true)

    private fun capsFor(path: String, isDirectory: Boolean): Capabilities {
        val all = caps
        if (all == Capabilities.READ_ONLY) return all
        if (path.isEmpty()) return if (rootListsStorages == false) all else Capabilities.READ_ONLY
        return if (isDirectory && '/' !in path && rootListsStorages != false) all - Capability.RENAME - Capability.DELETE - Capability.MOVE else all
    }

    override fun getItem(itemId: String): StorageItem? {
        if (itemId.isEmpty()) return StorageItem(id, "", null, device.name, true, capabilities = capsFor("", true), offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true)
        return try {
            val r = rpc(Rpc.STAT, mapOf("path" to itemId))
            learn(r, itemId)
            item(EntryCodec.decode(r.body).first(), null)
        } catch (e: StorageException) { if (e.kind == StorageException.Kind.NOT_FOUND) null else throw e }
    }

    override fun listChildren(parentId: String): List<StorageItem> {
        val out = ArrayList<StorageItem>()
        var from = 0L
        while (true) {
            val r = rpc(Rpc.LIST, mapOf("path" to parentId, "from" to from.toString()))
            if (from == 0L) learn(r, parentId)
            out += EntryCodec.decode(r.body).map { item(it, parentId) }
            val next = r["next"]?.toLongOrNull() ?: break
            if (next <= from) break
            from = next
        }
        return out
    }

    override fun info(): StorageInfo? = try {
        val r = rpc(Rpc.SPACE)
        StorageInfo(r.long("total"), r.long("free"), device.name)
    } catch (e: StorageException) { null }

    /**
     * A small preview of a picture or video on the other phone, or null when it has none or is an older Personal Server that cannot make
     * one. Throws only when the phone cannot be reached, so the loader knows to stop asking for a while.
     */
    override fun thumbnail(itemId: String, maxPx: Int): ByteArray? {
        if (previewsUnsupported || itemId.isEmpty()) return null
        return try {
            rpc(Rpc.THUMB, mapOf("path" to itemId, "px" to maxPx.toString()), timeoutMs = 15_000).body.takeIf { it.isNotEmpty() }
        } catch (e: StorageException) {
            when (e.kind) {
                StorageException.Kind.UNSUPPORTED -> { previewsUnsupported = true; null }
                StorageException.Kind.NOT_FOUND, StorageException.Kind.INVALID -> null
                else -> throw e
            }
        }
    }

    override fun openRead(itemId: String): InputStream = RangeStream(itemId, 0, Long.MAX_VALUE)

    override fun openRange(itemId: String, offset: Long, length: Long): InputStream = RangeStream(itemId, offset, length)

    /**
     * Reads a file chunk by chunk. While the caller works through one chunk the next is already being fetched, so a player reading
     * straight on never waits a round trip per chunk; a seek simply drops the chunk that was fetched ahead.
     */
    private inner class RangeStream(private val path: String, start: Long, private val length: Long) : InputStream() {
        private var position = start
        private val end = if (length == Long.MAX_VALUE) Long.MAX_VALUE else start + length
        private var chunk = ByteArray(0)
        private var index = 0
        private var eof = false
        private var closed = false
        private var ahead: java.util.concurrent.Future<ByteArray>? = null
        private var aheadAt = -1L

        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw java.io.IOException("Closed")
            if (len == 0) return 0
            if (index >= chunk.size && !fill()) return -1
            val n = minOf(len, chunk.size - index)
            System.arraycopy(chunk, index, b, off, n)
            index += n
            return n
        }

        private fun fetch(at: Long, want: Long): ByteArray = rpc(Rpc.READ, mapOf("path" to path, "offset" to at.toString(), "length" to want.toString()), timeoutMs = READ_TIMEOUT_MS).body

        private fun fill(): Boolean {
            if (eof || position >= end) return false
            val want = minOf(Rpc.MAX_CHUNK.toLong(), end - position)
            val pending = ahead
            val data = if (pending != null && aheadAt == position) {
                ahead = null
                try { pending.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause as? StorageException ?: StorageException(StorageException.Kind.IO, "Read failed", e) }
            } else {
                ahead?.cancel(true); ahead = null
                fetch(position, want)
            }
            if (data.isEmpty()) { eof = true; return false }
            chunk = data; index = 0; position += data.size
            if (data.size < want) { eof = true; return true }
            // Sequential reading: ask for the following chunk now.
            if (position < end && length > Rpc.MAX_CHUNK) {
                val at = position
                val next = minOf(Rpc.MAX_CHUNK.toLong(), end - at)
                aheadAt = at
                ahead = prefetcher.submit<ByteArray> { fetch(at, next) }
            }
            return true
        }

        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            val inChunk = (chunk.size - index).toLong()
            if (n <= inChunk) { index += n.toInt(); return n }
            val target = minOf(end, position + (n - inChunk))
            val moved = (target - position) + inChunk
            position = target; chunk = ByteArray(0); index = 0
            ahead?.cancel(true); ahead = null
            return moved
        }

        override fun close() { closed = true; ahead?.cancel(true); ahead = null; chunk = ByteArray(0) }
    }

    override fun search(rootItemId: String, query: String, limit: Int, cancel: CancelToken): List<StorageItem> =
        EntryCodec.decode(rpc(Rpc.SEARCH, mapOf("path" to rootItemId, "q" to query, "limit" to limit.toString())).body).map { item(it, null) }

    override fun pathChain(itemId: String): List<StorageItem> {
        val chain = ArrayList<StorageItem>()
        chain += getItem("")!!
        val segments = itemId.split('/').filter { it.isNotEmpty() }
        // The first folder of a path is the phone's storage key ("phone", "vol-ABCD-1234"); its name is what the phone called it.
        if (segments.isNotEmpty() && storageNames[segments[0]] == null) {
            try { listChildren("") } catch (_: StorageException) { }
        }
        var acc = ""
        for ((index, seg) in segments.withIndex()) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            val name = if (index == 0) storageNames[seg] ?: seg else seg
            chain += StorageItem(id, acc, parentOf(acc), name, true, capabilities = capsFor(acc, true), offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true)
        }
        return chain
    }

    // ---- Changes -------------------------------------------------------------------------------------

    /**
     * One change request. An older Personal Server does not know the message at all; a newer one may refuse because its owner has not allowed
     * changes from this device yet, which is remembered so the buttons stay offered and the next try asks again.
     */
    private fun change(type: Int, fields: Map<String, String>, body: ByteArray = Wire.EMPTY, timeoutMs: Long = CHANGE_TIMEOUT_MS): Frame =
        try { client().call(type, fields, body, timeoutMs) } catch (e: StorageException) {
            if (e.kind == StorageException.Kind.UNSUPPORTED && (e.message == "Unknown request" || e.message == "This device can't be changed")) {
                setChange(ChangeState.NO)
                throw StorageException(StorageException.Kind.UNSUPPORTED, "${device.name} can be browsed and copied from, but its Personal Server is too old to be changed from here. Update Personal Server on ${device.name}.", e)
            }
            if (e.kind == StorageException.Kind.DENIED && e.message == RemoteErrors.CHANGES_OFF) setChange(ChangeState.ASK)
            throw RemoteErrors.explain(e, device.name)
        }

    private fun entryOf(r: Frame): StorageItem {
        setChange(ChangeState.YES)
        return item(EntryCodec.decode(r.body).first(), null)
    }

    override fun createDirectory(parentId: String, name: String): StorageItem =
        entryOf(change(Rpc.MKDIR, mapOf("path" to parentId, "name" to name)))

    override fun rename(itemId: String, newName: String): StorageItem =
        entryOf(change(Rpc.RENAME, mapOf("path" to itemId, "name" to newName)))

    override fun move(itemId: String, newParentId: String): StorageItem =
        entryOf(change(Rpc.MOVE, mapOf("path" to itemId, "to" to newParentId)))

    override fun delete(itemId: String) {
        change(Rpc.DELETE, mapOf("path" to itemId))
        setChange(ChangeState.YES)
    }

    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession = RemoteUpload(parentId, name, modifiedAt)

    /** Thrown out of the output stream so the copy loop (which can only see I/O errors there) reports what really went wrong. */
    class UploadFailed(val reason: StorageException) : IOException(reason.message, reason)

    /**
     * A file being sent to the other device in 256 kB pieces, one after another: the next piece leaves only after the other device
     * has stored the one before, so nothing is ever held in memory beyond one piece. Nothing shows under the name over there until
     * [commit]; [abort] (or a failure) removes what was sent.
     */
    private inner class RemoteUpload(private val parent: String, private val name: String, private val modifiedAt: Long) : WriteSession {
        private val uploadId = UUID.randomUUID().toString().replace("-", "")
        private val buffer = java.io.ByteArrayOutputStream(Rpc.MAX_CHUNK)
        private var offset = 0L
        private var opened = false
        private var finished = false
        private var broken: StorageException? = null

        override val stream: OutputStream = object : OutputStream() {
            override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                broken?.let { throw UploadFailed(it) }
                var at = off
                var left = len
                while (left > 0) {
                    val n = minOf(left, Rpc.MAX_CHUNK - buffer.size())
                    buffer.write(b, at, n)
                    at += n; left -= n
                    if (buffer.size() >= Rpc.MAX_CHUNK) {
                        try { send(last = false) } catch (e: StorageException) { broken = e; throw UploadFailed(e) }
                    }
                }
            }
        }

        private fun send(last: Boolean): Frame {
            val body = buffer.toByteArray()
            buffer.reset()
            val fields = HashMap<String, String>()
            fields["id"] = uploadId
            fields["offset"] = offset.toString()
            if (offset == 0L) { fields["path"] = parent; fields["name"] = name; fields["mtime"] = modifiedAt.toString() }
            if (last) fields["last"] = "1"
            val reply = change(Rpc.PUT, fields, body, READ_TIMEOUT_MS)
            opened = true
            offset += body.size
            return reply.also { if (last) finished = true }
        }

        override fun commit(): StorageItem {
            broken?.let { throw it }
            val reply = try { send(last = true) } catch (e: StorageException) { broken = e; throw e }
            return entryOf(reply)
        }

        override fun abort() {
            if (finished || !opened) { buffer.reset(); finished = true; return }
            finished = true
            buffer.reset()
            // Best effort: the other device also removes a half-sent file by itself when no more pieces arrive.
            try { client().call(Rpc.PUT, mapOf("id" to uploadId, "abort" to "1"), timeoutMs = 5_000) } catch (_: Exception) { }
        }
    }

    companion object {
        /** Fetches the next chunk of a file while the reader is still busy with the one before. */
        private val prefetcher = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "uv-read-ahead").apply { isDaemon = true } }
        const val PREFIX = "dev:"
        /** How long a folder listing or a size is waited for. A device that is on answers in well under a second; one that has gone away is reported after this. */
        const val LIST_TIMEOUT_MS = 15_000L
        /** A chunk of a file is 256 kB; over a slow Wi-Fi it can take a few seconds. */
        const val READ_TIMEOUT_MS = 30_000L
        /** A new folder, a rename, a removal: each is one quick request over there (a big folder moved to the bin can take a moment). */
        const val CHANGE_TIMEOUT_MS = 60_000L
        fun idFor(deviceId: String) = PREFIX + deviceId
    }
}
