package com.example.universalviewer.text

import com.example.universalviewer.io.BytesRandomAccess
import org.junit.Assert.*
import org.junit.Test

class LineIndexTest {
    private fun idx(s: String, stride: Int = 4, cs: java.nio.charset.Charset = Charsets.UTF_8): LineIndex {
        val li = LineIndex(BytesRandomAccess(s.toByteArray(cs)), cs, 0L, stride)
        li.build()
        return li
    }

    @Test fun lf() { val li = idx("a\nb\nc"); assertEquals(3, li.lineCount); assertEquals(listOf("a", "b", "c"), li.readLines(0, 10)) }
    @Test fun trailingNewline() { val li = idx("a\nb\n"); assertEquals(2, li.lineCount); assertEquals(listOf("a", "b"), li.readLines(0, 10)) }
    @Test fun crlf() { val li = idx("a\r\nb\r\nc\r\n"); assertEquals(3, li.lineCount); assertEquals(listOf("b", "c"), li.readLines(1, 5)) }
    @Test fun loneCr() { val li = idx("a\rb\rc"); assertEquals(3, li.lineCount); assertEquals("b", li.readLines(1, 1)[0]) }
    @Test fun empty() { val li = idx(""); assertEquals(0, li.lineCount); assertTrue(li.readLines(0, 5).isEmpty()) }
    @Test fun blankLines() { val li = idx("\n\n\nx"); assertEquals(4, li.lineCount); assertEquals(listOf("", "", "x"), li.readLines(1, 3)) }

    @Test fun manyLinesRandomAccess() {
        val sb = StringBuilder()
        for (i in 0 until 5000) sb.append("line ").append(i).append(if (i % 3 == 0) "\r\n" else "\n")
        val li = idx(sb.toString(), 16)
        assertEquals(5000, li.lineCount)
        for (n in intArrayOf(0, 15, 16, 17, 999, 4999)) assertEquals("line $n", li.readLines(n.toLong(), 1)[0])
        assertEquals(listOf("line 4998", "line 4999"), li.readLines(4998, 10))
    }

    @Test fun crAcrossChunkBoundary() {
        // Force the CR/LF pair to straddle the internal 64 KiB read boundary.
        val sb = StringBuilder()
        while (sb.length < 65535) sb.append('x')
        sb.append("\r\nnext\r\nlast")
        val li = idx(sb.toString(), 8)
        assertEquals(3, li.lineCount)
        assertEquals(listOf("next", "last"), li.readLines(1, 5))
    }

    @Test fun longLineTruncated() {
        val li = idx("a".repeat(100_000) + "\nshort")
        assertEquals(2, li.lineCount)
        val l = li.readLines(0, 2, 1000)
        assertTrue(l[0].length <= 1100)
        assertEquals("short", l[1])
        assertTrue(li.longestLineBytes >= 100_000)
    }

    @Test fun multibyte() { val li = idx("héllo\nwörld ✓\n"); assertEquals(listOf("héllo", "wörld ✓"), li.readLines(0, 5)) }

    @Test fun findForwardBackward() {
        val li = idx("alpha\nbeta\nGamma\nbeta again\n")
        assertEquals(1L to 0, li.find("beta", 0, 0, true))
        assertEquals(3L to 0, li.find("beta", 1, 1, true))
        assertEquals(2L to 0, li.find("gamma", 3, 0, false))
        assertNull(li.find("zzz", 0, 0, true))
    }

    @Test fun charsetDetect() {
        assertEquals("UTF-8", TextCharset.detect("héllo".toByteArray()).charset.name())
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 'a'.code.toByte())
        assertEquals(3, TextCharset.detect(bom).bomBytes)
        val u16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 'a'.code.toByte(), 0)
        assertTrue(TextCharset.detect(u16).wide)
        val latin = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0xE9.toByte(), ' '.code.toByte(), 'x'.code.toByte())
        assertFalse(TextCharset.detect(latin).charset.name() == "UTF-8")
        // truncated multibyte tail must still count as UTF-8
        val trunc = "abc✓".toByteArray().copyOf("abc✓".toByteArray().size - 1)
        assertTrue(TextCharset.isValidUtf8Prefix(trunc))
        assertFalse(TextCharset.looksLikeText(byteArrayOf(0, 1, 2, 0, 0, 5, 9, 0)))
    }
}
