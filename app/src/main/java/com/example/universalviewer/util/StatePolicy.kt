package com.example.universalviewer.util

/**
 * Decides which remembered per-document state to forget. Pure: the store hands in every preference key, a
 * "last opened" index and the clock, and gets back the keys to delete and the new index.
 *
 * Per-document keys end in the 64-hex-digit hash of the document's URI (`<setting>_<hash>`); everything else (text
 * size, fit mode, ...) is a global setting and is never touched. There is no list of documents anywhere in the app:
 * the index holds hashes only, so it cannot become a "recent files" screen.
 */
object StatePolicy {
    const val MAX_DOCUMENTS = 300
    const val MAX_AGE_MS = 180L * 24 * 60 * 60 * 1000
    const val SCHEMA = 2

    private val HASH = Regex("[0-9a-f]{64}")

    /** The document hash a preference key belongs to, or null for global settings and bookkeeping keys. */
    fun documentHash(key: String): String? {
        if (key.length < 66) return null
        val cut = key.length - 64
        if (key[cut - 1] != '_') return null
        val hash = key.substring(cut)
        return if (HASH.matches(hash)) hash else null
    }

    fun parseIndex(raw: String?): LinkedHashMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        if (raw.isNullOrEmpty()) return out
        for (entry in raw.split(';')) {
            val eq = entry.indexOf('=')
            if (eq != 64) continue
            val hash = entry.substring(0, 64)
            if (!HASH.matches(hash)) continue
            val ts = entry.substring(eq + 1).toLongOrNull() ?: continue
            out[hash] = ts
        }
        return out
    }

    fun serializeIndex(index: Map<String, Long>): String =
        index.entries.joinToString(";") { "${it.key}=${it.value}" }

    class Plan(val deleteKeys: List<String>, val forgottenDocuments: Set<String>, val index: Map<String, Long>)

    fun plan(allKeys: Collection<String>, index: Map<String, Long>, now: Long,
             maxDocuments: Int = MAX_DOCUMENTS, maxAgeMs: Long = MAX_AGE_MS): Plan {
        val byDoc = HashMap<String, MutableList<String>>()
        for (key in allKeys) documentHash(key)?.let { byDoc.getOrPut(it) { ArrayList() }.add(key) }

        // Documents that have state but were never indexed (older versions) start their clock now.
        val times = HashMap<String, Long>()
        for (hash in byDoc.keys) times[hash] = index[hash] ?: now

        val forget = HashSet<String>()
        for ((hash, ts) in times) if (now - ts > maxAgeMs) forget.add(hash)
        val alive = times.filterKeys { it !in forget }
        if (alive.size > maxDocuments) {
            val oldestFirst = alive.entries.sortedBy { it.value }
            for (i in 0 until alive.size - maxDocuments) forget.add(oldestFirst[i].key)
        }

        val delete = ArrayList<String>()
        for (hash in forget) byDoc[hash]?.let { delete.addAll(it) }
        val newIndex = LinkedHashMap<String, Long>()
        for ((hash, ts) in times.entries.sortedBy { it.value }.map { it.key to it.value }) if (hash !in forget) newIndex[hash] = ts
        return Plan(delete, forget, newIndex)
    }
}
