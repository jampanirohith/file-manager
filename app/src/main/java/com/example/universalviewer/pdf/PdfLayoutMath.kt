package com.example.universalviewer.pdf

import kotlin.math.max
import kotlin.math.min

/** Page scale rules, kept free of Android types so they can be unit tested. Scales are pixels per point. */
object PdfLayoutMath {
    const val RELATIVE = 0
    const val WIDTH = 1
    const val PAGE = 2

    /**
     * RELATIVE: one common scale, so a small page really is drawn smaller than a large one (the widest page fills the width).
     * WIDTH: every page is scaled to the available width.
     * PAGE: every page is scaled to fit entirely inside the available box.
     * Page height is never raised to a minimum: a page keeps its true proportions in every mode.
     */
    fun scales(sizes: List<Pair<Float, Float>>, availW: Float, availH: Float, mode: Int): FloatArray {
        val maxW = max(1f, sizes.maxOfOrNull { it.first } ?: 1f)
        val w = max(1f, availW)
        val h = max(1f, availH)
        return FloatArray(sizes.size) { i ->
            val pw = max(1f, sizes[i].first)
            val ph = max(1f, sizes[i].second)
            when (mode) {
                WIDTH -> w / pw
                PAGE -> min(w / pw, h / ph)
                else -> w / maxW
            }
        }
    }
}
