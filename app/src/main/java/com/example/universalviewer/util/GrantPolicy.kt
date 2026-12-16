package com.example.universalviewer.util

/**
 * Rules for the folder grants that HTML documents ask the user for. A grant is one persisted read permission on a folder,
 * and several documents can point at the same folder, so a grant may only be released when nothing points at it any more.
 * Pure (no Android types) so it can be unit tested; the store applies the answers.
 */
object GrantPolicy {

    /** Which of [candidates] are no longer used by any of the [remaining] document-to-folder mappings. */
    fun unreferenced(candidates: Collection<String>, remaining: Collection<String>): Set<String> {
        val used = remaining.toHashSet()
        return candidates.filterTo(LinkedHashSet()) { it !in used }
    }

    class Eviction(val kept: List<String>, val evicted: List<String>)

    /** [order] runs oldest to newest. Keeps the newest [limit] folders and names the older ones, whose grants must be released. */
    fun evict(order: List<String>, limit: Int): Eviction {
        val cut = (order.size - limit.coerceAtLeast(0)).coerceAtLeast(0)
        return Eviction(order.drop(cut), order.take(cut))
    }
}
