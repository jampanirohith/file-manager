package com.personalserver.app.storage

import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType

/**
 * The kinds of file the app groups. Home shows three of them ([HomeCategories]): Gallery (pictures and videos together), Audio (shown as
 * Music, folder by folder) and APK (shown as Apps). Images and Videos on their own are what the storage analyzer counts; Downloads is a place.
 */
enum class Category(val id: String, val label: String) {
    /** Every picture and every video of this device in one list: what Home calls Gallery. */
    GALLERY("gallery", "Gallery"),
    IMAGES("images", "Images"),
    VIDEOS("videos", "Videos"),
    AUDIO("audio", "Audio"),
    DOCUMENTS("documents", "Documents"),
    DOWNLOADS("downloads", "Downloads"),
    ARCHIVES("archives", "Archives"),
    APK("apk", "APKs"),
    OTHER("other", "Other");

    companion object {
        fun fromId(id: String?): Category? = values().firstOrNull { it.id == id }
    }
}

/** The categories Home shows, in one row of three tiles. Documents and Downloads are ordinary folders in Browse; they have no tile. */
object HomeCategories {
    val ALL: List<Category> = listOf(Category.GALLERY, Category.AUDIO, Category.APK)

    /** What the person reads on the tile and at the top of the screen: Gallery, Music, Apps. */
    fun title(c: Category): String = when (c) {
        Category.GALLERY -> "Gallery"
        Category.AUDIO -> "Music"
        Category.APK -> "Apps"
        else -> c.label
    }

    /** What an empty screen of the category says. */
    fun emptyText(c: Category): String = when (c) {
        Category.GALLERY -> "No photos or videos"
        Category.AUDIO -> "No music"
        Category.APK -> "No apps"
        else -> "Nothing here"
    }

    /** What one file of the category is called in a count: "1,204 items", "86 songs", "12 files". */
    fun countText(c: Category, n: Int): String = when (c) {
        Category.AUDIO -> if (n == 1) "1 song" else "$n songs"
        else -> if (n == 1) "1 item" else "$n items"
    }
}

/** What a MediaStore query needs: a WHERE clause with `?` placeholders and its arguments. */
class Selection(val clause: String, val args: List<String>)

/** Which category a file name belongs to, and the SQL that finds a category's files. Pure; unit tested. */
object Categories {

    val APK_EXTENSIONS = setOf("apk", "apks", "xapk", "apkm")

    private val documentExtensions: Set<String> by lazy {
        FileClassifier.extensionsOf(FileType.PDF) + FileClassifier.extensionsOf(FileType.OFFICE) + FileClassifier.extensionsOf(FileType.TEXT) +
            FileClassifier.extensionsOf(FileType.MARKDOWN) + FileClassifier.extensionsOf(FileType.CSV) + FileClassifier.extensionsOf(FileType.JSON) +
            FileClassifier.extensionsOf(FileType.HTML) + setOf("epub")
    }
    private val archiveExtensions: Set<String> by lazy {
        FileClassifier.extensionsOf(FileType.ZIP) + FileClassifier.extensionsOf(FileType.SEVEN_Z) + FileClassifier.extensionsOf(FileType.COMIC) +
            FileClassifier.extensionsOf(FileType.ARCHIVE_OTHER)
    }

    /** The extensions that define [category]; empty for DOWNLOADS (a place) and OTHER (whatever is left). */
    fun extensions(category: Category): Set<String> = when (category) {
        Category.GALLERY -> FileClassifier.extensionsOf(FileType.IMAGE) + FileClassifier.extensionsOf(FileType.VIDEO)
        Category.IMAGES -> FileClassifier.extensionsOf(FileType.IMAGE)
        Category.VIDEOS -> FileClassifier.extensionsOf(FileType.VIDEO)
        Category.AUDIO -> FileClassifier.extensionsOf(FileType.AUDIO)
        Category.DOCUMENTS -> documentExtensions
        Category.ARCHIVES -> archiveExtensions
        Category.APK -> APK_EXTENSIONS
        Category.DOWNLOADS, Category.OTHER -> emptySet()
    }

    /** The kind-of-file category of a name. Never DOWNLOADS (that depends on where the file is, not what it is). */
    fun of(fileName: String): Category {
        val ext = FileClassifier.extensionOf(fileName)
        if (ext.isEmpty()) return Category.OTHER
        return when {
            ext in APK_EXTENSIONS -> Category.APK
            ext in extensions(Category.IMAGES) -> Category.IMAGES
            ext in extensions(Category.VIDEOS) -> Category.VIDEOS
            ext in extensions(Category.AUDIO) -> Category.AUDIO
            ext in archiveExtensions -> Category.ARCHIVES
            ext in documentExtensions -> Category.DOCUMENTS
            else -> Category.OTHER
        }
    }

    fun matches(category: Category, fileName: String): Boolean = when (category) {
        Category.DOWNLOADS -> true
        Category.GALLERY -> of(fileName).let { it == Category.IMAGES || it == Category.VIDEOS }
        else -> of(fileName) == category
    }

    /**
     * `_data LIKE '%.pdf' OR ...` for a set of extensions. SQLite's LIKE already ignores the case of ASCII letters, so no function is
     * needed, and Android 11+ accepts only a strict grammar in MediaStore queries (a function can be refused outright).
     * `_` and `%` cannot occur in the extensions, so nothing is escaped.
     */
    private fun extensionClause(exts: Collection<String>): Selection {
        val sorted = exts.sorted()
        return Selection(sorted.joinToString(" OR ", "(", ")") { "_data LIKE ?" }, sorted.map { "%.$it" })
    }

    /**
     * The MediaStore.Files WHERE for [category], or null when the category is not a query (Downloads is listed as a folder).
     * Images / Videos / Audio use the media type, so a picture without a known extension is still found and a permission that
     * covers only some media types (Android 13 limited access) shows exactly those. The other kinds match on extension.
     * OTHER excludes every extension that has a category of its own and every folder, so the groups never overlap.
     */
    fun selection(category: Category, downloadsRoot: String? = null): Selection? = when (category) {
        Category.GALLERY -> Selection("(media_type = ? OR media_type = ?)", listOf("1", "3"))
        Category.IMAGES -> Selection("media_type = ?", listOf("1"))
        Category.AUDIO -> Selection("media_type = ?", listOf("2"))
        Category.VIDEOS -> Selection("media_type = ?", listOf("3"))
        Category.DOCUMENTS, Category.ARCHIVES, Category.APK -> extensionClause(extensions(category))
        Category.DOWNLOADS -> null
        Category.OTHER -> {
            val known = Category.values().filter { it != Category.OTHER && it != Category.DOWNLOADS }.flatMap { extensions(it) }.toSet()
            val not = extensionClause(known)
            Selection("media_type = 0 AND format <> 12289 AND NOT ${not.clause} AND _data NOT LIKE ? AND _data NOT LIKE ?", not.args + "%/.%" + "%/Android/%")
        }
    }

    /**
     * The only ORDER BY a category query uses: a plain column, newest first, so that a very long list is cut at the newest files.
     * The order the person chose is applied in memory afterwards (the sort spec's comparator); a function such as `lower()` in an
     * ORDER BY is what newer Android versions can refuse, and a refused query used to show up as an empty category.
     */
    const val QUERY_ORDER = "date_modified DESC"

    /** Whether the media kinds are shown as a picture grid (the Gallery, Images, Videos) instead of rows. */
    fun isVisual(category: Category): Boolean = category == Category.GALLERY || category == Category.IMAGES || category == Category.VIDEOS
}
