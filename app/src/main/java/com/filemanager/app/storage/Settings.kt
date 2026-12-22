package com.filemanager.app.storage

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

/** What the file manager remembers between launches. Every value has a safe default and survives a corrupt stored value. */
class FmSettings(private val store: KeyValueStore) {

    var viewMode: ViewMode
        get() = ViewMode.values().firstOrNull { it.name == store.getString(KEY_VIEW, null) } ?: ViewMode.LIST
        set(v) = store.putString(KEY_VIEW, v.name)

    var sort: SortSpec
        get() = SortSpec.decode(store.getString(KEY_SORT, null))
        set(v) = store.putString(KEY_SORT, v.encode())

    var showHidden: Boolean
        get() = store.getBoolean(KEY_HIDDEN, false)
        set(v) = store.putBoolean(KEY_HIDDEN, v)

    /** Search every location instead of only the one being browsed. */
    var searchAllLocations: Boolean
        get() = store.getBoolean(KEY_SEARCH_ALL, false)
        set(v) = store.putBoolean(KEY_SEARCH_ALL, v)

    /** Whether Common Storage and Drive sync may use mobile data (default: Wi-Fi only). */
    var syncOnMobileData: Boolean
        get() = store.getBoolean(KEY_MOBILE, false)
        set(v) = store.putBoolean(KEY_MOBILE, v)

    /**
     * What happens when a file is tapped in the file manager. On (the default): Android's own "Open with" chooser decides, so the app
     * the person already made the default for that kind of file opens it, and File Manager's viewers are one of the choices. Off: the
     * file always opens in File Manager's own viewer.
     */
    var openWithSystemChoice: Boolean
        get() = store.getBoolean(KEY_OPEN_SYSTEM, true)
        set(v) = store.putBoolean(KEY_OPEN_SYSTEM, v)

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
    }
}
