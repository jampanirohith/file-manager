package com.personalserver.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfOutlineTest {

    private fun open(name: String): PdfByteSource {
        val bytes = javaClass.getResourceAsStream("/pdf/$name")!!.use { it.readBytes() }
        return ByteArrayPdfSource(bytes)
    }

    private fun ready(name: String): PdfOutlineResult.Ready {
        val result = PdfOutlineReader.read(open(name))
        assertTrue("$name -> $result", result is PdfOutlineResult.Ready)
        return result as PdfOutlineResult.Ready
    }

    private val expectedMixed = listOf(
        PdfOutlineEntry("Chapter 1: Beginnings", 0, 0),
        PdfOutlineEntry("Section 1.1 Landscape page", 1, 1),
        PdfOutlineEntry("Section 1.2 Letter page", 2, 1),
        PdfOutlineEntry("Chapter 2: Square \u2014 caf\u00e9 \u00dcnicode", 3, 0),
        PdfOutlineEntry("Section 2.1", 4, 1),
        PdfOutlineEntry("Appendix strip", 5, 0)
    )

    @Test fun classicXrefOutlineWithNestingAndMixedPageSizes() {
        val r = ready("mixed-outline.pdf")
        assertEquals(expectedMixed, r.entries)
        assertEquals(6, r.info.pageCount)
        assertEquals("Mixed Pages Fixture", r.info.title)
        assertEquals("Universal Viewer tests", r.info.author)
    }

    @Test fun xrefStreamAndObjectStreams() {
        val r = ready("compressed-outline.pdf")
        assertEquals(expectedMixed, r.entries)
        assertEquals(6, r.info.pageCount)
    }

    @Test fun linearizedFileWithPrevChain() {
        assertEquals(expectedMixed, ready("linearized-outline.pdf").entries)
    }

    @Test fun latexHyperrefNamedDestinations() {
        val r = ready("latex-hyperref.pdf")
        val shape = r.entries.map { Triple(it.title, it.pageIndex, it.depth) }
        assertEquals(
            listOf(
                Triple("1 Introduction", 1, 0),
                Triple("1.1 Background", 1, 1),
                Triple("2 Methods", 2, 0),
                Triple("2.1 Data", 2, 1),
                Triple("2.1.1 Collection", 2, 2),
                Triple("3 Results", 3, 0)
            ),
            shape
        )
        assertEquals(4, r.info.pageCount)
    }

    @Test fun documentWithoutOutlineIsReadyAndEmpty() {
        val r = ready("no-outline.pdf")
        assertTrue(r.entries.isEmpty())
        assertEquals(2, r.info.pageCount)
    }

    @Test fun aFileLockedOnlyAgainstCopyingIsReadLikeAnyOther() {
        // encrypted.pdf has an owner password but no user password, so it opens without asking (its pages are the point here)
        val r = PdfOutlineReader.read(open("encrypted.pdf"))
        assertTrue(r.toString(), r is PdfOutlineResult.Ready)
        assertEquals(6, (r as PdfOutlineResult.Ready).info.pageCount)
    }

    @Test fun garbageDoesNotThrow() {
        val r = PdfOutlineReader.read(ByteArrayPdfSource("not a pdf at all".toByteArray()))
        assertTrue(r is PdfOutlineResult.Unavailable)
        val truncated = open("mixed-outline.pdf").read(0, 900)
        assertTrue(PdfOutlineReader.read(ByteArrayPdfSource(truncated)) is PdfOutlineResult.Unavailable)
    }

    @Test fun channelSourceMatchesByteArraySource() {
        val file = java.io.File.createTempFile("uvtest", ".pdf")
        try {
            file.writeBytes(open("latex-hyperref.pdf").read(0, 1_000_000))
            java.io.RandomAccessFile(file, "r").use { raf ->
                val viaChannel = PdfOutlineReader.read(ChannelPdfSource(raf.channel))
                val viaMemory = PdfOutlineReader.read(open("latex-hyperref.pdf"))
                assertEquals(viaMemory, viaChannel)
            }
        } finally {
            file.delete()
        }
    }
}
