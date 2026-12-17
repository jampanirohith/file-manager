package com.filemanager.app.storage

import java.util.Locale

/** The length of a video as the grid badge shows it: "00:19", or "1:02:03" from one hour on. */
object DurationText {
    fun format(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%02d:%02d", m, s)
    }
}

/** The headings of a list that is sorted by size: "1 MB–10 MB", like the system file managers. */
object SizeGroups {
    private const val KB = 1024L
    private const val MB = KB * 1024
    private const val GB = MB * 1024

    fun label(bytes: Long): String = when {
        bytes < 0 -> "Unknown size"
        bytes >= GB -> "1 GB or more"
        bytes >= 100 * MB -> "100 MB–1 GB"
        bytes >= 10 * MB -> "10 MB–100 MB"
        bytes >= MB -> "1 MB–10 MB"
        bytes >= 100 * KB -> "100 KB–1 MB"
        else -> "Under 100 KB"
    }
}

/** The tabs above the Documents list. Everything that is not Word, Excel, PowerPoint or PDF (plain text, Markdown, HTML, e-books) is under TXT. */
enum class DocTab(val label: String) {
    ALL("All"), DOC("DOC"), XLS("XLS"), PPT("PPT"), PDF("PDF"), TXT("TXT");

    fun matches(fileName: String): Boolean = this == ALL || of(fileName) == this

    companion object {
        private val doc = setOf("doc", "docx", "dot", "dotx", "docm", "odt", "rtf")
        private val xls = setOf("xls", "xlsx", "xlsm", "xlt", "xltx", "ods", "csv", "tsv")
        private val ppt = setOf("ppt", "pptx", "pptm", "pps", "ppsx", "odp")

        /** Which of DOC, XLS, PPT, PDF or TXT a document belongs to. Never ALL. */
        fun of(fileName: String): DocTab {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when (ext) {
                "pdf" -> PDF
                in doc -> DOC
                in xls -> XLS
                in ppt -> PPT
                else -> TXT
            }
        }
    }
}

/** One album of the Photos screen: a folder that holds pictures, its newest picture as the cover, and how many there are. */
class Album(val folder: String, val name: String, val cover: StorageItem, val count: Int)

object Albums {
    /**
     * The folders that hold [images], newest cover first, except that Camera and Screenshots come first (in that order) when present,
     * because that is where a phone's own pictures are. A picture in the top level of a storage is in an album named after the storage.
     */
    fun group(images: List<StorageItem>): List<Album> {
        val byFolder = LinkedHashMap<String, MutableList<StorageItem>>()
        for (item in images) {
            val folder = folderOf(item) ?: continue
            byFolder.getOrPut(folder) { ArrayList() } += item
        }
        val albums = byFolder.map { (folder, list) ->
            val cover = list.maxByOrNull { it.modifiedAt } ?: list.first()
            Album(folder, nameOf(folder, cover), cover, list.size)
        }
        fun rank(a: Album) = when (a.name.lowercase(Locale.ROOT)) { "camera" -> 0; "screenshots" -> 1; else -> 2 }
        return albums.sortedWith(compareBy<Album> { rank(it) }.thenByDescending { it.cover.modifiedAt })
    }

    /** The pictures of [folder], in the order they came. */
    fun inFolder(images: List<StorageItem>, folder: String): List<StorageItem> = images.filter { folderOf(it) == folder }

    fun folderOf(item: StorageItem): String? = item.parentId ?: item.itemId.substringBeforeLast('/', "").ifEmpty { null }

    private fun nameOf(folder: String, cover: StorageItem): String {
        val inRoot = cover.relativePath != null && !cover.relativePath.contains('/')
        if (inRoot) return cover.sourceLabel?.takeIf { it.isNotBlank() } ?: "Storage"
        return folder.trimEnd('/').substringAfterLast('/').ifEmpty { cover.sourceLabel ?: "Storage" }
    }
}
