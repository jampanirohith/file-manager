package com.example.universalviewer.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipSnifferTest {

    private fun zip(vararg entries: Pair<String, ByteArray>, stored: Set<String> = emptySet()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, data) in entries) {
                val e = ZipEntry(name)
                if (name in stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong(); e.compressedSize = data.size.toLong()
                    e.crc = CRC32().also { it.update(data) }.value
                }
                z.putNextEntry(e); z.write(data); z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** A pure pipe: no mark/reset, no available(), reads in small irregular chunks like a cloud provider. */
    private fun pipe(bytes: ByteArray): InputStream = object : InputStream() {
        private var pos = 0
        override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= bytes.size) return -1
            val n = minOf(len, 997, bytes.size - pos)
            System.arraycopy(bytes, pos, b, off, n); pos += n
            return n
        }
    }

    private val xml = "<x/>".toByteArray()

    @Test fun docxIsRecognisedFromAPipe() {
        val file = zip("[Content_Types].xml" to xml, "_rels/.rels" to xml, "word/document.xml" to xml, "word/media/big.png" to ByteArray(1_000_000) { it.toByte() })
        val r = ZipSniffer.sniff(pipe(file))
        assertEquals("docx", r.officeKind)
        // Stopped as soon as the package identified itself: the big media entry after it was never read.
        assertFalse(r.names.contains("word/media/big.png"))
    }

    @Test fun xlsxAndPptxAreRecognised() {
        assertEquals("xlsx", ZipSniffer.sniff(pipe(zip("[Content_Types].xml" to xml, "xl/workbook.xml" to xml))).officeKind)
        assertEquals("pptx", ZipSniffer.sniff(pipe(zip("[Content_Types].xml" to xml, "ppt/presentation.xml" to xml))).officeKind)
    }

    @Test fun odfIsRecognisedByItsMimetypeEntryAlone() {
        val mime = "application/vnd.oasis.opendocument.spreadsheet".toByteArray()
        val file = zip("mimetype" to mime, "content.xml" to ByteArray(500_000), stored = setOf("mimetype"))
        val r = ZipSniffer.sniff(pipe(file))
        assertEquals("application/vnd.oasis.opendocument.spreadsheet", r.odfMime)
        assertEquals("odf", r.officeKind)
        assertTrue(r.effectiveNames().contains("content.xml"))
    }

    @Test fun anOrdinaryZipIsReadToTheEndAndIsNotOffice() {
        val r = ZipSniffer.sniff(pipe(zip("a.txt" to xml, "dir/b.txt" to xml)))
        assertTrue(r.reachedEnd)
        assertEquals(listOf("a.txt", "dir/b.txt"), r.names)
        assertNull(r.officeKind)
    }

    @Test fun aTruncatedStreamStillReturnsTheNamesItHad() {
        val file = zip("[Content_Types].xml" to xml, "docProps/app.xml" to xml, "word/document.xml" to ByteArray(200_000) { (it * 31).toByte() })
        val r = ZipSniffer.sniff(pipe(file.copyOf(file.size / 2)))
        assertTrue(r.names.contains("[Content_Types].xml"))
        assertFalse(r.reachedEnd)
    }

    @Test fun theInflatedByteLimitStopsABomb() {
        val bomb = zip("a.bin" to ByteArray(20_000_000), "word/document.xml" to xml)
        val r = ZipSniffer.sniff(pipe(bomb), ZipSniffer.Limits(maxInflatedBytes = 1_000_000))
        assertFalse(r.reachedEnd)
        assertNull(r.officeKind)
    }

    @Test fun theEntryCountLimitStopsAFloodOfNames() {
        val many = zip(*Array(300) { "f$it.txt" to xml })
        val r = ZipSniffer.sniff(pipe(many), ZipSniffer.Limits(maxEntries = 50))
        assertEquals(50, r.names.size)
        assertFalse(r.reachedEnd)
    }

    @Test fun theStreamByteLimitStopsALongPipe() {
        val noise = ByteArray(3_000_000).also { java.util.Random(7).nextBytes(it) } // incompressible, so the stream really is long
        val file = zip("a.bin" to noise)
        val r = ZipSniffer.sniff(pipe(file), ZipSniffer.Limits(maxStreamBytes = 100_000))
        assertFalse(r.reachedEnd)
    }

    @Test fun cancellationStopsTheScan() {
        var calls = 0
        val r = ZipSniffer.sniff(pipe(zip("a.txt" to xml, "b.txt" to xml, "c.txt" to xml)), cancelled = { ++calls > 1 })
        assertFalse(r.reachedEnd)
    }

    @Test fun garbageIsHarmless() {
        val r = ZipSniffer.sniff(ByteArrayInputStream(ByteArray(5000) { (it * 13).toByte() }))
        assertTrue(r.names.isEmpty())
        assertNull(r.officeKind)
    }

    @Test fun headSignatures() {
        assertTrue(ZipSniffer.looksLikeZip(byteArrayOf(0x50, 0x4B, 3, 4)))
        assertFalse(ZipSniffer.looksLikeZip(byteArrayOf(0x50, 0x4B, 9, 9)))
        val ole = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte())
        assertTrue(ZipSniffer.looksLikeOle2(ole))
        assertFalse(ZipSniffer.looksLikeOle2(byteArrayOf(1, 2, 3)))
        assertNotNull(ole)
    }
}
