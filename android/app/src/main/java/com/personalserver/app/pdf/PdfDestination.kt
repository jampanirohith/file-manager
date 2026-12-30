package com.personalserver.app.pdf

/**
 * Where a link or a chapter in a PDF points: a page and, when the file says so, how far down it. [left] and [top] are in the
 * page's own coordinates (points from the bottom-left corner of its box); null means the file did not say.
 */
class PdfDestination(val page: Int, val left: Double?, val top: Double?)

/** The geometry of destinations, kept apart from the file reading so it can be tested on its own. */
object PdfDestinationMath {

    /**
     * How far down the displayed page the point ([x], [y]) is, from 0 (top edge) to 1 (bottom edge). [box] is the page box
     * (left, bottom, right, top) and [rotate] the page rotation (0, 90, 180 or 270): a turned page shows its sides differently, so
     * the same point lands at a different height.
     */
    fun downFraction(box: DoubleArray, rotate: Int, x: Double, y: Double): Float {
        val w = box[2] - box[0]
        val h = box[3] - box[1]
        if (w <= 0.0 || h <= 0.0) return 0f
        val ux = (x - box[0]).coerceIn(0.0, w)
        val uy = (box[3] - y).coerceIn(0.0, h)
        val displayY: Double
        val displayHeight: Double
        when (((rotate % 360) + 360) % 360) {
            90 -> { displayY = ux; displayHeight = w }
            180 -> { displayY = h - uy; displayHeight = h }
            270 -> { displayY = w - ux; displayHeight = w }
            else -> { displayY = uy; displayHeight = h }
        }
        return (displayY / displayHeight).toFloat().coerceIn(0f, 1f)
    }

    /** Fraction to scroll to for [destination] on a page with [box] and [rotate]: the top of the page when the file gave no height. */
    fun scrollFraction(destination: PdfDestination, box: DoubleArray, rotate: Int): Float {
        val top = destination.top ?: return 0f
        // A destination a little above the heading it names would scroll past it; a hair of margin keeps the heading in view.
        val f = downFraction(box, rotate, destination.left ?: box[0], top)
        return (f - MARGIN).coerceAtLeast(0f)
    }

    private const val MARGIN = 0.01f
}
