package com.personalserver.app.commonstorage

import com.personalserver.app.device.Frame
import com.personalserver.app.device.PeerIdentity
import com.personalserver.app.device.RequestHandler
import com.personalserver.app.device.Rpc
import com.personalserver.app.device.RpcClient
import com.personalserver.app.device.TrustStore
import com.personalserver.app.device.Wire
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.StorageException
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object CsMsg {
    const val MANIFEST = 64
    const val MANIFEST_R = 65
    const val READ = 66
    const val READ_R = 67
    const val PUT_BEGIN = 68
    const val PUT_BEGIN_R = 69
    const val PUT_DATA = 70
    const val PUT_DATA_R = 71
    const val PUT_END = 72
    const val PUT_END_R = 73
    const val PAGE = 2500
    const val CHUNK = 256 * 1024
}

/** What to do about one path, decided from the two manifests alone (no I/O), so every rule can be tested exhaustively. */
sealed class SyncAction(val path: String) {
    class Pull(val remote: CsEntry) : SyncAction(remote.path)
    class Push(val local: CsEntry) : SyncAction(local.path)
    class Conflict(val local: CsEntry, val remote: CsEntry) : SyncAction(local.path)
    class Same(val local: CsEntry) : SyncAction(local.path)
}

object SyncPlanner {
    fun plan(local: Map<String, CsEntry>, remote: Map<String, CsEntry>): List<SyncAction> {
        val out = ArrayList<SyncAction>()
        for (path in (local.keys + remote.keys).sorted()) {
            val l = local[path]; val r = remote[path]
            when {
                l == null && r != null -> if (!r.deleted) out += SyncAction.Pull(r)           // a tombstone for something never seen here needs nothing
                r == null && l != null -> if (!l.deleted) out += SyncAction.Push(l)
                l != null && r != null -> when (l.vv.compare(r.vv)) {
                    Order.EQUAL -> out += SyncAction.Same(l)
                    Order.AFTER -> out += SyncAction.Push(l)
                    Order.BEFORE -> out += SyncAction.Pull(r)
                    Order.CONCURRENT -> out += SyncAction.Conflict(l, r)
                }
            }
        }
        // Folders and files first (parents before children), deletions last and deepest first, so a folder is only removed once it is empty.
        fun entryOf(a: SyncAction) = when (a) { is SyncAction.Pull -> a.remote; is SyncAction.Push -> a.local; is SyncAction.Conflict -> a.local; is SyncAction.Same -> a.local }
        return out.sortedWith(compareBy<SyncAction> { if (entryOf(it).deleted) 2 else if (entryOf(it).isDir) 0 else 1 }
            .thenBy { if (entryOf(it).deleted) -it.path.length else it.path.length }.thenBy { it.path })
    }

    /** Which side keeps the name in a real conflict: the newer file, ties broken by hash so both phones agree. */
    fun remoteWins(l: CsEntry, r: CsEntry): Boolean = compareValuesBy(r, l, { it.mtime }, { it.hash }) > 0
}

/** Answers Common Storage requests from a paired device that takes part in Common Storage. */
class CsHandler(private val engine: CommonEngine, private val trust: TrustStore, private val enabled: () -> Boolean = { true }) : RequestHandler {

    private class Upload(val entry: CsEntry, val partial: File, val from: String, var written: Long = 0, val started: Long = System.currentTimeMillis())
    private val uploads = ConcurrentHashMap<String, Upload>()

    override fun handles(type: Int) = type in CsMsg.MANIFEST..CsMsg.PUT_END_R

    override fun handle(request: Frame, peer: PeerIdentity): Frame {
        if (!enabled() || trust.get(peer.deviceId)?.commonStorage != true) throw StorageException(StorageException.Kind.DENIED, "Not part of Common Storage")
        return when (request.type) {
            CsMsg.MANIFEST -> {
                val from = request.long("from", 0).coerceAtLeast(0).toInt()
                if (from == 0) engine.scan() else engine.scanIfStale()
                val all = engine.snapshot()
                val to = minOf(all.size, from + CsMsg.PAGE)
                Frame(CsMsg.MANIFEST_R, fields = mapOf("next" to (if (to < all.size) to.toString() else ""), "total" to all.size.toString()),
                    body = CsCodec.encode(if (from >= all.size) emptyList() else all.subList(from, to)))
            }
            CsMsg.READ -> Frame(CsMsg.READ_R, body = engine.readChunk(request["path"].orEmpty(), request.long("offset", 0), request.long("length", CsMsg.CHUNK.toLong()).coerceAtMost(CsMsg.CHUNK.toLong()).toInt()))
            CsMsg.PUT_BEGIN -> begin(request, peer)
            CsMsg.PUT_DATA -> data(request, peer)
            CsMsg.PUT_END -> end(request, peer)
            else -> throw StorageException(StorageException.Kind.UNSUPPORTED, "Unknown request")
        }
    }

    private fun reply(type: Int, vararg fields: Pair<String, String>) = Frame(type, fields = mapOf(*fields))

    private fun begin(request: Frame, peer: PeerIdentity): Frame {
        expireOldUploads()
        val e = CsCodec.decode(request.body).singleOrNull() ?: throw StorageException(StorageException.Kind.INVALID, "One entry expected")
        engine.checkPath(e.path)
        engine.scanIfStale()
        when (engine.classify(e)) {
            Incoming.SKIP -> return reply(CsMsg.PUT_BEGIN_R, "result" to "skip")
            Incoming.STALE -> return reply(CsMsg.PUT_BEGIN_R, "result" to "stale")
            Incoming.ACCEPT -> Unit
        }
        if (e.deleted || e.isDir) return reply(CsMsg.PUT_BEGIN_R, "result" to resultOf(engine.installMeta(e, peer.deviceId)))
        val here = engine.entry(e.path)
        if (here != null && here.isFile && here.hash == e.hash && here.size == e.size) return reply(CsMsg.PUT_BEGIN_R, "result" to resultOf(engine.installMeta(e, peer.deviceId)))
        engine.findLocalContent(e.hash, e.size)?.let { source ->
            val partial = engine.newPartial()
            Files.copy(source.toPath(), partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return reply(CsMsg.PUT_BEGIN_R, "result" to resultOf(engine.installFile(e, partial, peer.deviceId).also { if (it != Installed.DONE) partial.delete() }))
        }
        if (!engine.hasSpaceFor(e.size)) { engine.setPaused(e.path, true); throw StorageException(StorageException.Kind.NO_SPACE, "Not enough free space on this phone") }
        if (uploads.size >= MAX_UPLOADS) throw StorageException(StorageException.Kind.IO, "Too many transfers at once")
        val token = UUID.randomUUID().toString()
        uploads[token] = Upload(e, engine.newPartial(), peer.deviceId)
        return reply(CsMsg.PUT_BEGIN_R, "result" to "need", "token" to token)
    }

    private fun resultOf(i: Installed) = when (i) { Installed.DONE -> "ok"; Installed.STALE -> "stale"; Installed.BAD_CONTENT -> "bad"; Installed.NO_SPACE -> "nospace" }

    private fun upload(request: Frame, peer: PeerIdentity): Upload {
        val u = uploads[request["token"].orEmpty()] ?: throw StorageException(StorageException.Kind.NOT_FOUND, "Unknown transfer")
        if (u.from != peer.deviceId) throw StorageException(StorageException.Kind.DENIED, "Not your transfer")
        return u
    }

    private fun data(request: Frame, peer: PeerIdentity): Frame {
        val u = upload(request, peer)
        synchronized(u) {
            if (request.long("offset", -1) != u.written) throw StorageException(StorageException.Kind.INVALID, "Out of order")
            if (u.written + request.body.size > u.entry.size) throw StorageException(StorageException.Kind.INVALID, "More data than announced")
            FileOutputStream(u.partial, true).use { it.write(request.body) }
            u.written += request.body.size
        }
        return reply(CsMsg.PUT_DATA_R, "written" to u.written.toString())
    }

    private fun end(request: Frame, peer: PeerIdentity): Frame {
        val u = upload(request, peer)
        uploads.remove(request["token"])
        val result = synchronized(u) {
            if (u.written != u.entry.size) { u.partial.delete(); "bad" }
            else engine.installFile(u.entry, u.partial, peer.deviceId).also { if (it != Installed.DONE) u.partial.delete() }.let { resultOf(it) }
        }
        return reply(CsMsg.PUT_END_R, "result" to result)
    }

    private fun expireOldUploads() {
        val limit = System.currentTimeMillis() - 10 * 60_000L
        uploads.entries.removeIf { (_, u) -> (u.started < limit).also { if (it) u.partial.delete() } }
    }

    companion object { const val MAX_UPLOADS = 16 }
}

class SyncReport {
    var pulled = 0; var pushed = 0; var conflicts = 0; var deletions = 0; var unchanged = 0; var paused = 0; var bytes = 0L
    val failed = mutableListOf<String>()
    var cancelled = false
    val didAnything: Boolean get() = pulled + pushed + conflicts + deletions > 0
    override fun toString() = "pulled=$pulled pushed=$pushed conflicts=$conflicts deletions=$deletions unchanged=$unchanged paused=$paused failed=${failed.size}"
}

class SyncProgress(val done: Int, val total: Int, val current: String)

/** One synchronisation with one paired device, driven from this side: pull what is newer there, push what is newer here, keep both on conflict. */
class CommonSync(private val engine: CommonEngine, private val rpc: RpcClient, private val peerId: String) {

    private var report = SyncReport()
    private lateinit var cancel: CancelToken

    fun run(cancelToken: CancelToken = CancelToken(), progress: (SyncProgress) -> Unit = {}): SyncReport {
        report = SyncReport(); cancel = cancelToken
        engine.scan()
        val remote = fetchManifest()
        val local = engine.snapshot().associateBy { it.path }
        val plan = SyncPlanner.plan(local, remote)
        plan.forEachIndexed { i, action ->
            if (cancel.cancelled) { report.cancelled = true; return@forEachIndexed }
            progress(SyncProgress(i, plan.size, action.path.substringAfterLast('/')))
            try { execute(action) }
            catch (e: StorageException) {
                if (e.kind == StorageException.Kind.OFFLINE) throw e
                if (e.kind == StorageException.Kind.NO_SPACE) { report.paused++; engine.setPaused(action.path, true) } else report.failed += action.path
            }
        }
        engine.purgeTombstones()
        return report
    }

    private fun fetchManifest(): Map<String, CsEntry> {
        val out = LinkedHashMap<String, CsEntry>()
        var from = 0L
        while (true) {
            val r = rpc.call(CsMsg.MANIFEST, mapOf("from" to from.toString()))
            for (e in CsCodec.decode(r.body)) if (engine.validPath(e.path)) out[e.path] = e
            val next = r["next"]?.toLongOrNull() ?: break
            if (next <= from) break
            from = next
        }
        return out
    }

    private fun execute(a: SyncAction) {
        when (a) {
            is SyncAction.Same -> { engine.markSynced(a.path, a.local.vv, peerId); report.unchanged++ }
            is SyncAction.Pull -> pull(a.remote, a.remote.path)
            is SyncAction.Push -> push(a.local)
            is SyncAction.Conflict -> conflict(a.local, a.remote)
        }
    }

    // ---- Pull --------------------------------------------------------------------------------------------

    private fun pull(entry: CsEntry, sourcePath: String) {
        if (engine.classify(entry) != Incoming.ACCEPT) return
        if (entry.deleted || entry.isDir) {
            if (engine.installMeta(entry, peerId) == Installed.DONE) { if (entry.deleted) report.deletions++ else report.pulled++ } else report.failed += entry.path
            return
        }
        val here = engine.entry(entry.path)
        if (here != null && here.isFile && here.hash == entry.hash && here.size == entry.size) {
            if (engine.installMeta(entry, peerId) == Installed.DONE) report.unchanged++
            return
        }
        val partial = engine.newPartial()
        try {
            val reuse = engine.findLocalContent(entry.hash, entry.size)
            if (reuse != null) Files.copy(reuse.toPath(), partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
            else {
                if (!engine.hasSpaceFor(entry.size)) { engine.setPaused(entry.path, true); report.paused++; return }
                download(sourcePath, entry, partial)
            }
            when (engine.installFile(entry, partial, peerId)) {
                Installed.DONE -> report.pulled++
                Installed.STALE -> report.failed += entry.path
                Installed.BAD_CONTENT -> report.failed += entry.path      // the file changed on the other phone while it was being copied: next round
                Installed.NO_SPACE -> { engine.setPaused(entry.path, true); report.paused++ }
            }
        } finally { partial.delete() }
    }

    private fun download(sourcePath: String, entry: CsEntry, partial: File) {
        FileOutputStream(partial).use { out ->
            var offset = 0L
            while (offset < entry.size) {
                if (cancel.cancelled) throw StorageException(StorageException.Kind.CANCELLED, "Cancelled")
                val chunk = rpc.call(CsMsg.READ, mapOf("path" to sourcePath, "offset" to offset.toString(), "length" to minOf(CsMsg.CHUNK.toLong(), entry.size - offset).toString())).body
                if (chunk.isEmpty()) break
                out.write(chunk); offset += chunk.size; report.bytes += chunk.size
            }
        }
    }

    // ---- Push --------------------------------------------------------------------------------------------

    private fun push(entry: CsEntry) {
        val begin = rpc.call(CsMsg.PUT_BEGIN, body = CsCodec.encode(listOf(entry)))
        when (begin["result"]) {
            "ok" -> { done(entry) ; if (entry.deleted) report.deletions++ else report.pushed++ }
            "skip" -> engine.markSynced(entry.path, entry.vv, peerId)
            "stale" -> report.failed += entry.path
            "need" -> {
                val token = begin["token"].orEmpty()
                var offset = 0L
                while (offset < entry.size) {
                    if (cancel.cancelled) throw StorageException(StorageException.Kind.CANCELLED, "Cancelled")
                    val chunk = engine.readChunk(entry.path, offset, minOf(CsMsg.CHUNK.toLong(), entry.size - offset).toInt())
                    if (chunk.isEmpty()) break
                    rpc.call(CsMsg.PUT_DATA, mapOf("token" to token, "offset" to offset.toString()), chunk)
                    offset += chunk.size; report.bytes += chunk.size
                }
                val end = rpc.call(CsMsg.PUT_END, mapOf("token" to token))
                if (end["result"] == "ok") { done(entry); report.pushed++ } else report.failed += entry.path
            }
            else -> report.failed += entry.path
        }
    }

    private fun done(entry: CsEntry) = engine.markSynced(entry.path, entry.vv, peerId)

    // ---- Conflict ----------------------------------------------------------------------------------------

    private fun merged(l: CsEntry, r: CsEntry) = l.vv.merge(r.vv).bump(engine.selfId)

    private fun conflict(l: CsEntry, r: CsEntry) {
        when {
            l.deleted && r.deleted -> {
                val m = r.copy(vv = merged(l, r), author = engine.selfName)
                if (engine.installMeta(m, peerId) == Installed.DONE) push(engine.entry(m.path) ?: m)
            }
            l.deleted != r.deleted -> {
                // Someone edited what someone else deleted: the edit is kept.
                if (l.deleted) { val m = r.copy(vv = merged(l, r)); pull(m, r.path); engine.entry(m.path)?.takeIf { it.isFile }?.let { push(it) } }
                else { updateLocal(l, r)?.let { push(it) } }
            }
            l.isDir && r.isDir -> updateLocal(l, r)?.let { push(it) }
            l.isDir != r.isDir -> report.failed += l.path        // a file on one phone, a folder on the other: left alone, reported
            l.hash == r.hash -> updateLocal(l, r)?.let { push(it) }
            else -> {
                report.conflicts++
                if (SyncPlanner.remoteWins(l, r)) {
                    // Their file keeps the name; ours is kept next to it.
                    val copy = engine.moveLocalToConflict(l)
                    pull(r.copy(vv = merged(l, r)), r.path)
                    push(copy)
                    engine.entry(l.path)?.takeIf { it.isFile && it.hash == r.hash }?.let { push(it) }
                } else {
                    // Our file keeps the name; theirs is copied here under the conflict name and pushed back so it survives on their phone too.
                    val cpath = engine.conflictPath(l.path, r.author, r.hash)
                    val theirs = r.copy(path = cpath, vv = VersionVector.EMPTY.bump(engine.selfId))
                    pull(theirs, r.path)
                    engine.entry(cpath)?.takeIf { it.isFile }?.let { push(it) }
                    updateLocal(l, r)?.let { push(it) }
                }
            }
        }
    }

    /** Gives [l] a version that has seen the other phone's history too, so the next push is a plain "newer". */
    private fun updateLocal(l: CsEntry, r: CsEntry): CsEntry? {
        if (engine.replaceEntry(l, l.copy(vv = merged(l, r)))) return engine.entry(l.path)
        report.failed += l.path
        return null
    }
}
