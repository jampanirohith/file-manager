package com.example.universalviewer.pdf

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
    private val known = AtomicInteger(0)

    /** How many pages have their real size. */
    val measuredCount: Int get() = known.get()
    val complete: Boolean get() = known.get() >= count

    private fun pack(w: Float, h: Float): Long =
        (java.lang.Float.floatToRawIntBits(w).toLong() shl 32) or (java.lang.Float.floatToRawIntBits(h).toLong() and 0xFFFFFFFFL)

    private fun slot(page: Int) = page.coerceIn(0, count - 1)

    fun isKnown(page: Int): Boolean = sizes.get(slot(page)) != 0L

    fun width(page: Int): Float {
        val v = sizes.get(slot(page))
        return if (v == 0L) estimateWidth else java.lang.Float.intBitsToFloat((v ushr 32).toInt())
    }

    fun height(page: Int): Float {
        val v = sizes.get(slot(page))
        return if (v == 0L) estimateHeight else java.lang.Float.intBitsToFloat(v.toInt())
    }

    /** Width and height of one page from a single atomic read: always a matching pair, never a width from one moment and a height from another. */
    fun size(page: Int): Pair<Float, Float> {
        val v = sizes.get(slot(page))
        return if (v == 0L) estimateWidth to estimateHeight
        else java.lang.Float.intBitsToFloat((v ushr 32).toInt()) to java.lang.Float.intBitsToFloat(v.toInt())
    }

    /** Fills [widths] and [heights] for every page, each page from one atomic read (what a re-layout needs). */
    fun readInto(widths: FloatArray, heights: FloatArray) {
        for (i in 0 until minOf(count, widths.size, heights.size)) {
            val v = sizes.get(i)
            if (v == 0L) { widths[i] = estimateWidth; heights[i] = estimateHeight }
            else { widths[i] = java.lang.Float.intBitsToFloat((v ushr 32).toInt()); heights[i] = java.lang.Float.intBitsToFloat(v.toInt()) }
        }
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
