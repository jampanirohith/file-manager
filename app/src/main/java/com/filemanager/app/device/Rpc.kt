package com.filemanager.app.device

import com.filemanager.app.storage.CancelToken
import com.filemanager.app.storage.StorageException
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.StorageProvider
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
    /** A small preview picture of one file (added in 3.4; a phone with an older File Manager answers "Unknown request"). */
    const val THUMB = 42
    const val THUMB_R = 43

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
}

/** Makes a small JPEG preview of a file on this phone (picture, video frame, album art). Android-only, so the app supplies it. */
fun interface ThumbMaker { fun make(file: java.io.File, maxPx: Int): ByteArray? }

/** Exposes a [StorageProvider] (the phone's internal storage) read-only. Its item ids must be `rootId` plus the relative path. */
class ProviderHostFiles(
    private val provider: StorageProvider,
    private val hiddenTop: Set<String> = setOf(".UniversalFiles"),
    private val thumbs: ThumbMaker? = null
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
}

/** Something that answers one family of requests from a paired device. */
interface RequestHandler {
    fun handles(type: Int): Boolean
    /** Returns the answer (its id is set by the caller). Throw [StorageException] to send an error. */
    fun handle(request: Frame, peer: PeerIdentity): Frame
}

/** Answers file requests from [files]. Read-only by construction: there is no write message in the protocol. */
class FileRequestHandler(private val files: HostFiles) : RequestHandler {
    override fun handles(type: Int) = type in Rpc.LIST..Rpc.THUMB_R || type == Rpc.PING

    override fun handle(request: Frame, peer: PeerIdentity): Frame = when (request.type) {
        Rpc.PING -> Frame(Rpc.PONG)
        Rpc.LIST -> {
            val all = files.list(request["path"].orEmpty())
            val from = request.long("from", 0).coerceIn(0, all.size.toLong()).toInt()
            val to = minOf(all.size, from + Rpc.PAGE)
            Frame(Rpc.LIST_R, fields = mapOf("total" to all.size.toString(), "next" to (if (to < all.size) to.toString() else "")), body = EntryCodec.encode(all.subList(from, to)))
        }
        Rpc.STAT -> Frame(Rpc.STAT_R, body = EntryCodec.encode(listOf(files.stat(request["path"].orEmpty()))))
        Rpc.READ -> Frame(Rpc.READ_R, body = files.read(request["path"].orEmpty(), request.long("offset", 0), request.long("length", Rpc.MAX_CHUNK.toLong()).coerceAtMost(Rpc.MAX_CHUNK.toLong()).toInt()))
        Rpc.SPACE -> files.space(request["path"].orEmpty()).let { Frame(Rpc.SPACE_R, fields = mapOf("total" to it.first.toString(), "free" to it.second.toString())) }
        Rpc.THUMB -> Frame(Rpc.THUMB_R, body = files.thumbnail(request["path"].orEmpty(), request.long("px", 160).toInt()) ?: Wire.EMPTY)
        Rpc.SEARCH -> Frame(Rpc.SEARCH_R, body = EntryCodec.encode(files.search(request["path"].orEmpty(), request["q"].orEmpty(), request.long("limit", 200).toInt())))
        else -> throw StorageException(StorageException.Kind.UNSUPPORTED, "Unknown request")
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
    override fun handles(type: Int) = type in Rpc.LIST..Rpc.THUMB_R || type == Rpc.PING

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

    private const val FIX = "open File Manager, go to Settings, Devices, and turn on \"Make this device available\"."
    private const val ASKING = "If File Manager is open on it, it is asking its owner now: tap Allow there, then try again. Otherwise, on it, "

    fun explain(e: StorageException, deviceName: String): StorageException = when {
        e.kind == StorageException.Kind.DENIED && e.message == NOT_SHARING ->
            StorageException(StorageException.Kind.DENIED, "$deviceName isn't sharing its files yet. $ASKING$FIX", e)
        // A phone with an older File Manager answers a file request it cannot serve with this wording.
        e.kind == StorageException.Kind.UNSUPPORTED && e.message == "Unknown request" ->
            StorageException(StorageException.Kind.DENIED, "$deviceName isn't sharing its files yet, or runs an older File Manager. On $deviceName, $FIX", e)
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
