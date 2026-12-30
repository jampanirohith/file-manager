package com.personalserver.app.storage

/** A tiny key-value store, so settings can be tested without Android (the app backs it with SharedPreferences). */
interface KeyValueStore {
    fun getString(key: String, default: String?): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

class MapKeyValueStore : KeyValueStore {
    private val map = HashMap<String, Any?>()
    override fun getString(key: String, default: String?) = map[key] as? String ?: default
    override fun putString(key: String, value: String?) { map[key] = value }
    override fun getBoolean(key: String, default: Boolean) = map[key] as? Boolean ?: default
    override fun putBoolean(key: String, value: Boolean) { map[key] = value }
}

enum class ViewMode { LIST, GRID }

/** The appearance of the whole app. Dark is the default; System follows the phone's own dark mode. */
enum class ThemeChoice(val label: String, val detail: String) {
    DARK("Dark", "True black"),
    LIGHT("Light", "White surfaces"),
    SYSTEM("Follow system", "Matches the phone");

    companion object {
        const val KEY = "fm.theme"
        /** A stored value (or nothing, or something corrupt) as a choice. Unknown values give the default, Dark. */
        fun parse(stored: String?): ThemeChoice = values().firstOrNull { it.name == stored } ?: DARK
    }
}

/**
 * How big everything in the app is drawn: the whole screen is scaled together (text, icons, rows), like Android's own "Display size".
 * Medium is the default: a touch smaller than the size the phone asks for, so more fits on the screen without anything looking tiny. Small
 * was an earlier default and turned out to be too small; Phone size is exactly what the phone sets.
 */
enum class DisplaySize(val label: String, val detail: String, val scale: Float) {
    COMPACT("Small", "More on the screen", 0.9f),
    MEDIUM("Medium", "Recommended", 0.95f),
    STANDARD("Phone size", "The size your phone sets", 1.0f),
    LARGE("Large", "A little bigger", 1.1f);

    companion object {
        const val KEY = "fm.display_size"
        val DEFAULT = MEDIUM
        /** A stored value (or nothing, or something corrupt) as a choice. Unknown values give the default, Medium. */
        fun parse(stored: String?): DisplaySize = values().firstOrNull { it.name == stored } ?: DEFAULT
    }
}

/** What the file manager remembers between launches. Every value has a safe default and survives a corrupt stored value. */
class FmSettings(private val store: KeyValueStore) {

    // Asked for by every row of the list while it is laid out and bound (getItemViewType), so it is read from the file once and kept: it only
    // changes through this property.
    @Volatile private var viewModeNow: ViewMode? = null
    var viewMode: ViewMode
        get() = viewModeNow ?: (ViewMode.entries.firstOrNull { it.name == store.getString(KEY_VIEW, null) } ?: ViewMode.LIST).also { viewModeNow = it }
        set(v) { viewModeNow = v; store.putString(KEY_VIEW, v.name) }

    var sort: SortSpec
        get() = SortSpec.decode(store.getString(KEY_SORT, null))
        set(v) = store.putString(KEY_SORT, v.encode())

    var showHidden: Boolean
        get() = store.getBoolean(KEY_HIDDEN, false)
        set(v) = store.putBoolean(KEY_HIDDEN, v)

    /** Dark, light or follow the phone. Applied by [com.personalserver.app.UvTheme.apply], which also recreates the open screens. */
    var themeChoice: ThemeChoice
        get() = ThemeChoice.parse(store.getString(ThemeChoice.KEY, null))
        set(v) = store.putString(ThemeChoice.KEY, v.name)

    /** How big the whole app is drawn (see [DisplaySize]). Read at once when a screen opens, from the same file, so it is known before the services start. */
    var displaySize: DisplaySize
        get() = DisplaySize.parse(store.getString(DisplaySize.KEY, null))
        set(v) = store.putString(DisplaySize.KEY, v.name)

    /** How soon the private vault locks itself after Personal Server is left. */
    var vaultLockAfter: com.personalserver.app.vault.LockAfter
        get() = com.personalserver.app.vault.LockAfter.parse(store.getString(com.personalserver.app.vault.LockAfter.KEY, null))
        set(v) = store.putString(com.personalserver.app.vault.LockAfter.KEY, v.name)

    /** Search every location instead of only the one being browsed. */
    var searchAllLocations: Boolean
        get() = store.getBoolean(KEY_SEARCH_ALL, false)
        set(v) = store.putBoolean(KEY_SEARCH_ALL, v)

    /** Whether other devices' files and Common Storage stay in step all the time, or only when a device is opened (see [com.personalserver.app.hub.SyncMode]). */
    var syncMode: com.personalserver.app.hub.SyncMode
        get() = com.personalserver.app.hub.SyncMode.parse(store.getString(com.personalserver.app.hub.SyncMode.KEY, null))
        set(v) = store.putString(com.personalserver.app.hub.SyncMode.KEY, v.name)

    /** Whether Common Storage and Drive sync may use mobile data (default: Wi-Fi only). */
    var syncOnMobileData: Boolean
        get() = store.getBoolean(KEY_MOBILE, false)
        set(v) = store.putBoolean(KEY_MOBILE, v)

    /**
     * What happens when a file is tapped in the file manager. On (the default): Android's own "Open with" chooser decides, so the app
     * the person already made the default for that kind of file opens it, and Personal Server's viewers are one of the choices. Off: the
     * file always opens in Personal Server's own viewer.
     */
    var openWithSystemChoice: Boolean
        get() = store.getBoolean(KEY_OPEN_SYSTEM, true)
        set(v) = store.putBoolean(KEY_OPEN_SYSTEM, v)

    /** Which Gallery albums are hidden or pinned, and whether folders with folders inside are grouped (see [AlbumPrefs]). */
    var albumPrefs: AlbumPrefs
        get() = AlbumPrefs.decode(store.getString(KEY_ALBUMS, null))
        set(v) = store.putString(KEY_ALBUMS, v.encode())

    /** Set once the user has answered the all-files explanation, so it is not shown on every launch. */
    var accessExplained: Boolean
        get() = store.getBoolean(KEY_ACCESS_EXPLAINED, false)
        set(v) = store.putBoolean(KEY_ACCESS_EXPLAINED, v)

    private companion object {
        const val KEY_VIEW = "fm.view_mode"
        const val KEY_SORT = "fm.sort"
        const val KEY_HIDDEN = "fm.show_hidden"
        const val KEY_SEARCH_ALL = "fm.search_all"
        const val KEY_MOBILE = "fm.sync_mobile"
        const val KEY_ACCESS_EXPLAINED = "fm.access_explained"
        const val KEY_OPEN_SYSTEM = "fm.open_system_choice"
        const val KEY_ALBUMS = "fm.albums"
    }
}
