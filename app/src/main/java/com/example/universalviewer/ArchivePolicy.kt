package com.example.universalviewer

import java.util.Locale

/** Zip Slip / archive-bomb policy and entry ordering. Android-free so it is unit tested. */
object ArchivePolicy {

    const val MAX_ENTRIES = 20_000
    const val MAX_LISTING_ENTRIES = 100_000
    const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_ENTRY_BYTES = 2L * 1024 * 1024 * 1024
    const val MAX_PREVIEW_BYTES = 64L * 1024 * 1024
    /** Expansion beyond this ratio of the archive's own size, once past [RATIO_FLOOR_BYTES], is refused. */
    const val MAX_EXPANSION_RATIO = 200L
    const val RATIO_FLOOR_BYTES = 256L * 1024 * 1024

    fun normalize(raw: String): String =
        raw.replace('\\', '/').replace(Regex("/+"), "/").removePrefix("./").trimStart('/')

    /**
     * Relative path safe to create under a destination, or null when the entry must be skipped:
     * traversal (`..`), absolute paths, Windows drive prefixes, NUL bytes, empty names.
     */
    fun safeRelativePath(raw: String): String? {
        if (raw.indexOf('\u0000') >= 0) return null
        val slashed = raw.replace('\\', '/')
        if (slashed.startsWith("/")) return null
        if (Regex("^[A-Za-z]:").containsMatchIn(slashed)) return null
        val parts = slashed.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    class LimitException(val reason: String) : Exception(reason)

    /** Counts entries and bytes during extraction and aborts the moment a limit is crossed. */
    class Guard(
        private val archiveSizeBytes: Long,
        private val maxEntries: Int = MAX_ENTRIES,
        private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
        private val maxEntryBytes: Long = MAX_ENTRY_BYTES
    ) {
        var entries = 0
            private set
        var totalBytes = 0L
            private set
        private var entryBytes = 0L

        /** [declaredSize] is the entry's announced uncompressed size (or -1); an announced size past the limits is refused up front. */
        fun startEntry(declaredSize: Long = -1L) {
            entries++
            entryBytes = 0
            if (entries > maxEntries) throw LimitException("The archive has more than $maxEntries entries.")
            if (declaredSize > maxEntryBytes) throw LimitException("A file in the archive is larger than ${maxEntryBytes / (1024 * 1024)} MB.")
            if (declaredSize > 0 && totalBytes + declaredSize > maxTotalBytes) throw LimitException("The archive expands to more than ${maxTotalBytes / (1024 * 1024 * 1024)} GB.")
        }

        fun addBytes(count: Long) {
            entryBytes += count
            totalBytes += count
            if (entryBytes > maxEntryBytes) throw LimitException("A file in the archive is larger than ${maxEntryBytes / (1024 * 1024)} MB.")
            if (totalBytes > maxTotalBytes) throw LimitException("The archive expands to more than ${maxTotalBytes / (1024 * 1024 * 1024)} GB.")
            if (archiveSizeBytes > 0 && totalBytes > RATIO_FLOOR_BYTES && totalBytes / archiveSizeBytes > MAX_EXPANSION_RATIO) {
                throw LimitException("The archive expands far beyond its size (possible archive bomb).")
            }
        }

        /** Bytes the current entry may still write before [addBytes] would refuse. */
        fun remainingForEntry(): Long =
            minOf(maxEntryBytes - entryBytes, maxTotalBytes - totalBytes).coerceAtLeast(0)
    }

    enum class SortMode { NAME, SIZE, TYPE }

    data class Item(val fullName: String, val displayName: String, val isDirectory: Boolean, val size: Long)

    /** Folders first, then files; ties break on natural name order so the result is predictable. */
    fun sort(items: List<Item>, mode: SortMode): List<Item> {
        val byName = Comparator<Item> { a, b -> NaturalSort.compare(a.displayName, b.displayName) }
        val fileOrder: Comparator<Item> = when (mode) {
            SortMode.NAME -> byName
            SortMode.SIZE -> compareByDescending<Item> { it.size }.then(byName)
            SortMode.TYPE -> compareBy<Item> { FileClassifier.extensionOf(it.displayName) }.then(byName)
        }
        val folders = items.filter { it.isDirectory }.sortedWith(byName)
        val files = items.filter { !it.isDirectory }.sortedWith(fileOrder)
        return folders + files
    }

    fun extensionLabel(name: String): String =
        FileClassifier.extensionOf(name).uppercase(Locale.ROOT).ifBlank { "File" }
}
