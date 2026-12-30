package com.personalserver.app.storage

import java.util.concurrent.ConcurrentHashMap

/**
 * The last size and free space seen for each storage, kept in memory and in a small preference so the cards of Home show numbers the
 * moment the app opens instead of "…" until the phone has answered. A figure is never trusted as current just because it is cached:
 * [isFresh] says whether it is recent enough to skip asking again, and the screens still ask in the background and replace it.
 * Pure Kotlin (no Android types) so every rule is unit tested.
 */
class SpaceCache(private val store: KeyValueStore?, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private class Entry(val info: StorageInfo, val at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    init { load() }

    fun get(id: String): StorageInfo? = entries[id]?.info

    /** Milliseconds since [id] was read, or [Long.MAX_VALUE] when it never was. */
    fun ageOf(id: String): Long = entries[id]?.let { (clock() - it.at).coerceAtLeast(0) } ?: Long.MAX_VALUE

    fun isFresh(id: String, ttlMs: Long): Boolean = ageOf(id) <= ttlMs

    /** Everything known, for drawing a screen at once. */
    fun snapshot(): Map<String, StorageInfo> = entries.mapValues { it.value.info }

    fun put(id: String, info: StorageInfo) {
        // A storage that reports no size at all is not a reading: keep the last good one.
        if (info.total <= 0) return
        entries[id] = Entry(info.copy(label = null), clock())
        save()
    }

    fun forget(id: String) { if (entries.remove(id) != null) save() }

    /**
     * Drops every local storage that is no longer mounted (an SD card taken out), so its old size is not shown for the next card. Only
     * the storages of this phone are touched: the sizes of Google accounts kept in the same cache are not [isLocalVolume].
     */
    fun retain(mounted: Set<String>) {
        var changed = false
        for (k in entries.keys.toList()) if (isLocalVolume(k) && k !in mounted) { entries.remove(k); changed = true }
        if (changed) save()
    }

    private fun save() {
        val s = store ?: return
        try {
            s.putString(KEY, entries.entries.joinToString("\n") { (id, e) -> listOf(id, e.info.total, e.info.free, e.at).joinToString("\t") })
        } catch (_: Exception) { }
    }

    private fun load() {
        val raw = try { store?.getString(KEY, null) } catch (_: Exception) { null } ?: return
        for (line in raw.lineSequence()) {
            val p = line.split('\t')
            if (p.size != 4) continue
            val total = p[1].toLongOrNull() ?: continue
            val free = p[2].toLongOrNull() ?: continue
            val at = p[3].toLongOrNull() ?: continue
            if (total > 0 && free in 0..total) entries[p[0]] = Entry(StorageInfo(total, free), at)
        }
    }

    companion object {
        private const val KEY = "space.cache"

        /** The ids of this phone's own storages: the internal storage and each SD card or USB drive (see VolumeCatalog). */
        fun isLocalVolume(id: String) = id == "phone" || id.startsWith("vol:")
    }
}
