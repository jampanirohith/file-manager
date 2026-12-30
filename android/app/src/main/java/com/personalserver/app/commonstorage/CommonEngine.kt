package com.personalserver.app.commonstorage

import com.personalserver.app.device.Crypto
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.SyncState
import com.personalserver.app.storage.TrashStore
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class Incoming { ACCEPT, SKIP, STALE }
enum class Installed { DONE, STALE, BAD_CONTENT, NO_SPACE }

class ScanResult(val changed: Int, val deleted: Int, val skipped: Int)

object Hashing {
    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return Crypto.hex(md.digest())
    }
}

/**
 * This device's copy of Common Storage: a folder, the version-vector entry of everything in it, and the rules for changing either.
 *
 * - [scan] finds what the user changed in the folder and records it (a bumped vector, a new hash, or a tombstone for a deleted path).
 * - [classify] / [installFile] / [installMeta] apply what another device sends, only when it is strictly newer than what is here.
 * - Files are written to a hidden partial file, checked against the SHA-256 in the entry, then renamed into place: a dropped connection,
 *   a crash or a changed source never leaves half a file under a real name.
 * - Deleted or replaced files go to the recycle bin ([trash]) for 30 days instead of vanishing; tombstones are kept 30 days too.
 *
 * Every change to the table happens under one lock, and the table is saved atomically after each batch.
 */
class CommonEngine(
    root: File,
    private val trash: TrashStore?,
    val selfId: String,
    var selfName: String,
    private val store: CsMetaStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    val lowSpaceReserve: Long = 200L * 1024 * 1024,
    private val settleMs: Long = 2000L
) {
    val root: File = root.apply { mkdirs() }.canonicalFile
    private val lock = ReentrantLock()
    private val entries = HashMap<String, CsEntry>()
    private val pausedPaths = HashSet<String>()
    @Volatile var lastScanAt = 0L
        private set

    init {
        store.load().forEach { entries[it.path] = it }
        File(this.root, PARTIAL_DIR).deleteRecursively()
    }

    // ---- Reading -----------------------------------------------------------------------------------------

    fun snapshot(): List<CsEntry> = lock.withLock { entries.values.sortedBy { it.path } }
    fun entry(path: String): CsEntry? = lock.withLock { entries[path] }
    fun liveFileCount(): Int = lock.withLock { entries.values.count { it.isFile } }
    fun liveBytes(): Long = lock.withLock { entries.values.filter { it.isFile }.sumOf { it.size } }

    fun stateOf(path: String, activePeers: Set<String>): SyncState = lock.withLock {
        val e = entries[path] ?: return SyncState.NONE
        when {
            path in pausedPaths -> SyncState.PAUSED
            e.deleted -> SyncState.NONE
            activePeers.isEmpty() -> SyncState.SYNCED
            e.syncedWith.containsAll(activePeers) -> SyncState.SYNCED
            else -> SyncState.PENDING
        }
    }

    fun setPaused(path: String, paused: Boolean) = lock.withLock { if (paused) pausedPaths += path else pausedPaths -= path }
    fun pausedCount(): Int = lock.withLock { pausedPaths.size }

    // ---- Paths -------------------------------------------------------------------------------------------

    fun validPath(path: String): Boolean = try { checkPath(path); true } catch (_: StorageException) { false }

    fun checkPath(path: String): String {
        fun bad(): Nothing = throw StorageException(StorageException.Kind.INVALID, "Bad path")
        if (path.isEmpty() || path.length > 2048) bad()
        val segments = path.split('/')
        for (s in segments) {
            if (s.isEmpty() || s == "." || s == "..") bad()
            if (s.any { it == '\u0000' || it == '\\' || it.isISOControl() }) bad()
            if (s.toByteArray().size > 255) bad()
        }
        if (segments.first() == PARTIAL_DIR || segments.last().endsWith(".uvpartial")) bad()
        return path
    }

    /** The file for [path], never leaving the replica folder and never through a symbolic link. */
    fun fileFor(path: String): File {
        checkPath(path)
        var f = root
        for (s in path.split('/')) {
            f = File(f, s)
            if (Files.isSymbolicLink(f.toPath())) throw StorageException(StorageException.Kind.DENIED, "Links are not followed")
        }
        return f
    }

    // ---- Scanning the folder -----------------------------------------------------------------------------

    /** Records what the user changed since the last scan. Cheap when nothing changed: only files whose size or time differ are hashed. */
    fun scan(): ScanResult = lock.withLock {
        val now = clock()
        val present = HashSet<String>()
        var changed = 0; var skipped = 0

        fun walk(dir: File, prefix: String) {
            val kids = dir.listFiles() ?: return
            for (f in kids) {
                if (prefix.isEmpty() && f.name == PARTIAL_DIR) continue
                val path = if (prefix.isEmpty()) f.name else "$prefix/${f.name}"
                if (!validPath(path) || Files.isSymbolicLink(f.toPath())) { skipped++; continue }
                if (f.isDirectory) {
                    present += path
                    val e = entries[path]
                    if (e == null || e.deleted || !e.isDir) { entries[path] = fresh(path, true, 0, f.lastModified(), "", e); changed++ }
                    walk(f, path)
                } else if (f.isFile) {
                    val size = f.length(); val mtime = f.lastModified()
                    val e = entries[path]
                    val age = now - mtime
                    if (age in 0 until settleMs) { if (e != null && !e.deleted) present += path; skipped++; continue }   // still being written
                    present += path
                    if (e != null && e.isFile && e.size == size && e.mtime == mtime) continue
                    val hash = try { Hashing.sha256Hex(f) } catch (_: Exception) { skipped++; continue }
                    if (e != null && e.isFile && e.hash == hash) { entries[path] = e.copy(size = size, mtime = mtime); continue }   // touched only
                    entries[path] = fresh(path, false, size, mtime, hash, e); changed++
                }
            }
        }
        walk(root, "")
        var deleted = 0
        for (e in entries.values.toList()) {
            if (!e.deleted && e.path !in present) {
                entries[e.path] = e.copy(deleted = true, deletedAt = now, size = 0, hash = "", mtime = now, vv = e.vv.bump(selfId), author = selfName, syncedWith = emptySet())
                deleted++
            }
        }
        lastScanAt = now
        if (changed + deleted > 0) persist()
        ScanResult(changed, deleted, skipped)
    }

    /** Scans unless a scan finished within [maxAgeMs]. */
    fun scanIfStale(maxAgeMs: Long = 1500): ScanResult? = if (clock() - lastScanAt > maxAgeMs) scan() else null

    private fun fresh(path: String, dir: Boolean, size: Long, mtime: Long, hash: String, prev: CsEntry?) =
        CsEntry(path, dir, false, size, mtime, hash, (prev?.vv ?: VersionVector.EMPTY).bump(selfId), selfName)

    // ---- Applying what another device sends --------------------------------------------------------------

    fun classify(incoming: CsEntry): Incoming = lock.withLock {
        val local = entries[incoming.path] ?: return Incoming.ACCEPT
        when (incoming.vv.compare(local.vv)) {
            Order.AFTER -> Incoming.ACCEPT
            Order.EQUAL, Order.BEFORE -> Incoming.SKIP
            Order.CONCURRENT -> Incoming.STALE
        }
    }

    fun hasSpaceFor(size: Long): Boolean = freeSpace(root) - size >= lowSpaceReserve

    /** A clean local file that already holds exactly this content (any path), so a rename or a copy costs no transfer. */
    fun findLocalContent(hash: String, size: Long): File? = lock.withLock {
        for (e in entries.values) {
            if (!e.isFile || e.hash != hash || e.size != size) continue
            val f = try { fileFor(e.path) } catch (_: StorageException) { continue }
            if (f.isFile && f.length() == e.size && f.lastModified() == e.mtime) return f
        }
        null
    }

    fun newPartial(): File {
        val dir = File(root, PARTIAL_DIR).apply { mkdirs() }
        return File(dir, UUID.randomUUID().toString())
    }

    /** Puts a verified file in place. [partial] must be a file created by [newPartial] (same volume, so the rename is atomic). */
    fun installFile(incoming: CsEntry, partial: File, from: String): Installed {
        if (!incoming.isFile) return Installed.BAD_CONTENT
        val target = fileFor(incoming.path)
        if (partial.length() != incoming.size || Hashing.sha256Hex(partial) != incoming.hash) return Installed.BAD_CONTENT
        return lock.withLock {
            if (classify(incoming) != Incoming.ACCEPT) return Installed.STALE
            target.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) return Installed.STALE }
            if (target.isDirectory) { if (target.listFiles()?.isNotEmpty() == true) return Installed.STALE else target.delete() }
            if (target.exists()) {
                val local = entries[incoming.path]
                val clean = local != null && local.isFile && local.size == target.length() && local.mtime == target.lastModified()
                if (!clean) trashFile(target)   // an edit that was never scanned: keep it recoverable
            }
            try { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            target.setLastModified(incoming.mtime)
            entries[incoming.path] = incoming.copy(mtime = target.lastModified(), syncedWith = setOf(from))
            pausedPaths -= incoming.path
            persist()
            Installed.DONE
        }
    }

    /** Applies a folder, a deletion, or a file whose content is already here (only its history changes). */
    fun installMeta(incoming: CsEntry, from: String): Installed {
        val target = fileFor(incoming.path)
        return lock.withLock {
            if (classify(incoming) != Incoming.ACCEPT) return Installed.STALE
            when {
                incoming.deleted -> {
                    if (target.isDirectory) {
                        if (target.listFiles()?.isNotEmpty() == true) return Installed.STALE   // children are deleted first; try again
                        target.delete()
                    } else if (target.exists()) {
                        val local = entries[incoming.path]
                        val clean = local != null && local.isFile && local.size == target.length() && local.mtime == target.lastModified()
                        if (!clean) return Installed.STALE   // changed since the last scan: the next scan will make it a conflict
                        trashFile(target)
                    }
                    entries[incoming.path] = incoming.copy(syncedWith = setOf(from))
                }
                incoming.isDir -> {
                    if (target.isFile) return Installed.STALE
                    target.mkdirs()
                    entries[incoming.path] = incoming.copy(syncedWith = setOf(from))
                }
                else -> {
                    if (!target.isFile || target.length() != incoming.size) return Installed.BAD_CONTENT
                    val local = entries[incoming.path]
                    val hash = if (local != null && local.isFile && local.size == target.length() && local.mtime == target.lastModified()) local.hash else Hashing.sha256Hex(target)
                    if (hash != incoming.hash) return Installed.BAD_CONTENT
                    entries[incoming.path] = incoming.copy(mtime = target.lastModified(), syncedWith = setOf(from))
                }
            }
            pausedPaths -= incoming.path
            persist()
            Installed.DONE
        }
    }

    // ---- Conflicts ---------------------------------------------------------------------------------------

    /** "Name (conflict from Device).ext", numbered if that name holds something else. The same inputs always give the same name. */
    fun conflictPath(path: String, author: String, hash: String): String = lock.withLock {
        val dir = path.substringBeforeLast('/', "")
        val (base, ext) = PathUtil.splitName(path.substringAfterLast('/'))
        val who = author.filter { !it.isISOControl() && it != '/' && it != '\\' }.trim().take(30).ifEmpty { "another device" }
        var n = 1
        var candidate: String
        var free: Boolean
        do {
            val label = "conflict from $who" + if (n > 1) " $n" else ""
            val name = "$base ($label)" + if (ext.isEmpty()) "" else ".$ext"
            candidate = if (dir.isEmpty()) name else "$dir/$name"
            val e = entries[candidate]
            free = e == null || e.deleted || (e.isFile && e.hash == hash)
            n++
        } while (!free)
        candidate
    }

    /** The local version loses a conflict: its file moves to the conflict name and becomes a new file of its own. */
    fun moveLocalToConflict(local: CsEntry): CsEntry = lock.withLock {
        val target = conflictPath(local.path, local.author, local.hash)
        val existing = entries[target]
        if (existing != null && existing.isFile && existing.hash == local.hash) {
            // The copy was made by an earlier, interrupted round: just make sure the original path is free.
            val src = fileFor(local.path); if (src.isFile) trashFile(src)
            return@withLock existing
        }
        val from = fileFor(local.path); val to = fileFor(target)
        to.parentFile?.mkdirs()
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val e = CsEntry(target, false, false, to.length(), to.lastModified(), local.hash, VersionVector.EMPTY.bump(selfId), local.author)
        entries[target] = e
        persist()
        e
    }

    // ---- Deleted files, bin, housekeeping ----------------------------------------------------------------

    private fun trashFile(f: File) { if (trash != null) trash.trash(f) else f.delete() }

    /** User deleted [path] through the app: the file goes to the bin, and the next scan records the tombstone. */
    fun deleteToBin(path: String) {
        val f = fileFor(path)
        lock.withLock { if (f.exists()) { if (f.isDirectory) trashTree(f) else trashFile(f) } }
        scan()
    }

    private fun trashTree(dir: File) { if (trash != null) trash.trash(dir) else dir.deleteRecursively() }

    /** Changes only the history of a path (after a merge), and only if it is still exactly [expected]. */
    fun replaceEntry(expected: CsEntry, updated: CsEntry): Boolean = lock.withLock {
        val cur = entries[expected.path] ?: return false
        if (cur.vv.compare(expected.vv) != Order.EQUAL || cur.sameContentAs(expected).not()) return false
        entries[updated.path] = updated.copy(syncedWith = emptySet())
        persist()
        true
    }

    /** Records that [peerId] holds exactly this version. */
    fun markSynced(path: String, vv: VersionVector, peerId: String) = lock.withLock {
        val e = entries[path] ?: return@withLock
        if (e.vv.compare(vv) == Order.EQUAL && peerId !in e.syncedWith) { entries[path] = e.copy(syncedWith = e.syncedWith + peerId); persist() }
    }

    /** Forgets tombstones older than [days]. A device that was offline longer than that may bring a deleted file back as a new one. */
    fun purgeTombstones(days: Int = TOMBSTONE_DAYS): Int = lock.withLock {
        val limit = clock() - days * 86_400_000L
        val old = entries.values.filter { it.deleted && it.deletedAt in 1 until limit }.map { it.path }
        old.forEach { entries.remove(it) }
        if (old.isNotEmpty()) persist()
        old.size
    }

    /** Forgets everything: this device leaves Common Storage. The files stay where they are. */
    fun resetEntries() = lock.withLock { entries.clear(); pausedPaths.clear(); persist() }

    /** Reads up to [length] bytes of a live file for a peer. */
    fun readChunk(path: String, offset: Long, length: Int): ByteArray {
        val e = entry(path)
        if (e == null || !e.isFile) throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        val f = fileFor(path)
        if (!f.isFile) throw StorageException(StorageException.Kind.NOT_FOUND, "Not found")
        RandomAccessFile(f, "r").use { raf ->
            if (offset < 0 || offset > raf.length()) throw StorageException(StorageException.Kind.INVALID, "Bad range")
            raf.seek(offset)
            val want = minOf(length.toLong(), raf.length() - offset).toInt().coerceAtLeast(0)
            val out = ByteArray(want); raf.readFully(out)
            return out
        }
    }

    private fun persist() = store.save(entries.values)

    companion object {
        const val PARTIAL_DIR = ".uv-partial"
        const val TOMBSTONE_DAYS = 30
    }
}
