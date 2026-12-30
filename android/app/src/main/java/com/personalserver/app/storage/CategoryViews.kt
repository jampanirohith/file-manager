package com.personalserver.app.storage

import com.personalserver.app.NaturalSort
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

/**
 * One album of the Gallery, or one folder of the Music screen: a folder that holds pictures, videos or songs, its newest file as the cover, and how
 * many there are. A *group* is an album that stands for a folder with folders inside (a "Movies/Show" with a season in each): [children] are its
 * albums, [count] is every file in all of them, and [relFolder] is where it is on its storage.
 */
class Album(
    val folder: String,
    val name: String,
    val cover: StorageItem,
    val count: Int,
    val children: List<Album> = emptyList(),
    /** The folder's path below the root of its storage ("Movies/Show"), empty for the top of a storage. */
    val relFolder: String = ""
) {
    val isGroup: Boolean get() = children.isNotEmpty()
}

/**
 * What the person decided about the Gallery's albums: which are hidden (they, and the pictures in them, are left out of the Gallery), which are pinned
 * to the top (in the order they were pinned), and whether a folder with folders inside is shown as one group. A folder is named by its full path.
 */
class AlbumPrefs(val hidden: Set<String> = emptySet(), val pinned: List<String> = emptyList(), val group: Boolean = true) {

    /** True when [folder] is a hidden album or lies inside one. */
    fun hides(folder: String): Boolean = hidden.isNotEmpty() && hidden.any { folder == it || folder.startsWith("$it/") }

    fun withHidden(folder: String, hide: Boolean) = AlbumPrefs(if (hide) hidden + folder else hidden - folder, if (hide) pinned - folder else pinned, group)
    fun withPinned(folder: String, pin: Boolean) = AlbumPrefs(hidden, if (pin) (pinned - folder) + folder else pinned - folder, group)
    fun withGroup(on: Boolean) = AlbumPrefs(hidden, pinned, on)

    /** The same decisions after the folder [from] became [to] (an album was renamed or moved on disk). */
    fun renamed(from: String, to: String): AlbumPrefs {
        fun move(f: String) = if (f == from) to else if (f.startsWith("$from/")) to + f.substring(from.length) else f
        return AlbumPrefs(hidden.map(::move).toSet(), pinned.map(::move), group)
    }

    fun encode(): String = buildString {
        append(if (group) "g=1" else "g=0")
        hidden.sorted().forEach { append('\n').append("h:").append(it) }
        pinned.forEach { append('\n').append("p:").append(it) }
    }

    companion object {
        val DEFAULT = AlbumPrefs()
        fun decode(text: String?): AlbumPrefs {
            if (text.isNullOrEmpty()) return DEFAULT
            var group = true
            val hidden = LinkedHashSet<String>()
            val pinned = ArrayList<String>()
            for (line in text.split('\n')) when {
                line == "g=0" -> group = false
                line.startsWith("h:") && line.length > 2 -> hidden += line.substring(2)
                line.startsWith("p:") && line.length > 2 -> pinned += line.substring(2)
            }
            return AlbumPrefs(hidden, pinned.distinct(), group)
        }
    }
}

object Albums {
    /** The first folder of a path that are only the usual places for files, never a name to group under (DCIM/Camera is "Camera", not "DCIM"). */
    private val STANDARD_TOPS = setOf(
        "dcim", "pictures", "movies", "download", "downloads", "documents", "music", "podcasts", "recordings", "ringtones", "notifications", "alarms", "audiobooks"
    )

    /** What groups by its own name: nothing below these is ever pulled into a group (apps keep their media in there). */
    private val NEVER_GROUPED = setOf("android")

    /**
     * The folders that hold [images], newest cover first, except that Camera and Screenshots come first (in that order) when present,
     * because that is where a phone's own pictures are. A picture in the top level of a storage is in an album named after the storage.
     */
    fun group(images: List<StorageItem>): List<Album> = layout(images, AlbumPrefs(group = false))

    /**
     * What the Albums tab shows: one card per folder of [images], except that a folder with folders inside it that hold pictures or videos
     * is one card (a group; it opens to its folders), so a "Movies/Show" with twelve seasons is one card and not twelve. Hidden folders are
     * left out. Pinned ones come first, then Camera and Screenshots, then the rest by their newest picture.
     */
    fun layout(images: List<StorageItem>, prefs: AlbumPrefs = AlbumPrefs.DEFAULT): List<Album> {
        val byFolder = LinkedHashMap<String, MutableList<StorageItem>>()
        for (item in images) {
            val folder = folderOf(item) ?: continue
            if (prefs.hides(folder)) continue
            byFolder.getOrPut(folder) { ArrayList() } += item
        }
        val plain = byFolder.map { (folder, list) ->
            val cover = list.maxByOrNull { it.modifiedAt } ?: list.first()
            Album(folder, nameOf(folder, cover), cover, list.size, relFolder = relFolderOf(cover))
        }
        val shown = if (prefs.group) groupUp(plain).filter { !prefs.hides(it.folder) } else plain
        fun rank(a: Album): Int {
            val pin = prefs.pinned.indexOf(a.folder)
            if (pin >= 0) return pin
            return prefs.pinned.size + when (a.name.lowercase(Locale.ROOT)) { "camera" -> 0; "screenshots" -> 1; else -> 2 }
        }
        return shown.sortedWith(compareBy<Album> { rank(it) }.thenByDescending { it.cover.modifiedAt })
    }

    /** The first folder of [rel] that is not one of the usual places, and everything above it: "Movies/Show/S1" -> "Movies/Show". Null when there is none. */
    fun groupRoot(rel: String): String? {
        if (rel.isEmpty()) return null
        val parts = rel.split('/')
        if (parts[0].lowercase(Locale.ROOT) in NEVER_GROUPED) return null
        val at = if (parts[0].lowercase(Locale.ROOT) in STANDARD_TOPS) 1 else 0
        if (at >= parts.size) return null
        return parts.subList(0, at + 1).joinToString("/")
    }

    private fun groupUp(plain: List<Album>): List<Album> {
        val buckets = LinkedHashMap<String, MutableList<Album>>()
        val single = ArrayList<Album>()
        for (a in plain) {
            val root = groupRoot(a.relFolder)
            if (root == null) { single += a; continue }
            buckets.getOrPut(a.cover.storageId + "|" + root) { ArrayList() } += a
        }
        val out = ArrayList<Album>(single)
        for ((key, members) in buckets) {
            if (members.size < 2) { out += members; continue }
            val rootRel = key.substringAfter('|')
            // The folder of the group on the storage, found from any member: its own folder with what lies below the group's folder cut off.
            val first = members[0]
            val below = first.relFolder.removePrefix(rootRel)
            val rootAbs = if (below.isEmpty()) first.folder else first.folder.removeSuffix(below)
            val rootName = rootRel.substringAfterLast('/')
            val children = members.map { m ->
                val under = m.relFolder.removePrefix(rootRel).trimStart('/')
                val label = if (under.isEmpty()) rootName else under.replace("/", " \u203A ")
                Album(m.folder, label, m.cover, m.count, relFolder = m.relFolder)
            }.sortedWith { a, b -> NaturalSort.compare(a.name, b.name) }
            val cover = members.maxByOrNull { it.cover.modifiedAt }!!.cover
            out += Album(rootAbs, rootName, cover, members.sumOf { it.count }, children, rootRel)
        }
        return out
    }

    private fun relFolderOf(cover: StorageItem): String = cover.relativePath?.substringBeforeLast('/', "").orEmpty()

    /** The albums inside the group at [groupFolder] (null when there is no such group). */
    fun childrenOf(albums: List<Album>, groupFolder: String): List<Album>? = albums.firstOrNull { it.isGroup && it.folder == groupFolder }?.children

    /** The pictures of the group at [groupFolder]: every file in its folders. */
    fun inGroup(images: List<StorageItem>, groupFolder: String): List<StorageItem> =
        images.filter { val f = folderOf(it); f != null && (f == groupFolder || f.startsWith("$groupFolder/")) }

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
