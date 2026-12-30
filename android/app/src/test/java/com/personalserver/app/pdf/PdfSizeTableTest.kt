package com.personalserver.app.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class PdfSizeTableTest {
    private fun table(n: Int = 10) = PdfSizeTable(n, 595f, 842f)

    @Test fun unknownPagesReportTheEstimateAndKnownPagesTheirRealSize() {
        val t = table()
        assertEquals(595f, t.width(7), 0f); assertEquals(842f, t.height(7), 0f)
        assertFalse(t.isKnown(7))
        assertTrue(t.record(7, 842f, 595f))
        assertTrue(t.isKnown(7))
        assertEquals(842f, t.width(7), 0f); assertEquals(595f, t.height(7), 0f)
        assertEquals(1, t.measuredCount)
    }

    @Test fun aSizeOnceKnownNeverChanges() {
        val t = table()
        assertTrue(t.record(3, 300f, 400f))
        assertFalse(t.record(3, 999f, 999f))
        assertEquals(300f, t.width(3), 0f)
        assertEquals(1, t.measuredCount)
    }

    @Test fun nonsenseSizesFallBackToTheEstimateInsteadOfBreakingTheLayout() {
        val t = table()
        t.record(2, 0f, -5f)
        t.record(4, Float.NaN, Float.POSITIVE_INFINITY)
        for (p in listOf(2, 4)) { assertEquals(595f, t.width(p), 0f); assertEquals(842f, t.height(p), 0f) }
    }

    @Test fun outOfRangePagesAreHarmless() {
        val t = table(3)
        assertFalse(t.record(-1, 1f, 1f)); assertFalse(t.record(3, 1f, 1f))
        assertEquals(595f, t.width(99), 0f)
        assertEquals(595f, t.width(-4), 0f)
    }

    @Test fun nearestUnknownRadiatesFromTheReaderPreferringForward() {
        val t = table(10)
        for (p in listOf(4, 5, 6)) t.record(p, 1f, 1f)
        assertEquals(7, t.nearestUnknown(5))     // tie between 3 and 7: forward wins
        t.record(7, 1f, 1f)
        assertEquals(3, t.nearestUnknown(5))
        assertEquals(0, t.nearestUnknown(0))
        assertEquals(9, t.nearestUnknown(9))     // page 9 itself is unknown: it is its own nearest
    }

    @Test fun nearestUnknownIsMinusOneOnceEverythingIsKnown() {
        val t = table(4)
        assertEquals(-1, PdfSizeTable(0, 1f, 1f).nearestUnknown(0))
        for (p in 0 until 4) t.record(p, 1f, 1f)
        assertTrue(t.complete)
        assertEquals(-1, t.nearestUnknown(2))
    }

    @Test fun aThousandPagesAreCoveredNearestFirstWithoutRevisiting() {
        val t = PdfSizeTable(1000, 595f, 842f)
        t.record(0, 595f, 842f)
        var around = 400
        val seen = HashSet<Int>()
        while (true) {
            val p = t.nearestUnknown(around)
            if (p < 0) break
            assertTrue("page $p visited twice", seen.add(p))
            t.record(p, 600f, 800f)
            around = p
        }
        assertEquals(999, seen.size)
        assertTrue(t.complete)
    }

    @Test fun readIntoGivesMatchingPairsForEveryPage() {
        val t = PdfSizeTable(5, 10f, 20f)
        t.record(2, 30f, 40f)
        val w = FloatArray(5); val h = FloatArray(5)
        t.readInto(w, h)
        assertEquals(listOf(10f, 10f, 30f, 10f, 10f), w.toList())
        assertEquals(listOf(20f, 20f, 40f, 20f, 20f), h.toList())
    }

    @Test fun aReaderNeverSeesAHalfWrittenSizeEvenWhenAnotherThreadWritesConstantly() {
        val t = PdfSizeTable(2000, 1f, 1f)
        val start = CountDownLatch(1)
        var bad = 0
        val reader = thread {
            start.await()
            repeat(200_000) { i ->
                val p = i % 2000
                val (w, h) = t.size(p)
                // Every recorded page has height = 2 * width; the estimate is 1 x 1. Anything else is a torn read.
                if (!((w == 1f && h == 1f) || h == 2 * w)) bad++
            }
        }
        val writer = thread { start.await(); for (p in 0 until 2000) t.record(p, p + 10f, (p + 10f) * 2) }
        start.countDown()
        writer.join(); reader.join()
        assertEquals(0, bad)
    }

    @Test fun aHintStandsInUntilThePageIsMeasured() {
        val t = table()
        assertTrue(t.hint(4, 300f, 400f))
        assertFalse("a hint is not a measurement", t.isKnown(4))
        assertEquals(300f, t.width(4), 0f); assertEquals(400f, t.height(4), 0f)
        val w = FloatArray(10); val h = FloatArray(10); t.readInto(w, h)
        assertEquals(300f, w[4], 0f); assertEquals(595f, w[5], 0f)
        assertTrue(t.record(4, 310f, 410f))
        assertEquals("the real size replaces the hint", 310f, t.width(4), 0f)
        assertEquals(1, t.measuredCount)
    }

    @Test fun aHintNeverReplacesARealSizeAndBadHintsAreIgnored() {
        val t = table()
        t.record(2, 200f, 300f)
        assertFalse(t.hint(2, 999f, 999f))
        assertEquals(200f, t.width(2), 0f)
        assertFalse(t.hint(3, 0f, 10f)); assertFalse(t.hint(3, Float.NaN, 10f)); assertFalse(t.hint(-1, 5f, 5f)); assertFalse(t.hint(10, 5f, 5f))
        assertEquals(595f, t.width(3), 0f)
        assertTrue(t.hint(3, 100f, 100f)); assertFalse("only the first hint counts", t.hint(3, 120f, 120f))
    }
}
