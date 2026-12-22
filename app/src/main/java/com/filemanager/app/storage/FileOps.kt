package com.filemanager.app.storage

import java.util.Locale

enum class ConflictPolicy { KEEP_BOTH, REPLACE, SKIP }

/** Bytes moved so far out of the total (-1 when not yet counted), and the name being worked on. */
class OpProgress(val totalBytes: Long, val doneBytes: Long, val currentName: String)

/** Copy, move and delete between any two providers. Pure logic over [StorageProvider]; no Android types. */
object FileOps {

    private const val BUFFER = 256 * 1024

    /** "report.pdf" -> "report (1).pdf", "(2)" ... skipping names in [taken] (compared case-insensitively). */
    fun uniqueName(taken: Set<String>, name: String): String {
        val lower = taken.map { it.lowercase(Locale.ROOT) }.toHashSet()
        if (name.lowercase(Locale.ROOT) !in lower) return name
        val dot = name.lastIndexOf('.')
        val hasExt = dot > 0 && dot < name.length - 1
        val base = if (hasExt) name.substring(0, dot) else name
        val ext = if (hasExt) name.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (candidate.lowercase(Locale.ROOT) !in lower) return candidate
            n++
        }
    }

    /** Total bytes of a file or of everything below a folder, for progress and for the free-space check. */
    fun sizeOf(p: StorageProvider, item: StorageItem, cancel: CancelToken): Long {
        cancel.check()
        if (!item.isDirectory) return item.size.coerceAtLeast(0)
        var sum = 0L
        for (c in p.listChildren(item.itemId)) sum += sizeOf(p, c, cancel)
        return sum
    }

    /**
     * Copies [item] into [dstParentId] of [dst]. Returns the created item, or null when the policy said to skip it. A folder is
     * copied with everything below it; copying a folder into itself is refused.
     */
    fun copy(
        src: StorageProvider, item: StorageItem, dst: StorageProvider, dstParentId: String,
        policy: ConflictPolicy, cancel: CancelToken, progress: (OpProgress) -> Unit = {}
    ): StorageItem? {
        val total = sizeOf(src, item, cancel)
        if (src.id == dst.id && item.isDirectory && dst.pathChain(dstParentId).any { it.itemId == item.itemId }) {
            throw StorageException(StorageException.Kind.INVALID, "A folder can't be copied into itself")
        }
        val state = longArrayOf(0L)
        return copyInto(src, item, dst, dstParentId, policy, cancel, total, state, progress, HashMap())
    }

    /**
     * What is already in a destination folder, read once per folder per copy (a folder with a thousand files into Google Drive would
     * otherwise ask Drive for the listing a thousand times) and kept up to date as this copy adds and removes things.
     */
    private fun existingIn(dst: StorageProvider, parentId: String, cache: HashMap<String, MutableList<StorageItem>>): MutableList<StorageItem> =
        cache.getOrPut(parentId) { dst.listChildren(parentId).toMutableList() }

    private fun copyInto(
        src: StorageProvider, item: StorageItem, dst: StorageProvider, parentId: String, policy: ConflictPolicy,
        cancel: CancelToken, total: Long, done: LongArray, progress: (OpProgress) -> Unit,
        listings: HashMap<String, MutableList<StorageItem>>
    ): StorageItem? {
        cancel.check()
        val existing = existingIn(dst, parentId, listings)
        val clash = existing.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
        if (item.isDirectory) {
            val target: StorageItem = when {
                clash == null -> dst.createDirectory(parentId, item.name)
                policy == ConflictPolicy.SKIP -> return null
                policy == ConflictPolicy.REPLACE && clash.isDirectory -> clash   // merge into the existing folder
                policy == ConflictPolicy.REPLACE -> { dst.delete(clash.itemId); existing.remove(clash); dst.createDirectory(parentId, item.name) }
                else -> dst.createDirectory(parentId, uniqueName(existing.map { it.name }.toSet(), item.name))
            }
            if (target !== clash) existing.add(target)
            try {
                for (child in src.listChildren(item.itemId)) copyInto(src, child, dst, target.itemId, policy, cancel, total, done, progress, listings)
            } catch (e: StorageException) {
                if (e.kind == StorageException.Kind.CANCELLED && clash == null) { runCatching { dst.delete(target.itemId) }; existing.remove(target) }
                throw e
            }
            return target
        }
        var name = item.name
        when {
            clash == null -> Unit
            policy == ConflictPolicy.SKIP -> return null
            policy == ConflictPolicy.REPLACE -> if (clash.isDirectory) throw StorageException(StorageException.Kind.EXISTS, "A folder named \"$name\" is in the way") else { dst.delete(clash.itemId); existing.remove(clash) }
            else -> name = uniqueName(existing.map { it.name }.toSet(), name)
        }
        val session = dst.openWrite(parentId, name, item.mime, item.modifiedAt)
        try {
            src.openRead(item.itemId).use { input ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    cancel.check()
                    val n = input.read(buf)
                    if (n < 0) break
                    session.stream.write(buf, 0, n)
                    done[0] += n
                    progress(OpProgress(total, done[0], item.name))
                }
            }
            return session.commit().also { existing.add(it) }
        } catch (e: Throwable) {
            session.abort()
            // A provider that sends the file somewhere (another device) reports what really went wrong inside an I/O error: pass that on as it is.
            throw if (e is StorageException) e else if (e is java.io.IOException && e.cause is StorageException) (e.cause as StorageException) else if (e is java.io.IOException) StorageException(
                if (e.message.orEmpty().contains("ENOSPC") || e.message.orEmpty().contains("No space")) StorageException.Kind.NO_SPACE else StorageException.Kind.IO,
                e.message ?: "I/O error", e) else e
        }
    }

    /**
     * Moves [item]. Inside one provider the provider moves it directly; otherwise the copy is made first and the source is deleted
     * only after the copy finished and (for files) has the same size, so a failure never loses the original.
     */
    fun move(
        src: StorageProvider, item: StorageItem, dst: StorageProvider, dstParentId: String,
        policy: ConflictPolicy, cancel: CancelToken, progress: (OpProgress) -> Unit = {}
    ): StorageItem? {
        if (src.id == dst.id && item.parentId == dstParentId) return item
        if (src.id == dst.id && policy != ConflictPolicy.REPLACE) {
            val existing = dst.listChildren(dstParentId)
            val clash = existing.firstOrNull { it.name.equals(item.name, ignoreCase = true) }
            if (clash == null || policy == ConflictPolicy.KEEP_BOTH) {
                try {
                    if (clash == null) return src.move(item.itemId, dstParentId)
                    // Keep both: rename first to a free name, then move.
                    val free = uniqueName(existing.map { it.name }.toSet(), item.name)
                    val renamed = src.rename(item.itemId, free)
                    return try { src.move(renamed.itemId, dstParentId) } catch (e: StorageException) { src.rename(renamed.itemId, item.name); throw e }
                } catch (e: StorageException) {
                    if (e.kind != StorageException.Kind.UNSUPPORTED) throw e
                }
            } else if (policy == ConflictPolicy.SKIP) return null
        }
        val copied = copy(src, item, dst, dstParentId, policy, cancel, progress) ?: return null
        if (!item.isDirectory && copied.size >= 0 && item.size >= 0 && copied.size != item.size) {
            runCatching { dst.delete(copied.itemId) }
            throw StorageException(StorageException.Kind.IO, "The copy of \"${item.name}\" is not the same size, so the original was kept")
        }
        src.delete(item.itemId)
        return copied
    }

    fun delete(p: StorageProvider, item: StorageItem) = p.delete(item.itemId)
}
