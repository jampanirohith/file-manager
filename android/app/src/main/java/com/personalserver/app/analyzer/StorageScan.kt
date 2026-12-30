package com.personalserver.app.analyzer

import com.personalserver.app.storage.Category
import com.personalserver.app.storage.Categories
import java.io.File

/**
 * One folder or file in the analysis. A folder's [size] is everything under it. To keep a phone's whole storage in memory, a folder keeps all of
 * its sub-folders but only its largest files; the files left out are counted together in one [smaller] entry.
 */
class ScanNode(
    val name: String,
    val path: String,
    val isDir: Boolean,
    var size: Long,
    /** What kind of file this is; null for a folder. */
    val category: Category?,
    /** For a folder: its sub-folders and largest files, biggest first. Null for a file. */
    var children: List<ScanNode>? = null,
    /** For the entry that stands for the files not listed one by one: how many there are. Such an entry cannot be opened. */
    val smaller: Int = 0
) {
    val isSummary: Boolean get() = smaller > 0
}

/** What a scan found. */
class ScanResult(
    val root: ScanNode,
    /** Bytes per kind of file, over the whole scan. Downloads is a place, not a kind, so it is kept apart in [downloadsBytes]. */
    val byCategory: Map<Category, Long>,
    val downloadsBytes: Long,
    val files: Int,
    val folders: Int,
    /** The biggest files of each kind (and under null: of all kinds), biggest first. */
    val largest: Map<Category?, List<ScanNode>>,
    /** Folders that could not be read (Android's own app folders, for instance). */
    val unreadable: Int,
    /** True when the scan stopped early (time or size limit, or cancelled), so the numbers are a lower bound. */
    val partial: Boolean
) {
    val totalBytes: Long get() = byCategory.values.sum()
}

/**
 * Walks a storage and adds it up: by kind of file, by folder, and the largest files. Plain `java.io`, so it is unit tested on the JVM.
 * Symbolic links are not followed (a link back up the tree would never end), a folder that cannot be read counts as empty, and the scan
 * gives up politely after [maxEntries] entries or [budgetMs] so that a huge or failing card cannot keep the phone busy.
 */
class StorageScan(
    private val keepFilesPerFolder: Int = 40,
    private val keepFoldersPerFolder: Int = 300,
    private val keepLargest: Int = 60,
    private val maxEntries: Int = 3_000_000,
    private val budgetMs: Long = 180_000,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var files = 0
    private var folders = 0
    private var unreadable = 0
    private var partial = false
    private var deadline = 0L
    private val byCategory = HashMap<Category, Long>()
    private var downloads = 0L
    private val largest = HashMap<Category?, ArrayList<ScanNode>>()
    private var cancelled: () -> Boolean = { false }
    private var progress: (files: Int, bytes: Long) -> Unit = { _, _ -> }
    private var bytesSoFar = 0L
    private var downloadsPath: String? = null
    private var skip: (File) -> Boolean = { false }

    /**
     * @param skip folders to leave out (Android's own `Android/data` and `Android/obb`, whose bytes belong to the apps).
     * @param downloadsDir the folder whose total is reported as the Downloads figure.
     */
    fun run(
        root: File,
        downloadsDir: File? = null,
        skip: (File) -> Boolean = { false },
        cancelled: () -> Boolean = { false },
        progress: (files: Int, bytes: Long) -> Unit = { _, _ -> }
    ): ScanResult {
        this.cancelled = cancelled; this.progress = progress; this.skip = skip
        downloadsPath = downloadsDir?.path
        deadline = clock() + budgetMs
        val node = walk(root, 0, inDownloads = false)
        return ScanResult(
            node ?: ScanNode(root.name, root.path, true, 0, null, emptyList()),
            byCategory.toMap(), downloads, files, folders,
            largest.mapValues { (_, list) -> list.sortedByDescending { it.size }.take(keepLargest) },
            unreadable, partial
        )
    }

    private fun stop(): Boolean {
        if (partial) return true
        if (cancelled() || files + folders > maxEntries || clock() > deadline) partial = true
        return partial
    }

    private fun walk(dir: File, depth: Int, inDownloads: Boolean): ScanNode? {
        if (stop()) return null
        val here = inDownloads || (downloadsPath != null && dir.path == downloadsPath)
        val list = try { dir.listFiles() } catch (_: SecurityException) { null }
        if (list == null) { unreadable++; return ScanNode(dir.name, dir.path, true, 0, null, emptyList()) }
        folders++
        var total = 0L
        val subFolders = ArrayList<ScanNode>()
        val bigFiles = ArrayList<ScanNode>()
        var restCount = 0
        var restBytes = 0L
        for (child in list) {
            if (stop()) break
            val isDir = try { child.isDirectory } catch (_: SecurityException) { false }
            if (isDir) {
                if (skip(child) || depth >= MAX_DEPTH || isLink(child)) continue
                val sub = walk(child, depth + 1, here) ?: continue
                subFolders += sub; total += sub.size
            } else {
                val size = try { child.length() } catch (_: SecurityException) { 0L }
                files++
                total += size; bytesSoFar += size
                val category = Categories.of(child.name)
                byCategory[category] = (byCategory[category] ?: 0L) + size
                if (here) downloads += size
                val node = ScanNode(child.name, child.path, false, size, category)
                bigFiles += node
                noteLargest(node)
                if (bigFiles.size > keepFilesPerFolder * 2) {
                    // Trim now and then, so a folder of a million files never holds a million entries.
                    bigFiles.sortByDescending { it.size }
                    while (bigFiles.size > keepFilesPerFolder) { val gone = bigFiles.removeAt(bigFiles.size - 1); restCount++; restBytes += gone.size }
                }
                if (files % 2000 == 0) progress(files, bytesSoFar)
            }
        }
        bigFiles.sortByDescending { it.size }
        while (bigFiles.size > keepFilesPerFolder) { val gone = bigFiles.removeAt(bigFiles.size - 1); restCount++; restBytes += gone.size }
        subFolders.sortByDescending { it.size }
        val keptFolders = if (subFolders.size > keepFoldersPerFolder) {
            val extra = subFolders.subList(keepFoldersPerFolder, subFolders.size)
            restCount += extra.size; restBytes += extra.sumOf { it.size }
            subFolders.subList(0, keepFoldersPerFolder).toList()
        } else subFolders
        val children = ArrayList<ScanNode>(keptFolders.size + bigFiles.size + 1)
        children.addAll(keptFolders); children.addAll(bigFiles)
        if (restCount > 0) children += ScanNode("$restCount smaller items", dir.path, false, restBytes, null, null, smaller = restCount)
        children.sortByDescending { it.size }
        return ScanNode(dir.name, dir.path, true, total, null, children)
    }

    private fun noteLargest(node: ScanNode) {
        for (key in arrayOf<Category?>(null, node.category)) {
            val list = largest.getOrPut(key) { ArrayList() }
            list += node
            if (list.size > keepLargest * 3) {
                list.sortByDescending { it.size }
                while (list.size > keepLargest) list.removeAt(list.size - 1)
            }
        }
    }

    private fun isLink(dir: File): Boolean = try {
        // A folder whose real path differs from the path it was reached by is a link (or sits under one); following it could loop.
        dir.canonicalPath != File(dir.parentFile?.canonicalPath ?: "", dir.name).path
    } catch (_: Exception) { true }

    companion object { const val MAX_DEPTH = 48 }
}
