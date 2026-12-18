package com.filemanager.app.device

import com.filemanager.app.FileClassifier
import com.filemanager.app.storage.CancelToken
import com.filemanager.app.storage.Capabilities
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.OfflineState
import com.filemanager.app.storage.StorageException
import com.filemanager.app.storage.StorageInfo
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.StorageProvider
import com.filemanager.app.storage.WriteSession
import java.io.InputStream

/** Whether a paired device can be used right now. */
enum class LinkState { UNKNOWN, CONNECTING, CONNECTED, UNREACHABLE }

/** Supplies a working [RpcClient] for one paired device, connecting (or reconnecting) when needed. */
fun interface ClientSource { fun client(): RpcClient }

/**
 * A paired phone or tablet as a storage location: browse, search, open (streamed in ranges) and copy out. Read-only by design: the
 * protocol has no write message, so nothing here can change the other phone. Ids are the relative path on that phone.
 */
class RemoteDeviceProvider(
    val device: TrustedDevice,
    private val source: ClientSource
) : StorageProvider {
    override val id: String = idFor(device.deviceId)
    override val label: String = device.name
    override val kind = LocationKind.DEVICE
    override val rootId: String = ""

    private val caps = Capabilities.READ_ONLY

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
        isHidden = e.hidden, capabilities = caps, relativePath = e.path, offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true
    )

    private fun parentOf(path: String): String? = if (path.isEmpty()) null else path.substringBeforeLast('/', "")

    override fun getItem(itemId: String): StorageItem? {
        if (itemId.isEmpty()) return StorageItem(id, "", null, device.name, true, capabilities = caps, offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true)
        return try {
            item(EntryCodec.decode(rpc(Rpc.STAT, mapOf("path" to itemId)).body).first(), null)
        } catch (e: StorageException) { if (e.kind == StorageException.Kind.NOT_FOUND) null else throw e }
    }

    override fun listChildren(parentId: String): List<StorageItem> {
        val out = ArrayList<StorageItem>()
        var from = 0L
        while (true) {
            val r = rpc(Rpc.LIST, mapOf("path" to parentId, "from" to from.toString()))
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
     * A small preview of a picture or video on the other phone, or null when it has none or is an older File Manager that cannot make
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
            chain += StorageItem(id, acc, parentOf(acc), name, true, capabilities = caps, offlineState = OfflineState.REMOTE_ONLY, sourceLabel = device.name, isVirtual = true)
        }
        return chain
    }

    private fun readOnly(): Nothing = throw StorageException(StorageException.Kind.UNSUPPORTED, "${device.name} can be browsed and copied from, not changed")
    override fun openWrite(parentId: String, name: String, mime: String?, modifiedAt: Long): WriteSession = readOnly()
    override fun createDirectory(parentId: String, name: String): StorageItem = readOnly()
    override fun rename(itemId: String, newName: String): StorageItem = readOnly()
    override fun delete(itemId: String) = readOnly()

    companion object {
        /** Fetches the next chunk of a file while the reader is still busy with the one before. */
        private val prefetcher = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "uv-read-ahead").apply { isDaemon = true } }
        const val PREFIX = "dev:"
        /** How long a folder listing or a size is waited for. A device that is on answers in well under a second; one that has gone away is reported after this. */
        const val LIST_TIMEOUT_MS = 15_000L
        /** A chunk of a file is 256 kB; over a slow Wi-Fi it can take a few seconds. */
        const val READ_TIMEOUT_MS = 30_000L
        fun idFor(deviceId: String) = PREFIX + deviceId
    }
}
