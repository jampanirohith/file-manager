package com.filemanager.app.storage

import com.filemanager.app.NaturalSort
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

/** How a song is written in the Music lists: its name without the extension, and "3:45 | 4.2 MB" under it. Pure; unit tested. */
object SongText {
    fun title(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    /** "3:45", or "1:02:03" from one hour on; empty when the length is not known. */
    fun length(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    fun subtitle(durationMs: Long, size: Long): String = listOf(length(durationMs), PathUtil.formatSize(size)).filter { it.isNotEmpty() }.joinToString(" | ")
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

/** The two tabs of the Gallery: every picture and video together (newest first), or the folders they are in. */
enum class GalleryTab(val label: String) { ALL("Photos"), ALBUMS("Albums") }

/** What the Gallery shows: pictures and videos together, only pictures, or only videos. */
enum class GalleryFilter(val label: String, val emptyText: String) {
    ALL("Photos and videos", "No photos or videos"),
    PHOTOS("Photos", "No photos"),
    VIDEOS("Videos", "No videos");

    fun matches(fileName: String): Boolean = when (this) {
        ALL -> true
        PHOTOS -> Categories.matches(Category.IMAGES, fileName)
        VIDEOS -> Categories.matches(Category.VIDEOS, fileName)
    }
}

/** The date headings of the Gallery: the pictures and videos of one day sit under one heading. */
object DateGroups {

    // Made once per language: a formatter built from a pattern is slow to make, and a long Gallery needs one heading per day.
    private val formats = java.util.concurrent.ConcurrentHashMap<java.util.Locale, Pair<java.time.format.DateTimeFormatter, java.time.format.DateTimeFormatter>>()
    private fun formats(locale: java.util.Locale) = formats.getOrPut(locale) {
        java.time.format.DateTimeFormatter.ofPattern("d MMMM", locale) to java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", locale)
    }

    /** The heading of the day that holds [millis], as of [now]: Today, Yesterday, a weekday for the rest of the week, then the date. */
    fun label(millis: Long, now: Long, zone: java.time.ZoneId, locale: java.util.Locale): String {
        if (millis <= 0L) return "No date"
        val day = java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return labelOf(day, today, locale)
    }

    private fun labelOf(day: java.time.LocalDate, today: java.time.LocalDate, locale: java.util.Locale): String {
        val ago = java.time.temporal.ChronoUnit.DAYS.between(day, today)
        return when {
            ago == 0L -> "Today"
            ago == 1L -> "Yesterday"
            ago in 2L..6L -> day.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, locale)
            day.year == today.year -> day.format(formats(locale).first)
            else -> day.format(formats(locale).second)
        }
    }

    /**
     * The headings for a list that is sorted by date: for each of [dates] (milliseconds, in list order) the heading it starts, or null when
     * it belongs to the same day as the one before it. A day is worked out once, not once per picture, so a long list costs one pass.
     */
    fun starts(dates: List<Long>, now: Long, zone: java.time.ZoneId, locale: java.util.Locale): List<String?> {
        val out = ArrayList<String?>(dates.size)
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        var from = Long.MAX_VALUE
        var until = Long.MIN_VALUE
        var inUnknown = false
        for (m in dates) {
            when {
                m <= 0L -> { out += if (inUnknown) null else "No date"; inUnknown = true; from = Long.MAX_VALUE; until = Long.MIN_VALUE }
                m >= from && m < until -> out += null
                else -> {
                    val day = java.time.Instant.ofEpochMilli(m).atZone(zone).toLocalDate()
                    from = day.atStartOfDay(zone).toInstant().toEpochMilli()
                    until = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    inUnknown = false
                    out += labelOf(day, today, locale)
                }
            }
        }
        return out
    }
}

/**
 * The rows of a list that has a heading above some of its entries (the Gallery grouped by day): which row holds which entry, and which rows
 * are headings. [headings] has one slot per entry: the heading that starts at that entry, or null. Pure; unit tested.
 */
class HeadedRows(entryCount: Int, headings: List<String?>) {
    private val texts = ArrayList<String>()
    /** Per row: the number of its entry, or -(n + 1) for the n-th heading. */
    private val rows = IntArray(entryCount + headings.take(entryCount).count { it != null })
    private val entryRows = IntArray(entryCount)

    init {
        var at = 0
        for (i in 0 until entryCount) {
            headings.getOrNull(i)?.let { rows[at++] = -(texts.size + 1); texts += it }
            entryRows[i] = at
            rows[at++] = i
        }
    }

    /** How many rows there are: the entries and their headings. */
    val count: Int get() = rows.size

    fun isHeading(row: Int): Boolean = rows.getOrElse(row) { 0 } < 0

    /** The number of the entry in [row]; -1 for a heading or a row that is not there. */
    fun entryAt(row: Int): Int = rows.getOrElse(row) { -1 }.let { if (it >= 0) it else -1 }

    /** The row that holds entry number [entry]; -1 when there is no such entry. */
    fun rowOf(entry: Int): Int = entryRows.getOrElse(entry) { -1 }

    /** The text of the heading in [row]; null when the row is an entry or is not there. */
    fun headingAt(row: Int): String? = rows.getOrElse(row) { 0 }.let { if (it < 0) texts.getOrNull(-it - 1) else null }
}

/** One album of the Gallery, or one folder of the Music screen: a folder that holds pictures, videos or songs, its newest file as the cover, and how many there are. */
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

    /** The folders that hold [songs], in alphabetical order (the Music screen). A song in the top level of a storage is in a folder named after the storage. */
    fun folders(songs: List<StorageItem>): List<Album> {
        val byFolder = LinkedHashMap<String, MutableList<StorageItem>>()
        for (item in songs) {
            val folder = folderOf(item) ?: continue
            byFolder.getOrPut(folder) { ArrayList() } += item
        }
        return byFolder.map { (folder, list) ->
            val cover = list.maxByOrNull { it.modifiedAt } ?: list.first()
            Album(folder, nameOf(folder, cover), cover, list.size)
        }.sortedWith { a, b -> NaturalSort.compare(a.name, b.name).let { if (it != 0) it else a.folder.compareTo(b.folder) } }
    }

    /** Where [album] is, for telling two folders of the same name apart: the folder it is in, or its storage when it is at the top. */
    fun where(album: Album): String {
        val rel = album.cover.relativePath ?: return album.cover.sourceLabel.orEmpty()
        val parent = rel.substringBeforeLast('/', "").substringBeforeLast('/', "")
        return parent.ifEmpty { album.cover.sourceLabel.orEmpty() }
    }

    /** The names that more than one of [albums] has. */
    fun duplicateNames(albums: List<Album>): Set<String> = albums.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys

    /** The files of [folder], in the order they came. */
    fun inFolder(images: List<StorageItem>, folder: String): List<StorageItem> = images.filter { folderOf(it) == folder }

    fun folderOf(item: StorageItem): String? = item.parentId ?: item.itemId.substringBeforeLast('/', "").ifEmpty { null }

    private fun nameOf(folder: String, cover: StorageItem): String {
        val inRoot = cover.relativePath != null && !cover.relativePath.contains('/')
        if (inRoot) return cover.sourceLabel?.takeIf { it.isNotBlank() } ?: "Storage"
        return folder.trimEnd('/').substringAfterLast('/').ifEmpty { cover.sourceLabel ?: "Storage" }
    }
}
