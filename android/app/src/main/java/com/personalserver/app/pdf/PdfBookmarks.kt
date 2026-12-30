package com.personalserver.app.pdf

import kotlin.math.abs

/** A place in a PDF the reader marked: a page, how far down it, and a name. [page] is zero-based. */
class PdfBookmark(val page: Int, val yFraction: Float, val label: String, val createdAt: Long) {
    /** What the list shows: the name the reader gave, or "Page N". */
    fun title(): String = label.ifBlank { "Page ${page + 1}" }
}

/**
 * The reader's own bookmarks for one PDF, and the rules for them: kept in page order, one per spot, and never more than [MAX].
 * They are stored as plain text, one line each, so a damaged entry can be skipped without losing the others.
 */
object PdfBookmarks {

    const val MAX = 300
    const val MAX_LABEL = 80

    /** Two bookmarks closer than this on the same page are the same spot. */
    private const val SAME_SPOT = 0.05f

    fun encode(list: List<PdfBookmark>): String =
        list.take(MAX).joinToString("\n") { b ->
            b.page.toString() + "\t" + String.format(java.util.Locale.ROOT, "%.4f", b.yFraction) + "\t" + b.createdAt + "\t" + clean(b.label)
        }

    fun decode(text: String?): List<PdfBookmark> {
        if (text.isNullOrBlank()) return emptyList()
        val out = ArrayList<PdfBookmark>()
        for (line in text.split('\n')) {
            val parts = line.split('\t', limit = 4)
            if (parts.size < 3) continue
            val page = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: continue
            val y = parts[1].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: continue
            val at = parts[2].toLongOrNull() ?: 0L
            out.add(PdfBookmark(page, y, clean(parts.getOrElse(3) { "" }), at))
            if (out.size >= MAX) break
        }
        return sorted(out)
    }

    /** Adds [bookmark]; a bookmark already at the same spot is replaced (so marking a page twice never makes two). */
    fun add(list: List<PdfBookmark>, bookmark: PdfBookmark): List<PdfBookmark> {
        val kept = list.filterNot { sameSpot(it, bookmark) }
        return sorted(kept + PdfBookmark(bookmark.page, bookmark.yFraction.coerceIn(0f, 1f), clean(bookmark.label), bookmark.createdAt)).take(MAX)
    }

    fun remove(list: List<PdfBookmark>, bookmark: PdfBookmark): List<PdfBookmark> = list.filterNot { it === bookmark || sameSpot(it, bookmark) }

    fun rename(list: List<PdfBookmark>, bookmark: PdfBookmark, label: String): List<PdfBookmark> =
        list.map { if (it === bookmark) PdfBookmark(it.page, it.yFraction, clean(label), it.createdAt) else it }

    /** The bookmarks on [page]. */
    fun onPage(list: List<PdfBookmark>, page: Int): List<PdfBookmark> = list.filter { it.page == page }

    fun sameSpot(a: PdfBookmark, b: PdfBookmark): Boolean = a.page == b.page && abs(a.yFraction - b.yFraction) < SAME_SPOT

    /** Drops bookmarks past the end of a document that turned out shorter than it was when they were made. */
    fun withinPages(list: List<PdfBookmark>, pageCount: Int): List<PdfBookmark> = if (pageCount <= 0) list else list.filter { it.page < pageCount }

    private fun sorted(list: List<PdfBookmark>): List<PdfBookmark> = list.sortedWith(compareBy({ it.page }, { it.yFraction }))

    private fun clean(label: String): String = label.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(MAX_LABEL)
}

/** Rules for the chapter list that need no Android. */
object PdfOutlineLogic {

    /**
     * The chapter the reader is in: the entry on the latest page that is not past [page] (the last one in the list when several share
     * it, since a section follows its chapter). -1 when none qualifies or the list is empty.
     */
    fun currentIndex(pages: List<Int>, page: Int): Int {
        var best = -1
        var bestPage = -1
        for (i in pages.indices) {
            val p = pages[i]
            if (p < 0 || p > page) continue
            if (p >= bestPage) { best = i; bestPage = p }
        }
        return best
    }

    /** True when the entry after [i] sits deeper than it: [i] is a chapter that holds sections. */
    fun hasChildren(depths: List<Int>, i: Int): Boolean = i in depths.indices && i + 1 < depths.size && depths[i + 1] > depths[i]

    /** The chapters that hold [i], nearest first (its chapter, that chapter's chapter, ...). Empty for a top-level entry. */
    fun ancestorsOf(depths: List<Int>, i: Int): List<Int> {
        var level = depths.getOrNull(i) ?: return emptyList()
        val out = ArrayList<Int>()
        for (j in i - 1 downTo 0) if (depths[j] < level) { out += j; level = depths[j] }
        return out
    }

    /**
     * The chapters that start open: the ones the current entry sits in, so the list opens on the current section with its chapter
     * showing. A book wrapped in one top-level entry would otherwise open as a single closed row, so that entry opens too.
     */
    fun initiallyOpen(depths: List<Int>, current: Int): Set<Int> {
        val open = ancestorsOf(depths, current).toMutableSet()
        while (true) {
            val shown = visibleIndices(depths, open)
            if (shown.size != 1 || !hasChildren(depths, shown[0]) || shown[0] in open) break
            open += shown[0]
        }
        return open
    }

    /** Every entry that holds sections (what "Expand all" opens). */
    fun withChildren(depths: List<Int>): Set<Int> = depths.indices.filter { hasChildren(depths, it) }.toSet()

    /**
     * The entries that show when only the chapters in [open] are open: an entry shows when every chapter above it is open. Closing a
     * chapter hides all it holds, and opening it again brings back each section as it was left. One pass; the order stays the document's.
     */
    fun visibleIndices(depths: List<Int>, open: Set<Int>): List<Int> {
        val out = ArrayList<Int>(depths.size)
        var hiding = false
        var hideBelow = 0
        for (i in depths.indices) {
            if (hiding) { if (depths[i] > hideBelow) continue else hiding = false }
            out += i
            if (hasChildren(depths, i) && i !in open) { hiding = true; hideBelow = depths[i] }
        }
        return out
    }

    /** What a search shows: every match and the chapters above it, so a match keeps its place in the book. Document order. */
    fun searchResults(titles: List<String>, depths: List<Int>, query: String): List<Int> {
        val q = query.trim()
        if (q.isEmpty()) return titles.indices.toList()
        val keep = java.util.TreeSet<Int>()
        for (i in matching(titles, q)) {
            keep += i
            keep += ancestorsOf(depths, i)
        }
        return keep.toList()
    }

    /**
     * The second line under a bookmark: where it is. An unnamed bookmark is already titled "Page N", so it only names its chapter;
     * a named one says its page and chapter. Null when there is nothing to add.
     */
    fun bookmarkDetail(label: String, page: Int, chapter: String?): String? {
        val where = chapter?.trim()?.takeIf { it.isNotEmpty() }
        return if (label.isBlank()) where else "Page ${page + 1}" + (where?.let { " | $it" } ?: "")
    }

    /** Indices of the titles that contain [query], ignoring case and surrounding spaces; every index for a blank query. */
    fun matching(titles: List<String>, query: String): List<Int> {
        val q = query.trim()
        if (q.isEmpty()) return titles.indices.toList()
        return titles.indices.filter { titles[it].contains(q, ignoreCase = true) }
    }
}
