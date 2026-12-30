package com.personalserver.app.storage

import com.personalserver.app.NaturalSort

enum class SortKey { NAME, DATE, SIZE, TYPE }

/** Folders always come first (the plan's Browse rule); [ascending] flips the order inside each group. */
data class SortSpec(val key: SortKey = SortKey.NAME, val ascending: Boolean = true) {
    fun comparator(): Comparator<StorageItem> {
        val inner: Comparator<StorageItem> = when (key) {
            SortKey.NAME -> Comparator { a, b -> NaturalSort.compare(a.name, b.name) }
            SortKey.DATE -> Comparator { a, b -> a.modifiedAt.compareTo(b.modifiedAt) }
            SortKey.SIZE -> Comparator { a, b -> a.size.compareTo(b.size) }
            SortKey.TYPE -> Comparator { a, b ->
                val c = a.extension.compareTo(b.extension)
                if (c != 0) c else NaturalSort.compare(a.name, b.name)
            }
        }
        val directed = if (ascending) inner else inner.reversed()
        // A tie always falls back to the name so the order is total and stable between refreshes.
        return Comparator<StorageItem> { a, b -> if (a.isDirectory != b.isDirectory) (if (a.isDirectory) -1 else 1) else 0 }
            .thenComparing(directed).thenComparing { a, b -> NaturalSort.compare(a.name, b.name) }
    }

    fun encode(): String = "${key.name}:${if (ascending) "asc" else "desc"}"

    companion object {
        fun decode(text: String?): SortSpec {
            val parts = text?.split(':') ?: return SortSpec()
            val key = SortKey.values().firstOrNull { it.name == parts.getOrNull(0) } ?: SortKey.NAME
            return SortSpec(key, parts.getOrNull(1) != "desc")
        }
    }
}

object ItemFilter {
    fun visible(items: List<StorageItem>, showHidden: Boolean): List<StorageItem> =
        if (showHidden) items else items.filter { !it.isHidden }

    fun byName(items: List<StorageItem>, query: String): List<StorageItem> {
        val q = query.trim()
        return if (q.isEmpty()) items else items.filter { it.name.contains(q, ignoreCase = true) }
    }
}
