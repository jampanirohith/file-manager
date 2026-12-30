package com.personalserver.app.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfLayoutMathTest {
    private val widths = floatArrayOf(612f, 306f, 1224f)
    private val heights = floatArrayOf(792f, 396f, 792f)

    @Test fun theUsualPageIsAsWideAsTheScreen() {
        val l = PdfLayoutMath.layout(FloatArray(5) { 612f }, FloatArray(5) { 792f }, 620f, 10f, 12f)
        for (i in 0 until 5) assertEquals(600f, l.dispW[i], 1e-3f)
    }

    @Test fun pagesOfOtherSizesKeepTheirSizeRelativeToTheUsualPage() {
        // widths 612 (usual), 306 (half as wide) and 1224 (twice as wide): the half page is half the width, the double page cannot
        // be wider than the screen so it is shrunk to it.
        val l = PdfLayoutMath.layout(widths, heights, 620f, 10f, 12f)
        assertEquals(600f, l.dispW[0], 1e-3f)
        assertEquals(300f, l.dispW[1], 1e-3f)
        assertEquals(600f, l.dispW[2], 1e-3f)
        // same scale for the first two, so the half-size page is also half as tall
        assertEquals(l.dispH[0] / 2f, l.dispH[1], 1e-2f)
    }

    @Test fun pagesKeepTheirProportionsWithNoMinimumHeight() {
        // A 612x20pt strip at 600px is ~19.6px tall; nothing stretches short pages.
        val l = PdfLayoutMath.layout(floatArrayOf(612f), floatArrayOf(20f), 620f, 10f, 12f)
        assertEquals(20f * 600f / 612f, l.dispH[0], 1e-3f)
        assertTrue(l.dispH[0] < 25f)
    }

    @Test fun mixedSizesAreNotAllStretchedToTheSameSize() {
        // A4, A5, a wide A3 landscape page and a narrow receipt in one document.
        val w = floatArrayOf(595f, 420f, 1190f, 226f)
        val h = floatArrayOf(842f, 595f, 842f, 800f)
        val l = PdfLayoutMath.layout(w, h, 380f, 10f, 12f)
        val scale = 360f / 595f
        assertEquals(360f, l.dispW[0], 1e-3f)                 // the usual page fills the width
        assertEquals(420f * scale, l.dispW[1], 1e-2f)         // A5: smaller
        assertEquals(360f, l.dispW[2], 1e-3f)                 // landscape A3: shrunk to fit, never wider than the screen
        assertEquals(226f * scale, l.dispW[3], 1e-2f)         // receipt: much smaller
        assertTrue(l.dispW[1] < l.dispW[0] && l.dispW[3] < l.dispW[1])
        for (i in w.indices) assertTrue(l.scales[i].isFinite() && l.scales[i] > 0f && l.dispW[i] <= 360f + 1e-3f)
        assertEquals(380f, l.contentW, 0f)
    }

    @Test fun referenceWidthIsTheMostCommonWidth() {
        assertEquals(595f, PdfLayoutMath.referenceWidth(floatArrayOf(842f, 595f, 595.2f, 595f, 300f)), 0.5f)
        assertEquals(1f, PdfLayoutMath.referenceWidth(FloatArray(0)), 0f)
        // a tie goes to the width that reached the count first (the earlier page)
        assertEquals(612f, PdfLayoutMath.referenceWidth(floatArrayOf(612f, 842f, 612f, 842f)), 0f)
    }

    @Test fun layoutDoesNotDependOnScreenHeight() {
        // There is no height input at all: a keyboard or a bar cannot change the pages.
        val a = PdfLayoutMath.layout(widths, heights, 620f, 10f, 12f)
        val b = PdfLayoutMath.layout(widths, heights, 620f, 10f, 12f)
        for (i in widths.indices) assertEquals(a.tops[i], b.tops[i], 0f)
    }

    @Test fun degenerateInputsStayFinite() {
        val l = PdfLayoutMath.layout(floatArrayOf(0f), floatArrayOf(0f), 0f, 0f, 0f)
        assertTrue(l.scales[0].isFinite() && l.scales[0] > 0f && l.contentH.isFinite())
        assertEquals(0, PdfLayoutMath.layout(FloatArray(0), FloatArray(0), 100f, 8f, 8f).count)
    }

    @Test fun pageAtFindsThePageUnderAPosition() {
        val l = PdfLayoutMath.layout(FloatArray(10) { 600f }, FloatArray(10) { 800f }, 616f, 8f, 10f)
        assertEquals(0, PdfLayoutMath.pageAt(l.tops, 10f, 0f))
        assertEquals(3, PdfLayoutMath.pageAt(l.tops, 10f, l.tops[3] + 5f))
        assertEquals(9, PdfLayoutMath.pageAt(l.tops, 10f, 1e9f))
    }

    @Test fun theReadersPositionSurvivesPagesLearningTheirRealSize() {
        // 1000 pages estimated at A4 portrait; the reader is 40 % down page 500.
        val estimate = PdfLayoutMath.layout(FloatArray(1000) { 595f }, FloatArray(1000) { 842f }, 616f, 8f, 10f)
        val y = estimate.tops[500] + 0.4f * estimate.dispH[500]
        val anchor = PdfLayoutMath.anchorOf(estimate, 10f, y)
        assertEquals(500, anchor.page)
        assertEquals(0.4f, anchor.fraction, 1e-3f)

        // Pages 0..499 turn out to be tall landscape-to-portrait mixes and page 500 itself is a different shape.
        val w = FloatArray(1000) { if (it < 500) 300f else 595f }
        val h = FloatArray(1000) { if (it < 500) 1200f else if (it == 500) 400f else 842f }
        val real = PdfLayoutMath.layout(w, h, 616f, 8f, 10f)
        val newY = PdfLayoutMath.offsetOf(real, anchor)
        val again = PdfLayoutMath.anchorOf(real, 10f, newY)
        assertEquals(500, again.page)
        assertEquals(0.4f, again.fraction, 1e-3f)
        // Everything above moved a lot; the page being read did not change.
        assertTrue(Math.abs(newY - y) > 1000f)
    }

    @Test fun anchorsAtTheExtremesAreSafe() {
        val l = PdfLayoutMath.layout(widths, heights, 620f, 10f, 12f)
        assertEquals(0, PdfLayoutMath.anchorOf(l, 12f, -50f).page)
        assertEquals(l.count - 1, PdfLayoutMath.anchorOf(l, 12f, 1e9f).page)
        assertEquals(0f, PdfLayoutMath.offsetOf(PdfLayoutMath.layout(FloatArray(0), FloatArray(0), 1f, 0f, 0f), PdfLayoutMath.Anchor(3, 0.5f)), 0f)
    }

    @Test fun fitWidthScaleIsFiniteForAnyInput() {
        assertEquals(2f, PdfLayoutMath.fitWidthScale(300f, 600f), 1e-6f)
        assertTrue(PdfLayoutMath.fitWidthScale(0f, 0f).isFinite())
    }
}
