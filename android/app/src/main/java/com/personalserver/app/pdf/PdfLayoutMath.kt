package com.personalserver.app.pdf

import kotlin.math.max
import kotlin.math.min

/**
 * The PDF viewer's one automatic layout, kept free of Android types so it can be unit tested.
 *
 * Every page is as wide as the screen (minus the side margin), like the Google PDF viewer: a portrait page fills the width and is
 * read by scrolling; a landscape page is simply shorter. Each page is scaled on its own, so mixed page sizes stay readable.
 * Page height is never raised to a minimum and is never derived from the screen height, so showing a keyboard or a bar never
 * re-lays out the pages. Scales are pixels per point at zoom 1.
 *
 * Page sizes are learned progressively (a page's real size is only known once it has been opened), so [layout] is meant to be
 * called repeatedly as sizes arrive, and [anchorOf] / [offsetOf] carry the reader's position across each re-layout: the page at
 * the top of the screen and how far into it the screen starts. Page 4000 turning out taller than estimated therefore moves
 * everything below it, never the page being read.
 */
object PdfLayoutMath {

    /** Scale that makes a page of [pageWidthPt] points exactly [availW] pixels wide. Finite and positive for any input. */
    fun fitWidthScale(pageWidthPt: Float, availW: Float): Float = max(1f, availW) / max(1f, pageWidthPt)

    /** All positions at zoom 1, in px. [tops] is where each page starts; [contentH] includes the closing gap. */
    class Layout(
        val tops: FloatArray,
        val dispW: FloatArray,
        val dispH: FloatArray,
        val scales: FloatArray,
        val contentW: Float,
        val contentH: Float
    ) {
        val count: Int get() = tops.size
    }

    /**
     * The width most pages share (widths within 2 pt count as equal; a tie goes to the width that reached the count first). It is
     * what "fit to the screen" means for the whole document, so a page of any other size is drawn in proportion to it.
     */
    fun referenceWidth(widths: FloatArray): Float {
        if (widths.isEmpty()) return 1f
        val counts = HashMap<Int, Int>()
        var bestCount = 0
        var bestWidth = max(1f, widths[0])
        for (w in widths) {
            val v = max(1f, w)
            val key = Math.round(v / 2f)
            val c = (counts[key] ?: 0) + 1
            counts[key] = c
            if (c > bestCount) { bestCount = c; bestWidth = v }
        }
        return bestWidth
    }

    /**
     * Pages keep their real proportions *to each other*: one scale for the whole document, chosen so the usual page is as wide as the
     * screen. A smaller page (A5 among A4s, a receipt) is drawn smaller and centred; a page wider than the usual one (a landscape page
     * in a portrait document) is shrunk just enough to fit the screen, so nothing ever runs off the side at zoom 1.
     */
    fun layout(widths: FloatArray, heights: FloatArray, viewWidth: Float, margin: Float, gap: Float): Layout {
        val n = widths.size
        val tops = FloatArray(n)
        val dispW = FloatArray(n)
        val dispH = FloatArray(n)
        val scales = FloatArray(n)
        val availW = max(1f, viewWidth - 2 * margin)
        var y = gap
        var maxW = 0f
        val common = fitWidthScale(referenceWidth(widths), availW)
        for (i in 0 until n) {
            val s = min(common, fitWidthScale(widths[i], availW))
            scales[i] = s
            dispW[i] = max(1f, widths[i]) * s
            dispH[i] = max(1f, heights[i]) * s
            tops[i] = y
            y += dispH[i] + gap
            maxW = max(maxW, dispW[i] + 2 * margin)
        }
        return Layout(tops, dispW, dispH, scales, max(viewWidth, maxW), y)
    }

    /** The page whose slot (including half the gap above it) contains content position [cy]. Binary search. */
    fun pageAt(tops: FloatArray, gap: Float, cy: Float): Int {
        if (tops.isEmpty()) return 0
        var lo = 0
        var hi = tops.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (tops[mid] - gap / 2f <= cy) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** A position in the document that survives re-layout: a page and the fraction of that page's height above the viewport top. */
    class Anchor(val page: Int, val fraction: Float)

    fun anchorOf(l: Layout, gap: Float, contentY: Float): Anchor {
        if (l.count == 0) return Anchor(0, 0f)
        val page = pageAt(l.tops, gap, contentY)
        val h = max(1f, l.dispH[page])
        return Anchor(page, ((contentY - l.tops[page]) / h).coerceIn(0f, 1f))
    }

    /** Content position of [anchor] in layout [l]. */
    fun offsetOf(l: Layout, anchor: Anchor): Float {
        if (l.count == 0) return 0f
        val p = anchor.page.coerceIn(0, l.count - 1)
        return l.tops[p] + anchor.fraction * l.dispH[p]
    }
}
