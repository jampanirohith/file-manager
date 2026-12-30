package com.personalserver.app

import java.util.Locale

/**
 * Rules for when several files are one collection the user steps through, and how a granted folder is turned into one.
 * Android-free so it can be unit tested.
 *
 * The principle: a collection is only ever what the user actually handed over — several files shared together, or the images in a
 * folder they chose. A lone file never gets invented neighbours.
 */
object CollectionPolicy {

    /** Upper bound on items carried in one hand-off Intent (binder limits) and kept in a viewer. */
    const val MAX_ITEMS = 300

    enum class Kind { IMAGE, VIDEO }

    /** The slice [first, second) of at most [max] items of a list of [total], around position [at]: the whole list when it fits. */
    fun window(total: Int, at: Int, max: Int = MAX_ITEMS): Pair<Int, Int> {
        if (total <= max) return 0 to total
        val from = (at - max / 2).coerceIn(0, total - max)
        return from to from + max
    }

    /**
     * Several files shared together open as one collection only when every one of them is the same media kind (all pictures or
     * all videos). Mixed or other shares keep opening each file in its own window.
     */
    fun collectionKind(types: List<FileType?>): Kind? {
        if (types.size < 2) return null
        return when {
            types.all { it == FileType.IMAGE } -> Kind.IMAGE
            types.all { it == FileType.VIDEO } -> Kind.VIDEO
            else -> null
        }
    }

    class Arranged(
        /** Indexes into the original list, in the order they should be browsed. */
        val order: List<Int>,
        /** Position of the current file within [order], or -1 when the current file isn't in the folder. */
        val currentPosition: Int
    )

    /**
     * Picks the wanted files from a folder listing, sorts them in natural order (img2 before img10) and finds the current one by
     * exact name. Names are compared case-sensitively first and then case-insensitively; if more than one file matches only by case
     * the position is left unknown rather than guessed.
     */
    fun arrangeFolder(names: List<String>, currentName: String?, wanted: (String) -> Boolean): Arranged {
        val order = names.indices.filter { wanted(names[it]) }.sortedWith { a, b ->
            val c = NaturalSort.compare(names[a], names[b])
            if (c != 0) c else names[a].compareTo(names[b])
        }.take(MAX_ITEMS * 4)
        if (currentName == null) return Arranged(order, -1)
        val exact = order.indices.filter { names[order[it]] == currentName }
        if (exact.size == 1) return Arranged(order, exact[0])
        if (exact.size > 1) return Arranged(order, -1)
        val lower = currentName.lowercase(Locale.ROOT)
        val loose = order.indices.filter { names[order[it]].lowercase(Locale.ROOT) == lower }
        return Arranged(order, if (loose.size == 1) loose[0] else -1)
    }

    /** "3 / 17" */
    fun counter(index: Int, total: Int): String = "${index + 1} / $total"

    fun wrap(index: Int, delta: Int, total: Int): Int {
        if (total <= 0) return 0
        return ((index + delta) % total + total) % total
    }
}
