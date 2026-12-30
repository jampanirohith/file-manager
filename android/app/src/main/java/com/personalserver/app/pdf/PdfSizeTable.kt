package com.personalserver.app.pdf

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Page sizes of a PDF that are learned *progressively*. Until a page has been opened its size is an estimate (the first page's
 * size), after that it is exact and never changes again. Written by the render thread, read by the UI thread: each size is one
 * atomic long (width and height bits packed together), so a reader never sees a width from one size and a height from another.
 * Android-free so it is unit tested.
 */
class PdfSizeTable(val count: Int, private val estimateWidth: Float, private val estimateHeight: Float) {
    private val sizes = AtomicLongArray(count)
    /** Sizes read from the PDF's own structure before a page has been opened: good enough to lay the document out, replaced by the real size later. */
    private val hints = AtomicLongArray(count)
    private val known = AtomicInteger(0)

    /** How many pages have their real size. */
    val measuredCount: Int get() = known.get()
    val complete: Boolean get() = known.get() >= count

    private fun pack(w: Float, h: Float): Long =
        (java.lang.Float.floatToRawIntBits(w).toLong() shl 32) or (java.lang.Float.floatToRawIntBits(h).toLong() and 0xFFFFFFFFL)

    private fun slot(page: Int) = page.coerceIn(0, count - 1)

    fun isKnown(page: Int): Boolean = sizes.get(slot(page)) != 0L

    /** The best size known for a slot as one packed value: the real size, else the structure's hint, else 0 (use the estimate). */
    private fun best(i: Int): Long {
        val real = sizes.get(i)
        return if (real != 0L) real else hints.get(i)
    }

    fun width(page: Int): Float {
        val v = best(slot(page))
        return if (v == 0L) estimateWidth else java.lang.Float.intBitsToFloat((v ushr 32).toInt())
    }

    fun height(page: Int): Float {
        val v = best(slot(page))
        return if (v == 0L) estimateHeight else java.lang.Float.intBitsToFloat(v.toInt())
    }

    /** Width and height of one page from a single atomic read: always a matching pair, never a width from one moment and a height from another. */
    fun size(page: Int): Pair<Float, Float> {
        val v = best(slot(page))
        return if (v == 0L) estimateWidth to estimateHeight
        else java.lang.Float.intBitsToFloat((v ushr 32).toInt()) to java.lang.Float.intBitsToFloat(v.toInt())
    }

    /** Fills [widths] and [heights] for every page, each page from one atomic read (what a re-layout needs). */
    fun readInto(widths: FloatArray, heights: FloatArray) {
        for (i in 0 until minOf(count, widths.size, heights.size)) {
            val v = best(i)
            if (v == 0L) { widths[i] = estimateWidth; heights[i] = estimateHeight }
            else { widths[i] = java.lang.Float.intBitsToFloat((v ushr 32).toInt()); heights[i] = java.lang.Float.intBitsToFloat(v.toInt()) }
        }
    }

    /**
     * Offers a size read from the file's structure. It only stands in for a page that has not been opened: it never replaces a real
     * size, is ignored when it is not a usable size, and does not count as measured (the page is still opened later for its exact size).
     * True when it changed what the layout would use.
     */
    fun hint(page: Int, width: Float, height: Float): Boolean {
        if (page !in 0 until count) return false
        if (!(width.isFinite() && width > 0f && height.isFinite() && height > 0f)) return false
        if (sizes.get(page) != 0L) return false
        return hints.compareAndSet(page, 0L, pack(width, height))
    }

    /** Records the real size. True only the first time for a page (later calls change nothing: a size, once known, is final). */
    fun record(page: Int, width: Float, height: Float): Boolean {
        if (page !in 0 until count) return false
        val w = if (width.isFinite() && width > 0f) width else estimateWidth
        val h = if (height.isFinite() && height > 0f) height else estimateHeight
        val fresh = sizes.compareAndSet(page, 0L, pack(w, h))
        if (fresh) known.incrementAndGet()
        return fresh
    }

    /** The unknown page nearest to [around] (ties go forward, the direction people read), or -1 when every page is known. */
    fun nearestUnknown(around: Int): Int {
        if (count == 0 || complete) return -1
        val c = around.coerceIn(0, count - 1)
        var d = 0
        while (c + d < count || c - d >= 0) {
            if (c + d < count && sizes.get(c + d) == 0L) return c + d
            if (d > 0 && c - d >= 0 && sizes.get(c - d) == 0L) return c - d
            d++
        }
        return -1
    }
}
