package com.personalserver.app.pdf

import org.junit.Assert.*
import org.junit.Test

class PdfContentTest {
    private fun open(name: String): PdfContent =
        PdfContent.open(javaClass.getResourceAsStream("/pdf/$name")!!.use { it.readBytes() })!!

    private fun norm(s: String) = s.replace(Regex("\\s+"), " ").trim()

    @Test fun extractsTextFromStandardFonts() {
        val c = open("text-basic.pdf")
        assertEquals(3, c.pageCount)
        val t = c.pageText(0).text
        assertTrue(t, norm(t).contains("Hello World from Helvetica"))
        assertTrue(norm(t).contains("Second line in Times Roman"))
        assertTrue(norm(t).contains("monospace line 123"))
        assertTrue("lines are separated", t.contains("\n"))
    }

    @Test fun objectStreamVariantGivesSameText() {
        val a = open("text-basic.pdf").pageText(0).text
        val b = open("text-basic-objstm.pdf").pageText(0).text
        assertEquals(norm(a), norm(b))
    }

    @Test fun pageGeometryIncludesLandscape() {
        val c = open("text-basic.pdf")
        val (w0, h0) = c.pageSize(0)!!
        val (w2, h2) = c.pageSize(2)!!
        assertEquals(595f, w0, 1f); assertEquals(842f, h0, 1f)
        assertTrue(w2 > h2)
    }

    @Test fun charBoxesAreOrderedAndInsidePage() {
        val c = open("text-basic.pdf")
        val p = c.pageText(0)
        val (w, h) = c.pageSize(0)!!
        val hello = p.text.indexOf("Hello")
        val world = p.text.indexOf("World")
        val hb = p.boxes[hello]!!; val wb = p.boxes[world]!!
        assertTrue(wb.left > hb.right - 1)
        assertEquals(hb.top, wb.top, 3f)
        for (b in p.boxes) if (b != null) { assertTrue(b.left >= -1 && b.right <= w + 1 && b.top >= -1 && b.bottom <= h + 1) }
        // first line is above the second line (top-origin coordinates)
        val second = p.text.indexOf("Second")
        assertTrue(p.boxes[second]!!.top > hb.top)
    }

    @Test fun searchFindsAllMatchesWithRects() {
        val p = open("text-basic.pdf").pageText(0)
        val hits = p.find("needle")
        assertEquals(2, hits.size)
        val rects = p.rectsFor(hits[0][0], hits[0][1])
        assertEquals(1, rects.size)
        assertTrue(rects[0].width > 10 && rects[0].height > 5)
    }

    @Test fun nearestCharAndWordSelection() {
        val p = open("text-basic.pdf").pageText(0)
        val idx = p.text.indexOf("World")
        val b = p.boxes[idx]!!
        val hit = p.nearestChar((b.left + b.right) / 2, (b.top + b.bottom) / 2)
        assertEquals(idx, hit)
        assertEquals(-1, p.nearestChar(0f, 0f, 1f))
        val word = p.wordAt(hit)!!
        assertEquals("World", p.text.substring(word.first, word.last + 1))
    }

    @Test fun linksInternalAndUri() {
        val c = open("text-basic.pdf")
        val links = c.pageLinks(1)
        assertEquals(2, links.size)
        val internal = links.first { it.pageIndex >= 0 }
        assertEquals(2, internal.pageIndex)
        val uri = links.first { it.uri != null }
        assertEquals("https://example.org/x", uri.uri)
        val (w, h) = c.pageSize(1)!!
        for (l in links) assertTrue(l.rect.left >= 0 && l.rect.right <= w && l.rect.top >= 0 && l.rect.bottom <= h)
        // link rect top-origin: y=630..655 in PDF space => near 842-655=187
        assertEquals(842f - 655f, internal.rect.top, 2f)
    }

    @Test fun unicodeTrueTypeUsesToUnicode() {
        val c = open("text-unicode-rotated.pdf")
        val t = norm(c.pageText(0).text)
        assertTrue(t, t.contains("Café naïve résumé Ångström straße"))
        assertTrue(t, t.contains("café in WinAnsi — dash “quotes”"))
    }

    @Test fun rotatedPageUsesDisplaySpace() {
        val c = open("text-unicode-rotated.pdf")
        val (w, h) = c.pageSize(1)!!
        assertTrue("rotated 90: width/height swapped", w > h && abs(w - 792f) < 1f)
        val p = c.pageText(1)
        assertTrue(p.text.contains("Rotated page text"))
        val r = p.text.indexOf("R"); val t2 = p.text.indexOf("text")
        // after a 90° clockwise rotation text reads top-to-bottom
        assertTrue(p.boxes[t2]!!.top > p.boxes[r]!!.top)
        for (b in p.boxes) if (b != null) assertTrue(b.left >= -1 && b.right <= w + 1 && b.top >= -1 && b.bottom <= h + 1)
    }

    @Test fun realLatexDocumentYieldsReadableText() {
        val c = open("latex-hyperref.pdf")
        assertTrue(c.pageCount > 1)
        var total = 0
        for (i in 0 until minOf(3, c.pageCount)) total += c.pageText(i).text.length
        assertTrue("extracted $total chars", total > 200)
        val sample = c.pageText(0).text
        // mostly letters/spaces, not replacement garbage
        val bad = sample.count { it == '�' || it.code < 9 }
        assertTrue(bad < sample.length / 20)
    }

    @Test fun aFileLockedOnlyAgainstCopyingOpens() {
        // encrypted.pdf has no user password, so it opens without asking; files that do need one are covered by PdfDecryptTest
        val c = PdfContent.open(javaClass.getResourceAsStream("/pdf/encrypted.pdf")!!.use { it.readBytes() })
        assertNotNull(c)
        assertEquals(6, c!!.pageCount)
    }

    @Test fun somethingThatIsNotAPdfIsRefused() {
        assertNull(PdfContent.open(ByteArray(100)))
    }

    private fun abs(f: Float) = Math.abs(f)
}
