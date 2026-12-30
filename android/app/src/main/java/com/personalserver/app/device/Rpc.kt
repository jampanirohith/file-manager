package com.personalserver.app.device

import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.StorageProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Message types of the file protocol (the secure channel itself uses 1-4 and 127). Common Storage sync uses 64 and up. */
object Rpc {
    const val PING = 16
    const val PONG = 17
    const val LIST = 32
    const val LIST_R = 33
    const val STAT = 34
    const val STAT_R = 35
    const val READ = 36
    const val READ_R = 37
    const val SPACE = 38
    const val SPACE_R = 39
    const val SEARCH = 40
    const val SEARCH_R = 41
    /** A small preview picture of one file (a phone with an older Personal Server answers "Unknown request"). */
    const val THUMB = 42
    const val THUMB_R = 43

    /**
     * Changes: a new folder, a new name, a new place, removal, and a file sent in pieces. Every one of them is refused
     * unless the owner of the receiving device allowed changes from the sending device (see [TrustedDevice.mayChange]); a device with an
     * older Personal Server answers "Unknown request", so a sender never changes anything it was not clearly allowed to.
     */
    const val MKDIR = 44
    const val MKDIR_R = 45
    const val RENAME = 46
    const val RENAME_R = 47
    const val DELETE = 48
    const val DELETE_R = 49
    const val MOVE = 50
    const val MOVE_R = 51
    const val PUT = 52
    const val PUT_R = 53

    /** The last message type of the file protocol; everything from [LIST] up to here is answered by [FileRequestHandler]. */
    const val LAST = PUT_R

    const val MAX_CHUNK = 256 * 1024
    const val PAGE = 1500
}

/** One row of a remote listing. */
class RemoteEntry(val name: String, val isDirectory: Boolean, val size: Long, val modifiedAt: Long, val hidden: Boolean, val path: String = "")

object EntryCodec {
    fun encode(entries: List<RemoteEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(entries.size)
            for (e in entries) {
                d.writeByte((if (e.isDirectory) 1 else 0) or (if (e.hidden) 2 else 0))
                d.writeLong(e.size); d.writeLong(e.modifiedAt)
                val n = e.name.toByteArray(); val p = e.path.toByteArray()
                d.writeShort(n.size); d.write(n)
                d.writeShort(p.size); d.write(p)
            }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): List<RemoteEntry> {
        try {
            val d = DataInputStream(ByteArrayInputStream(bytes))
            val n = d.readInt()
            if (n < 0 || n > 20_000) throw WireException("Bad entry count")
            val out = ArrayList<RemoteEntry>(n)
            repeat(n) {
                val flags = d.readUnsignedByte()
                val size = d.readLong(); val mtime = d.readLong()
                val name = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }.toString(Charsets.UTF_8)
                val path = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }.toString(Charsets.UTF_8)
                out += RemoteEntry(name, flags and 1 != 0, size, mtime, flags and 2 != 0, path)
            }
            return out
        } catch (e: java.io.EOFException) { throw WireException("Truncated listing") }
    }
}

/** What a host lets paired devices see. Paths are relative with `/` separators; "" is the root. Implementations must never leave their root. */
interface HostFiles {
    fun list(path: String): List<RemoteEntry>
    fun stat(path: String): RemoteEntry
    fun read(path: String, offset: Long, length: Int): ByteArray
    /** Total and free bytes of the storage that holds [path] (the whole phone for the root); -1 when unknown. */
    fun space(path: String = ""): Pair<Long, Long>
    fun search(path: String, query: String, limit: Int): List<RemoteEntry>
    /** A small JPEG preview of the file at [path], or null when there is none. */
    fun thumbnail(path: String, maxPx: Int): ByteArray? = null

    // ---- Changes. Only ever called after the owner allowed them for the asking device (see FileRequestHandler). -----------

    /** Whether this host can change anything at all; a read-only host leaves the defaults below, which refuse. */
    val canChange: Boolean get() = false
    /** True when [path] lists this phone's storages (internal storage, SD card) rather than files: nothing can be made or removed there. */
    fun listsStorages(path: String): Boolean = false
    fun mkdir(parent: String, name: String): RemoteEntry = noChanges()
    fun rename(path: String, newName: String): RemoteEntry = noChanges()
    fun move(path: String, newParent: String): RemoteEntry = noChanges()
    /** Removes [path]. Returns true when it went to a bin it can be restored from, false when it is gone for good. */
    fun delete(path: String): Boolean = noChanges()
    /** Starts a new file: nothing is visible under [name] until [HostUpload.commit]. [size] is what the sender says it will send (-1 when unknown). */
    fun beginUpload(parent: String, name: String, modifiedAt: Long, size: Long): HostUpload = noChanges()
}

internal fun noChanges(): Nothing = throw StorageException(StorageException.Kind.UNSUPPORTED, "This device can't be changed")

/** A file being received. [abort] leaves no trace; [commit] makes it appear and returns it. */
interface HostUpload {
    fun write(bytes: ByteArray)
    fun commit(): RemoteEntry
    fun abort()
}

/** Where a delete goes on the receiving phone: its Recently deleted bin. Returns false when the item cannot be put there. */
fun interface HostTrash { fun trash(provider: StorageProvider, item: StorageItem): Boolean }

/** Makes a small JPEG preview of a file on this phone (picture, video frame, album art). Android-only, so the app supplies it. */
fun interface ThumbMaker { fun make(file: java.io.File, maxPx: Int): ByteArray? }

/** Exposes a [StorageProvider] (the phone's internal storage) read-only. Its item ids must be `rootId` plus the relative path. */
class ProviderHostFiles(
    private val provider: StorageProvider,
    private val hiddenTop: Set<String> = setOf(".PersonalServer", ".UniversalFiles", ".FileManager"),
    private val thumbs: ThumbMaker? = null,
    private val trash: HostTrash? = null
) : HostFiles {

    private fun check(path: String): String {
        if (path.contains('\u0000') || path.contains('\\')) throw StorageException(StorageException.Kind.INVALID, "Bad path")
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) throw StorageException(StorageException.Kind.INVALID, "Bad path")
        if (segments.firstOrNull() in hiddenTop) throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        return segments.joinToString("/")
    }

    private fun idOf(rel: String) = if (rel.isEmpty()) provider.rootId else provider.rootId.trimEnd('/') + "/" + rel

    private fun relOf(item: StorageItem): String = item.itemId.removePrefix(provider.rootId.trimEnd('/')).trimStart('/')

    private fun entry(item: StorageItem) = RemoteEntry(item.name, item.isDirectory, item.size, item.modifiedAt, item.isHidden, relOf(item))

    override fun list(path: String): List<RemoteEntry> {
        val rel = check(path)
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        if (!item.isDirectory) throw StorageException(StorageException.Kind.INVALID, "Not a folder")
        return provider.listChildren(item.itemId).filter { it.name !in hiddenTop || rel.isNotEmpty() }.map(::entry)
    }

    override fun stat(path: String): RemoteEntry {
        val rel = check(path)
        return entry(provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found"))
    }

    override fun read(path: String, offset: Long, length: Int): ByteArray {
        val rel = check(path)
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        if (item.isDirectory) throw StorageException(StorageException.Kind.INVALID, "That is a folder")
        if (offset < 0 || length < 0) throw StorageException(StorageException.Kind.INVALID, "Bad range")
        val want = minOf(length, Rpc.MAX_CHUNK)
        provider.openRange(item.itemId, offset, want.toLong()).use { input ->
            val out = ByteArrayOutputStream(want)
            val buf = ByteArray(32 * 1024)
            while (out.size() < want) {
                val n = input.read(buf, 0, minOf(buf.size, want - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    override fun space(path: String): Pair<Long, Long> = provider.info()?.let { it.total to it.free } ?: (-1L to -1L)

    override fun thumbnail(path: String, maxPx: Int): ByteArray? {
        val maker = thumbs ?: return null
        val rel = check(path)
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        if (item.isDirectory) return null
        val file = provider.localFile(item.itemId) ?: return null
        return maker.make(file, maxPx.coerceIn(48, 512))
    }

    override fun search(path: String, query: String, limit: Int): List<RemoteEntry> {
        val rel = check(path)
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        return provider.search(item.itemId, query, limit.coerceIn(1, 500), CancelToken()).filter { relOf(it).split('/').firstOrNull() !in hiddenTop }.map(::entry)
    }

    // ---- Changes ----------------------------------------------------------------------------------------------

    override val canChange: Boolean get() = true

    private fun folder(path: String): StorageItem {
        val rel = check(path)
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        if (!item.isDirectory) throw StorageException(StorageException.Kind.INVALID, "Not a folder")
        return item
    }

    /** A name that is allowed for a new child of [parentRel]: a plain name, and never the app's own hidden folder at the top. */
    private fun childName(parentRel: String, name: String): String {
        LocalStorageProvider.checkName(name)
        if (parentRel.isEmpty() && name in hiddenTop) throw StorageException(StorageException.Kind.INVALID, "That name can't be used")
        return name
    }

    /** An existing file or folder that is not the root of this storage. */
    private fun existing(path: String): Pair<String, StorageItem> {
        val rel = check(path)
        if (rel.isEmpty()) throw StorageException(StorageException.Kind.INVALID, "A whole storage can't be changed")
        val item = provider.getItem(idOf(rel)) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        return rel to item
    }

    override fun mkdir(parent: String, name: String): RemoteEntry {
        val dir = folder(parent)
        return entry(provider.createDirectory(dir.itemId, childName(relOf(dir), name)))
    }

    override fun rename(path: String, newName: String): RemoteEntry {
        val (rel, item) = existing(path)
        val parentRel = rel.substringBeforeLast('/', "")
        return entry(provider.rename(item.itemId, childName(parentRel, newName)))
    }

    override fun move(path: String, newParent: String): RemoteEntry {
        val (rel, item) = existing(path)
        val target = folder(newParent)
        // A top-level name that belongs to the app can never be the destination of a move either.
        childName(relOf(target), item.name)
        if (rel.substringBeforeLast('/', "") == relOf(target)) return entry(item)
        return entry(provider.move(item.itemId, target.itemId))
    }

    override fun delete(path: String): Boolean {
        val (_, item) = existing(path)
        if (trash?.trash(provider, item) == true) return true
        provider.delete(item.itemId)
        return false
    }

    override fun beginUpload(parent: String, name: String, modifiedAt: Long, size: Long): HostUpload {
        val dir = folder(parent)
        val clean = childName(relOf(dir), name)
        if (provider.listChildren(dir.itemId).any { it.name.equals(clean, ignoreCase = true) }) throw StorageException(StorageException.Kind.EXISTS, "\"$clean\" already exists")
        if (size > 0) {
            val free = provider.info()?.free ?: -1L
            if (free in 0 until size) throw StorageException(StorageException.Kind.NO_SPACE, "Not enough free space for ${com.personalserver.app.storage.PathUtil.formatSize(size)}")
        }
        val session = provider.openWrite(dir.itemId, clean, null, modifiedAt)
        return object : HostUpload {
            override fun write(bytes: ByteArray) {
                try { session.stream.write(bytes) } catch (e: java.io.IOException) {
                    val m = e.message.orEmpty()
                    throw StorageException(if (m.contains("ENOSPC") || m.contains("No space")) StorageException.Kind.NO_SPACE else StorageException.Kind.IO, if (m.contains("ENOSPC") || m.contains("No space")) "Not enough free space" else "Couldn't write the file", e)
                }
            }
            override fun commit(): RemoteEntry = entry(session.commit())
            override fun abort() = session.abort()
        }
    }
}

/** Something that answers one family of requests from a paired device. */
interface RequestHandler {
    fun handles(type: Int): Boolean
    /** Returns the answer (its id is set by the caller). Throw [StorageException] to send an error. */
    fun handle(request: Frame, peer: PeerIdentity): Frame
}

/**
 * The files that are being received from paired devices right now, one entry per upload, so the pieces of one file arriving as separate
 * messages land in the same place. An upload that stops getting pieces is cancelled after [idleMs] and leaves nothing behind.
 */
class UploadBook(private val clock: () -> Long = System::currentTimeMillis, private val idleMs: Long = 120_000L, private val maxPerDevice: Int = 4) {
    class Entry(val deviceId: String, val upload: HostUpload) {
        @Volatile var written = 0L
        @Volatile var touched = 0L
    }
    private val open = ConcurrentHashMap<String, Entry>()

    fun begin(deviceId: String, key: String, start: () -> HostUpload): Entry {
        sweep()
        if (open.containsKey(key)) throw StorageException(StorageException.Kind.INVALID, "That upload is already open")
        if (open.values.count { it.deviceId == deviceId } >= maxPerDevice) throw StorageException(StorageException.Kind.INVALID, "Too many files are being sent at once")
        val entry = Entry(deviceId, start()).also { it.touched = clock() }
        open[key] = entry
        return entry
    }

    fun get(key: String): Entry? = open[key]

    fun finish(key: String) { open.remove(key) }

    fun abort(key: String) { open.remove(key)?.let { try { it.upload.abort() } catch (_: Exception) { } } }

    fun abortFor(deviceId: String) { open.entries.filter { it.value.deviceId == deviceId }.forEach { abort(it.key) } }

    fun abortAll() { open.keys.toList().forEach { abort(it) } }

    /** Cancels every upload that has been quiet for too long. */
    fun sweep() {
        val now = clock()
        open.entries.filter { now - it.value.touched > idleMs }.forEach { abort(it.key) }
    }

    val count: Int get() = open.size
}

/**
 * Answers file requests from [files]. Reading is always allowed for a paired device while this phone shares; changing is allowed only for
 * a device [mayChange] says yes to (the owner's switch). A refused change tells [onChangeAsked], so the owner can be asked right away,
 * and answers with [RemoteErrors.CHANGES_OFF].
 */
class FileRequestHandler(
    private val files: HostFiles,
    private val mayChange: (PeerIdentity) -> Boolean = { false },
    private val onChangeAsked: (PeerIdentity) -> Unit = { },
    private val uploads: UploadBook = UploadBook()
) : RequestHandler {
    override fun handles(type: Int) = type in Rpc.LIST..Rpc.LAST || type == Rpc.PING

    /** "write=1": this device may change files here. "write=ask": it could, once the owner allows it. Missing: nothing here can be changed. */
    private fun writeField(peer: PeerIdentity, path: String): Map<String, String> {
        val top = if (path.isEmpty() && files.listsStorages(path)) mapOf("top" to "1") else emptyMap()
        return when {
            !files.canChange -> emptyMap()
            mayChange(peer) -> mapOf("write" to "1") + top
            else -> mapOf("write" to "ask") + top
        }
    }

    private fun requireChange(peer: PeerIdentity) {
        if (!files.canChange) throw StorageException(StorageException.Kind.UNSUPPORTED, "This device can't be changed")
        if (!mayChange(peer)) {
            try { onChangeAsked(peer) } catch (_: Exception) { }
            throw StorageException(StorageException.Kind.DENIED, RemoteErrors.CHANGES_OFF)
        }
    }

    private fun entryReply(type: Int, e: RemoteEntry, extra: Map<String, String> = emptyMap()) = Frame(type, fields = extra, body = EntryCodec.encode(listOf(e)))

    override fun handle(request: Frame, peer: PeerIdentity): Frame = when (request.type) {
        Rpc.PING -> Frame(Rpc.PONG)
        Rpc.LIST -> {
            val all = files.list(request["path"].orEmpty())
            val from = request.long("from", 0).coerceIn(0, all.size.toLong()).toInt()
            val to = minOf(all.size, from + Rpc.PAGE)
            Frame(Rpc.LIST_R, fields = mapOf("total" to all.size.toString(), "next" to (if (to < all.size) to.toString() else "")) + writeField(peer, request["path"].orEmpty().trim('/')), body = EntryCodec.encode(all.subList(from, to)))
        }
        Rpc.STAT -> Frame(Rpc.STAT_R, fields = writeField(peer, request["path"].orEmpty().trim('/')), body = EntryCodec.encode(listOf(files.stat(request["path"].orEmpty()))))
        Rpc.READ -> Frame(Rpc.READ_R, body = files.read(request["path"].orEmpty(), request.long("offset", 0), request.long("length", Rpc.MAX_CHUNK.toLong()).coerceAtMost(Rpc.MAX_CHUNK.toLong()).toInt()))
        Rpc.SPACE -> files.space(request["path"].orEmpty()).let { Frame(Rpc.SPACE_R, fields = mapOf("total" to it.first.toString(), "free" to it.second.toString())) }
        Rpc.THUMB -> Frame(Rpc.THUMB_R, body = files.thumbnail(request["path"].orEmpty(), request.long("px", 160).toInt()) ?: Wire.EMPTY)
        Rpc.SEARCH -> Frame(Rpc.SEARCH_R, body = EntryCodec.encode(files.search(request["path"].orEmpty(), request["q"].orEmpty(), request.long("limit", 200).toInt())))
        Rpc.MKDIR -> { requireChange(peer); entryReply(Rpc.MKDIR_R, files.mkdir(request["path"].orEmpty(), request["name"].orEmpty())) }
        Rpc.RENAME -> { requireChange(peer); entryReply(Rpc.RENAME_R, files.rename(request["path"].orEmpty(), request["name"].orEmpty())) }
        Rpc.MOVE -> { requireChange(peer); entryReply(Rpc.MOVE_R, files.move(request["path"].orEmpty(), request["to"].orEmpty())) }
        Rpc.DELETE -> { requireChange(peer); Frame(Rpc.DELETE_R, fields = mapOf("trashed" to if (files.delete(request["path"].orEmpty())) "1" else "0")) }
        Rpc.PUT -> put(request, peer)
        else -> throw StorageException(StorageException.Kind.UNSUPPORTED, "Unknown request")
    }

    /**
     * One piece of a file. The first piece (offset 0) opens the file, every piece must follow the one before it exactly, and the piece
     * marked last makes the file appear under its name and answers with it. Anything that goes wrong removes the half-written file.
     */
    private fun put(request: Frame, peer: PeerIdentity): Frame {
        requireChange(peer)
        val id = request["id"].orEmpty()
        if (id.isEmpty() || id.length > 64 || id.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) throw StorageException(StorageException.Kind.INVALID, "Bad upload id")
        val key = peer.deviceId + "/" + id
        if (request["abort"] == "1") { uploads.abort(key); return Frame(Rpc.PUT_R) }
        uploads.sweep()
        val offset = request.long("offset", 0)
        val entry = if (offset == 0L) {
            uploads.begin(peer.deviceId, key) { files.beginUpload(request["path"].orEmpty(), request["name"].orEmpty(), request.long("mtime", 0), request.long("size", -1)) }
        } else uploads.get(key) ?: throw StorageException(StorageException.Kind.INVALID, "That upload is not open")
        synchronized(entry) {
            try {
                if (entry.written != offset) throw StorageException(StorageException.Kind.INVALID, "A piece of the file arrived out of order")
                if (request.body.size > Rpc.MAX_CHUNK) throw StorageException(StorageException.Kind.INVALID, "Piece too large")
                if (request.body.isNotEmpty()) entry.upload.write(request.body)
                entry.written += request.body.size
                entry.touched = System.currentTimeMillis()
                if (request["last"] == "1") {
                    val done = entry.upload.commit()
                    uploads.finish(key)
                    return entryReply(Rpc.PUT_R, done, mapOf("written" to entry.written.toString()))
                }
            } catch (t: Throwable) { uploads.abort(key); throw t }
        }
        return Frame(Rpc.PUT_R, fields = mapOf("written" to entry.written.toString()))
    }
}

/**
 * Stands in for [FileRequestHandler] while this phone is not sharing its files. The session can still be open (Common Storage needs it),
 * so a paired phone that tries to browse would otherwise get a meaningless "Unknown request". It gets the reason instead.
 */
class SharingOffHandler(
    /** Called when a paired device asks for file contents (not for a ping or a size), so this phone can ask its owner whether to allow it. */
    private val onAsked: (PeerIdentity) -> Unit = { }
) : RequestHandler {
    override fun handles(type: Int) = type in Rpc.LIST..Rpc.LAST || type == Rpc.PING

    override fun handle(request: Frame, peer: PeerIdentity): Frame {
        if (request.type == Rpc.PING) return Frame(Rpc.PONG)
        if (request.type != Rpc.SPACE) try { onAsked(peer) } catch (_: Exception) { }
        throw StorageException(StorageException.Kind.DENIED, RemoteErrors.NOT_SHARING)
    }
}

/** Turns what another phone answers into a sentence that says what to do about it. Pure, so every case is tested. */
object RemoteErrors {
    /** What a phone that is not sharing answers with. Part of the protocol: older phones never send it. */
    const val NOT_SHARING = "not-sharing"

    /** What a phone answers a change with when its owner has not allowed changes from the asking device. Added in 3.7. */
    const val CHANGES_OFF = "changes-off"

    private const val FIX = "open Personal Server, go to Settings, Devices, and turn on \"Make this device available\"."
    private const val ASKING = "If Personal Server is open on it, it is asking its owner now: tap Allow there, then try again. Otherwise, on it, "

    fun explain(e: StorageException, deviceName: String): StorageException = when {
        e.kind == StorageException.Kind.DENIED && e.message == CHANGES_OFF ->
            StorageException(StorageException.Kind.DENIED, "$deviceName doesn't allow this device to change its files yet. If Personal Server is open on $deviceName it is asking now: tap Allow there, then try again. Otherwise, on $deviceName open Settings, Devices, tap this device and choose \"Allow changes\".", e)
        e.kind == StorageException.Kind.DENIED && e.message == NOT_SHARING ->
            StorageException(StorageException.Kind.DENIED, "$deviceName isn't sharing its files yet. $ASKING$FIX", e)
        // A phone with an older Personal Server answers a file request it cannot serve with this wording.
        e.kind == StorageException.Kind.UNSUPPORTED && e.message == "Unknown request" ->
            StorageException(StorageException.Kind.DENIED, "$deviceName isn't sharing its files yet, or runs an older Personal Server. On $deviceName, $FIX", e)
        else -> e
    }
}

/** Serves one authenticated session until it ends: each request runs on a small pool, so a slow read never blocks a listing. */
object HostLoop {
    private val pool = Executors.newCachedThreadPool(Daemons.factory("uv-host"))

    fun serve(session: SecureSession, handlers: List<RequestHandler>) = serve(session) { handlers }

    /** [handlers] is asked on every request, so what a session may do can change while it is open (sharing turned on or off). */
    fun serve(session: SecureSession, handlers: () -> List<RequestHandler>) {
        val inFlight = java.util.concurrent.Semaphore(8)
        try {
            while (session.isOpen) {
                val request = session.receive()
                val handler = handlers().firstOrNull { it.handles(request.type) }
                if (handler == null) { reply(session, request.id, error(StorageException(StorageException.Kind.UNSUPPORTED, "Unknown request"))); continue }
                inFlight.acquire()
                pool.execute {
                    try {
                        val answer = try { handler.handle(request, session.peer) } catch (e: StorageException) { error(e) } catch (e: Exception) { error(StorageException(StorageException.Kind.IO, "Request failed", e)) }
                        reply(session, request.id, answer)
                    } finally { inFlight.release() }
                }
            }
        } catch (_: ChannelException) {
        } finally { session.close() }
    }

    private fun reply(session: SecureSession, id: Int, frame: Frame) {
        try { session.send(Frame(frame.type, id, frame.fields, frame.body)) } catch (_: ChannelException) { }
    }

    fun error(e: StorageException) = Frame(SecureChannel.T_ERROR, fields = mapOf("kind" to e.kind.name, "msg" to (e.message ?: "Failed").take(500)))
}

/** The calling side of the protocol over one session. Several calls may be in flight at once; answers are matched by id. */
class RpcClient(private val session: SecureSession, keepAliveMs: Long = 20_000) : Closeable {
    private val pending = ConcurrentHashMap<Int, ArrayBlockingQueue<Frame>>()
    private val ids = AtomicInteger(1)
    @Volatile private var failed: Throwable? = null

    val isOpen: Boolean get() = failed == null && session.isOpen
    val peer: PeerIdentity get() = session.peer

    private val reader = Thread({
        try {
            while (true) {
                val f = session.receive()
                pending.remove(f.id)?.offer(f)
            }
        } catch (e: Throwable) {
            failed = e
            session.close()
            pending.values.forEach { it.offer(Frame(SecureChannel.T_ERROR, fields = mapOf("kind" to "OFFLINE", "msg" to "The device is not reachable"))) }
        }
    }, "uv-rpc-reader").apply { isDaemon = true; start() }

    private val pinger = Thread({
        try {
            while (isOpen) {
                Thread.sleep(keepAliveMs)
                if (isOpen) call(Rpc.PING, timeoutMs = 10_000)
            }
        } catch (_: Exception) { }
    }, "uv-rpc-ping").apply { isDaemon = true; start() }

    fun call(type: Int, fields: Map<String, String> = emptyMap(), body: ByteArray = Wire.EMPTY, timeoutMs: Long = 30_000): Frame {
        if (!isOpen) throw StorageException(StorageException.Kind.OFFLINE, "The device is not reachable")
        val id = (ids.getAndIncrement() and 0x7FFFFFFF).coerceAtLeast(1)
        val box = ArrayBlockingQueue<Frame>(1)
        pending[id] = box
        try {
            try { session.send(Frame(type, id, fields, body)) } catch (e: ChannelException) { throw StorageException(StorageException.Kind.OFFLINE, "The device is not reachable", e) }
            val answer = box.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw StorageException(StorageException.Kind.OFFLINE, "The device did not answer")
            if (answer.type == SecureChannel.T_ERROR) {
                val kind = StorageException.Kind.values().firstOrNull { it.name == answer["kind"] } ?: StorageException.Kind.IO
                throw StorageException(kind, answer["msg"] ?: "Failed")
            }
            return answer
        } finally { pending.remove(id) }
    }

    override fun close() { failed = failed ?: IOException("closed"); session.close() }
}
