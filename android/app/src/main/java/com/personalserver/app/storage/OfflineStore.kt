package com.personalserver.app.storage

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Files and folders of another phone or of Google Drive that the person chose to keep on this phone ("Save offline"), so they open and
 * browse with no connection to that phone and no internet. Plain Kotlin over java.io, unit tested without Android.
 *
 * It is not a cache: nothing here is trimmed or expired by the app. Only the person removes a copy (Remove offline copy, or Settings).
 * The data lives in the app's private storage (`filesDir`), apart from the temporary copies and thumbnails that "Clear temporary files"
 * removes.
 *
 *  - `files/<hash>/<name>` is the copy of one file, `files/<hash>/.meta` says which version of the source it is.
 *    A copy is written under `<name>.part` and renamed when it is complete, so a cancelled download never looks like a finished copy.
 *  - `listings/` holds the folder listings (names, sizes, dates) of every saved folder and of the folders on the way to it, so the
 *    saved folders can be browsed from the top with the other phone out of reach.
 *  - `marks.bin` is the list of what the person chose (the items they pressed Save offline on), shown in Settings.
 *
 * Saving again only fetches what changed (size or date differs) and forgets what the source no longer has.
 */
class OfflineStore(private val root: File, private val clock: () -> Long = System::currentTimeMillis) {

    /** What the person saved: one row per item they pressed "Save offline" on. */
    class Mark(val storageId: String, val itemId: String, val name: String, val isDirectory: Boolean, val savedAt: Long)

    /** What a save would fetch: the files that are missing or out of date, and their total size. */
    class Plan(val files: List<StorageItem>, val bytes: Long)

    val listings = ListingCache(File(root, "listings"), maxFolders = 500_000, maxItemsPerFolder = 100_000, clock = clock)
    private val files = File(root, "files")
    private val marksFile = File(root, "marks.bin")
    private val lock = Any()
    private var marksMemory: MutableList<Mark>? = null

    // ---- Marks -----------------------------------------------------------------------------------------

    fun marks(): List<Mark> = synchronized(lock) { loadMarks().toList() }

    fun isMarked(storageId: String, itemId: String): Boolean = synchronized(lock) { loadMarks().any { it.storageId == storageId && it.itemId == itemId } }

    fun addMark(item: StorageItem) = synchronized(lock) {
        val list = loadMarks()
        list.removeAll { it.storageId == item.storageId && it.itemId == item.itemId }
        list += Mark(item.storageId, item.itemId, item.name, item.isDirectory, clock())
        saveMarks(list)
    }

    private fun removeMarks(storageId: String, ids: Set<String>) = synchronized(lock) {
        val list = loadMarks()
        if (list.removeAll { it.storageId == storageId && it.itemId in ids }) saveMarks(list)
    }

    private fun loadMarks(): MutableList<Mark> {
        marksMemory?.let { return it }
        val list = ArrayList<Mark>()
        try {
            if (marksFile.isFile) DataInputStream(BufferedInputStream(marksFile.inputStream())).use { input ->
                if (input.readInt() != MAGIC) throw IOException("Not a marks file")
                repeat(input.readInt().coerceIn(0, 1_000_000)) {
                    list += Mark(input.readUTF(), input.readUTF(), input.readUTF(), input.readBoolean(), input.readLong())
                }
            }
        } catch (_: Exception) { list.clear() }
        marksMemory = list
        return list
    }

    private fun saveMarks(list: List<Mark>) {
        try {
            root.mkdirs()
            val temp = File(root, "marks.tmp")
            DataOutputStream(BufferedOutputStream(temp.outputStream())).use { out ->
                out.writeInt(MAGIC); out.writeInt(list.size)
                for (m in list) { out.writeUTF(m.storageId); out.writeUTF(m.itemId); out.writeUTF(m.name.take(600)); out.writeBoolean(m.isDirectory); out.writeLong(m.savedAt) }
            }
            if (!temp.renameTo(marksFile)) { marksFile.delete(); if (!temp.renameTo(marksFile)) temp.delete() }
        } catch (_: Exception) { }
    }

    // ---- Files -----------------------------------------------------------------------------------------

    private fun dirFor(storageId: String, itemId: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("$storageId\n$itemId".toByteArray()).take(10).joinToString("") { "%02x".format(it) }
        return File(files, digest)
    }

    private fun safeName(name: String): String {
        val cleaned = name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("").trim().ifEmpty { "file" }
        if (cleaned.length <= 200) return cleaned
        val dot = cleaned.lastIndexOf('.')
        val ext = if (dot > 0 && cleaned.length - dot <= 12) cleaned.substring(dot) else ""
        return cleaned.take(200 - ext.length) + ext
    }

    /** The finished copy of a file, or null. Never touches the network. */
    fun fileFor(storageId: String, itemId: String): File? {
        val d = dirFor(storageId, itemId)
        val meta = readMeta(d) ?: return null
        val f = File(d, meta.name)
        return f.takeIf { it.isFile && it.length() == meta.size }
    }

    /**
     * The copy of [item] when it is still the version [item] describes: the same size, and not older than the source. An [item] that came
     * from this store's own listing always matches. Null when there is no copy or the source has changed since.
     */
    fun currentFor(storageId: String, item: StorageItem): File? {
        if (item.isDirectory) return null
        val d = dirFor(storageId, item.itemId)
        val meta = readMeta(d) ?: return null
        val f = File(d, meta.name)
        if (!f.isFile || f.length() != meta.size) return null
        if (item.size >= 0 && item.size != meta.size) return null
        if (item.modifiedAt > 0 && meta.modifiedAt in 1 until item.modifiedAt) return null
        return f
    }

    fun hasFile(storageId: String, itemId: String): Boolean = readMeta(dirFor(storageId, itemId)) != null

    private class Meta(val size: Long, val modifiedAt: Long, val name: String)

    private fun readMeta(d: File): Meta? = try {
        val f = File(d, META)
        if (!f.isFile) null else f.readLines().let { Meta(it[0].toLong(), it[1].toLong(), it[2]) }
    } catch (_: Exception) { null }

    private fun commitFile(storageId: String, item: StorageItem, partial: File, name: String) {
        val d = dirFor(storageId, item.itemId)
        d.listFiles()?.forEach { if (it != partial && it.isFile && it.name != META) it.delete() }
        val final = File(d, name)
        if (final.exists()) final.delete()
        if (!partial.renameTo(final)) { partial.copyTo(final, overwrite = true); partial.delete() }
        val modified = if (item.modifiedAt > 0) item.modifiedAt else clock()
        if (item.modifiedAt > 0) final.setLastModified(item.modifiedAt)
        File(d, META).writeText("${final.length()}\n$modified\n$name\n")
    }

    // ---- What is saved (for the lists) ----------------------------------------------------------------------

    /**
     * [items] of the folder with [chainIds] (the folder itself last) with `offlineState = PINNED` on everything that is available
     * offline: a file with a finished copy, a folder that was saved or lies inside a saved folder.
     */
    fun decorate(storageId: String, chainIds: List<String>, items: List<StorageItem>): List<StorageItem> {
        if (items.isEmpty()) return items
        val marked = synchronized(lock) { loadMarks().filter { it.storageId == storageId }.map { it.itemId }.toHashSet() }
        if (marked.isEmpty() && !files.isDirectory) return items
        val inside = chainIds.any { it in marked }
        return items.map { i ->
            val saved = if (i.isDirectory) inside || i.itemId in marked else hasFile(storageId, i.itemId)
            when {
                saved -> if (i.offlineState != OfflineState.PINNED) i.copy(offlineState = OfflineState.PINNED) else i
                // A folder that holds something saved gets the outlined mark, as Drive shows a folder with only some of its files kept offline.
                i.isDirectory && i.offlineState != OfflineState.PARTIAL && marked.any { isUnder(it, i.itemId) } -> i.copy(offlineState = OfflineState.PARTIAL)
                else -> i
            }
        }
    }

    /** True when [id] (a saved file or folder) lies below the folder [folderId]. Ids that are paths nest; other ids (a Drive file id) never match. */
    private fun isUnder(id: String, folderId: String): Boolean {
        if (folderId.isEmpty() || id.length <= folderId.length || !id.startsWith(folderId)) return false
        return folderId.endsWith("/") || id[folderId.length] == '/'
    }

    /** True when every one of [items] is available offline (used to choose between Save and Remove in a menu). */
    fun allSaved(storageId: String, chainIds: List<String>, items: List<StorageItem>): Boolean =
        items.isNotEmpty() && decorate(storageId, chainIds, items).all { it.offlineState == OfflineState.PINNED }

    // ---- Saving ----------------------------------------------------------------------------------------

    /**
     * Lists [item] (and everything under it, for a folder), saves the listings, and returns what has to be downloaded. The folders on the
     * way from the root to [item] are listed too, so the saved folder can be reached from the top without a connection. Blocking.
     */
    fun plan(provider: StorageProvider, item: StorageItem, cancel: CancelToken): Plan {
        val missing = ArrayList<StorageItem>()
        var bytes = 0L
        // The way down to the item.
        try {
            for (ancestor in provider.pathChain(item.itemId)) {
                if (ancestor.itemId == item.itemId) continue
                cancel.check()
                if (ancestor.isDirectory) listings.put(provider.id, ancestor.itemId, provider.pathChain(ancestor.itemId), provider.listChildren(ancestor.itemId))
            }
        } catch (e: StorageException) { if (e.kind == StorageException.Kind.CANCELLED) throw e }
        val todo = ArrayDeque<StorageItem>()
        todo.addLast(item)
        while (todo.isNotEmpty()) {
            cancel.check()
            val current = todo.removeFirst()
            if (current.isDirectory) {
                val kids = provider.listChildren(current.itemId)
                val before = listings.get(provider.id, current.itemId)
                listings.put(provider.id, current.itemId, provider.pathChain(current.itemId), kids)
                if (before != null) {
                    val still = kids.mapTo(HashSet()) { it.itemId }
                    before.items.filter { it.itemId !in still }.forEach { forgetQuietly(provider.id, it) }
                }
                kids.forEach { todo.addLast(it) }
            } else if (currentFor(provider.id, current) == null) {
                missing += current
                bytes += current.size.coerceAtLeast(0)
            }
        }
        return Plan(missing, bytes)
    }

    /** Bytes the app may still write here, with a little left over for the phone itself. */
    fun freeBytes(reserve: Long = 200L * 1024 * 1024): Long {
        var dir: File? = root
        while (dir != null && !dir.exists()) dir = dir.parentFile
        return ((dir?.usableSpace ?: 0L) - reserve).coerceAtLeast(0)
    }

    /**
     * Downloads the files of [plan]. A file that is gone from the source is skipped; a full disk or a Cancel stops the job (what was
     * finished stays, and saving again continues with the rest).
     *
     * A connection that breaks in the middle of a file is waited out and the file continues from the byte where it stopped ([ResumableInput]).
     * If the wait runs out, the half-written file is **kept** (as `<name>.part` with a small `.part.info` saying which version of the
     * source it belongs to), so saving again continues from there instead of starting the file over. Blocking.
     */
    fun download(
        provider: StorageProvider, plan: Plan, cancel: CancelToken,
        net: NetworkWait = NetworkWait.NONE, retry: RetryPolicy = RetryPolicy(), progress: (OpProgress) -> Unit
    ) {
        var done = 0L
        var skipped = 0
        val buffer = ByteArray(256 * 1024)
        for (item in plan.files) {
            cancel.check()
            val name = safeName(item.name)
            val d = dirFor(provider.id, item.itemId).apply { mkdirs() }
            val partial = File(d, name + PART)
            val info = File(d, name + PART_INFO)
            // Anything left from another version or another name is useless; a part of this very version is the start of this download.
            d.listFiles()?.forEach { if ((it.name.endsWith(PART) || it.name.endsWith(PART_INFO)) && it != partial && it != info) it.delete() }
            var startAt = if (resumable(provider, item, partial, info)) partial.length() else 0L
            if (startAt == 0L) { partial.delete(); info.delete() }
            if (provider.resumable && item.size >= 0) runCatching { info.writeText("${item.size}\n${item.modifiedAt}\n${item.revision.orEmpty()}\n") }
            var keepPart = false
            try {
                done += startAt
                progress(OpProgress(plan.bytes, done, item.name))
                FileOps.openSource(provider, item, cancel, net, retry, startAt) { waiting -> progress(OpProgress(plan.bytes, done, item.name, waiting)) }.use { input ->
                    java.io.FileOutputStream(partial, startAt > 0).use { out ->
                        while (true) {
                            cancel.check()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            progress(OpProgress(plan.bytes, done, item.name))
                        }
                    }
                }
                commitFile(provider.id, item, partial, name)
                info.delete()
            } catch (e: StorageException) {
                // A lost connection or a Cancel keeps what was written (the next try continues); everything else starts clean.
                keepPart = (e.kind == StorageException.Kind.OFFLINE || e.kind == StorageException.Kind.CANCELLED || e.kind == StorageException.Kind.IO) && partial.length() > 0 && provider.resumable
                if (e.kind == StorageException.Kind.IO && e.message.orEmpty().contains("checksum")) keepPart = false
                if (!keepPart) { partial.delete(); info.delete() }
                if (e.kind == StorageException.Kind.NOT_FOUND) { skipped++; continue }
                throw e
            } catch (e: IOException) {
                partial.delete(); info.delete()
                throw StorageException(if (freeBytes(0) < 1024 * 1024) StorageException.Kind.NO_SPACE else StorageException.Kind.IO, e.message ?: "Couldn't save a file", e)
            } catch (e: Throwable) {
                partial.delete(); info.delete(); throw e
            }
        }
        if (skipped > 0) throw StorageException(StorageException.Kind.NOT_FOUND, if (skipped == 1) "1 file was gone from the source" else "$skipped files were gone from the source")
    }

    /** True when [partial] is the beginning of this very version of [item] (the info file says so) and is shorter than the whole file. */
    private fun resumable(provider: StorageProvider, item: StorageItem, partial: File, info: File): Boolean {
        if (!provider.resumable || item.size <= 0 || !partial.isFile || !info.isFile) return false
        val lines = try { info.readLines() } catch (_: Exception) { return false }
        if (lines.size < 3) return false
        val same = lines[0] == item.size.toString() && lines[1] == item.modifiedAt.toString() && lines[2] == item.revision.orEmpty()
        return same && partial.length() in 1 until item.size
    }

    // ---- Removing --------------------------------------------------------------------------------------

    /** Removes the offline copy of [item] and, for a folder, of everything saved under it. */
    fun forget(storageId: String, item: StorageItem) {
        val gone = HashSet<String>()
        forgetTree(storageId, item, gone)
        removeMarks(storageId, gone)
    }

    private fun forgetQuietly(storageId: String, item: StorageItem) { forgetTree(storageId, item, HashSet()) }

    private fun forgetTree(storageId: String, item: StorageItem, gone: MutableSet<String>) = forgetTree(storageId, item.itemId, item.isDirectory, gone)

    private fun forgetTree(storageId: String, itemId: String, isDirectory: Boolean, gone: MutableSet<String>) {
        val stack = ArrayDeque<Pair<String, Boolean>>()
        stack.addLast(itemId to isDirectory)
        while (stack.isNotEmpty()) {
            val (id, dir) = stack.removeLast()
            gone += id
            if (dir) {
                listings.get(storageId, id)?.items?.forEach { stack.addLast(it.itemId to it.isDirectory) }
                listings.remove(storageId, id)
            } else dirFor(storageId, id).deleteRecursively()
        }
    }

    /** Forgets everything saved for one location (when a device or a Drive account is removed from the app). */
    fun forgetStorage(storageId: String) {
        // The files inside saved folders are found through the saved listings, so they go first, then the listings and the marks.
        val mine = synchronized(lock) { loadMarks().filter { it.storageId == storageId } }
        for (m in mine) forgetTree(storageId, m.itemId, m.isDirectory, HashSet())
        listings.forget(storageId)
        synchronized(lock) {
            val list = loadMarks()
            if (list.removeAll { it.storageId == storageId }) saveMarks(list)
        }
    }

    /** Removes every offline copy. */
    fun clear() {
        synchronized(lock) { marksMemory = ArrayList(); marksFile.delete() }
        files.deleteRecursively()
        listings.clear()
    }

    // ---- Size ------------------------------------------------------------------------------------------

    /** Bytes of the saved files (the listings are small and counted too). */
    fun size(): Long = (files.walkTopDown().filter { it.isFile }.sumOf { it.length() }) + listings.size()

    /** How many files are saved. */
    fun fileCount(): Int = files.listFiles()?.count { readMeta(it) != null } ?: 0

    /** Bytes of the files saved under one chosen item (a file, or the folders below a saved folder). */
    fun sizeOf(storageId: String, item: StorageItem): Long {
        var sum = 0L
        val stack = ArrayDeque<StorageItem>()
        stack.addLast(item)
        while (stack.isNotEmpty()) {
            val c = stack.removeLast()
            if (c.isDirectory) listings.get(storageId, c.itemId)?.items?.forEach { stack.addLast(it) }
            else fileFor(storageId, c.itemId)?.let { sum += it.length() }
        }
        return sum
    }

    private companion object {
        const val MAGIC = 0x4F464C33   // "OFL3"
        const val META = ".meta"
        const val PART = ".part"
        const val PART_INFO = ".part.info"
    }
}
