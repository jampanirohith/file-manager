package com.personalserver.app.analyzer

/**
 * The squarified treemap (Bruls, Huizing and van Wijk): values become rectangles whose areas are in proportion, laid out so that they are as
 * close to squares as possible, which keeps every tile easy to see and to tap. Pure; unit tested.
 */
object Treemap {

    class Rect(val x: Float, val y: Float, val w: Float, val h: Float) {
        val area: Float get() = w * h
        fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h
    }

    /**
     * One rectangle per value, in the same order as [values], filling the box [x], [y], [w], [h] exactly. A value of zero (or less) gets a
     * rectangle of no size. An empty list, or a box with no area, gives rectangles of no size.
     */
    fun layout(values: List<Long>, x: Float, y: Float, w: Float, h: Float): List<Rect> {
        val empty = Rect(x, y, 0f, 0f)
        val out = ArrayList<Rect>(values.size).also { list -> repeat(values.size) { list += empty } }
        val total = values.sumOf { if (it > 0) it else 0L }.toDouble()
        if (total <= 0.0 || w <= 0f || h <= 0f) return out

        val order = values.indices.filter { values[it] > 0 }.sortedByDescending { values[it] }
        val scale = (w.toDouble() * h.toDouble()) / total
        val areas = DoubleArray(order.size) { values[order[it]] * scale }

        var rx = x.toDouble(); var ry = y.toDouble(); var rw = w.toDouble(); var rh = h.toDouble()
        var i = 0
        while (i < order.size) {
            val side = minOf(rw, rh)
            // Add items to the row while that makes the worst tile in it no worse.
            var j = i; var sum = 0.0; var best = Double.MAX_VALUE
            while (j < order.size) {
                val newSum = sum + areas[j]
                val worst = worstRatio(areas, i, j, newSum, side)
                if (j > i && worst > best) break
                best = worst; sum = newSum; j++
            }
            if (j == i) j = i + 1 // cannot happen, but never loop forever
            if (rw >= rh) {
                // The row is a strip down the left side.
                val stripW = if (rh > 0) sum / rh else 0.0
                var cy = ry
                for (k in i until j) {
                    val th = if (stripW > 0) areas[k] / stripW else 0.0
                    out[order[k]] = Rect(rx.toFloat(), cy.toFloat(), stripW.toFloat(), th.toFloat())
                    cy += th
                }
                rx += stripW; rw -= stripW
            } else {
                // The row is a strip along the top.
                val stripH = if (rw > 0) sum / rw else 0.0
                var cx = rx
                for (k in i until j) {
                    val tw = if (stripH > 0) areas[k] / stripH else 0.0
                    out[order[k]] = Rect(cx.toFloat(), ry.toFloat(), tw.toFloat(), stripH.toFloat())
                    cx += tw
                }
                ry += stripH; rh -= stripH
            }
            i = j
        }
        return out
    }

    /** The worst (largest) aspect ratio among [from] until [to] if they form one row of total area [sum] along a side of length [side]. */
    private fun worstRatio(areas: DoubleArray, from: Int, to: Int, sum: Double, side: Double): Double {
        if (sum <= 0.0 || side <= 0.0) return Double.MAX_VALUE
        var max = 0.0; var min = Double.MAX_VALUE
        for (k in from..to) { max = maxOf(max, areas[k]); min = minOf(min, areas[k]) }
        if (min <= 0.0) return Double.MAX_VALUE
        val s2 = side * side; val sum2 = sum * sum
        return maxOf(s2 * max / sum2, sum2 / (s2 * min))
    }
}
