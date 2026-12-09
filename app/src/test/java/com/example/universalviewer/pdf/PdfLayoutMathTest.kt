package com.example.universalviewer.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfLayoutMathTest {
    private val sizes = listOf(612f to 792f, 306f to 396f, 1224f to 792f)

    @Test fun relativeUsesOneCommonScaleSoSmallPagesStaySmall() {
        val s = PdfLayoutMath.scales(sizes, 600f, 900f, PdfLayoutMath.RELATIVE)
        assertEquals(s[0], s[1], 0f); assertEquals(s[0], s[2], 0f)
        assertEquals(600f / 1224f, s[0], 1e-6f)
        // the widest page fills the width, the half-size page is exactly half as wide as the first
        assertEquals(612f * s[0] * 0.5f, 306f * s[1], 1e-3f)
    }

    @Test fun widthScalesEveryPageToTheWidth() {
        val s = PdfLayoutMath.scales(sizes, 600f, 900f, PdfLayoutMath.WIDTH)
        for (i in sizes.indices) assertEquals(600f, sizes[i].first * s[i], 1e-3f)
    }

    @Test fun fitPageNeverOverflowsEitherDimension() {
        val s = PdfLayoutMath.scales(sizes, 600f, 900f, PdfLayoutMath.PAGE)
        for (i in sizes.indices) {
            assertTrue(sizes[i].first * s[i] <= 600.01f)
            assertTrue(sizes[i].second * s[i] <= 900.01f)
        }
        // a landscape page is limited by width, a tall one by whichever is tighter
        assertEquals(600f / 1224f, s[2], 1e-6f)
    }

    @Test fun noMinimumHeightIsForcedOnShortPages() {
        // A 612x20pt strip at 600px width is ~19.6px tall; the old viewer stretched anything under 100dp.
        val s = PdfLayoutMath.scales(listOf(612f to 20f), 600f, 900f, PdfLayoutMath.WIDTH)
        assertEquals(20f * 600f / 612f, 20f * s[0], 1e-3f)
        assertTrue(20f * s[0] < 25f)
    }

    @Test fun degenerateInputsStayFinite() {
        val s = PdfLayoutMath.scales(listOf(0f to 0f), 0f, 0f, PdfLayoutMath.PAGE)
        assertTrue(s[0].isFinite() && s[0] > 0f)
        assertEquals(0, PdfLayoutMath.scales(emptyList(), 100f, 100f, PdfLayoutMath.RELATIVE).size)
    }
}
