package com.example.universalviewer

import com.example.universalviewer.io.BytesRandomAccess
import com.example.universalviewer.util.HexTools
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HexToolsTest {

    @Test fun rowsAreFormattedAndColumnsLineUp() {
        val data = "Hello, hex world!".toByteArray()
        val digits = 8
        val text = HexTools.formatRows(data, data.size, 0x100, digits)
        val lines = text.trimEnd('\n').split('\n')
        assertEquals(2, lines.size)
        assertEquals("00000100  48 65 6C 6C 6F 2C 20 68 65 78 20 77 6F 72 6C 64  Hello, hex world", lines[0])
        // second row has one byte and is padded so the ASCII column stays put
        assertEquals(HexTools.rowLength(digits, 16) - 1, lines[0].length)
        val col = HexTools.asciiColumn(digits, 0)
        assertEquals('!', lines[1][col])
        assertEquals("21", lines[1].substring(HexTools.hexColumn(digits, 0), HexTools.hexColumn(digits, 0) + 2))
    }

    @Test fun offsetDigitsGrowForHugeFiles() {
        assertEquals(8, HexTools.offsetDigits(100))
        assertEquals(9, HexTools.offsetDigits(0x1_0000_0001L))
    }

    @Test fun parseOffsetAcceptsHexAndDecimalAndRejectsOutOfRange() {
        assertEquals(255L, HexTools.parseOffset("0xFF", 1000))
        assertEquals(255L, HexTools.parseOffset("ffh", 1000))
        assertEquals(255L, HexTools.parseOffset("\$ff", 1000))
        assertEquals(1234L, HexTools.parseOffset("1,234", 5000))
        assertNull(HexTools.parseOffset("5000", 5000))
        assertNull(HexTools.parseOffset("zz", 5000))
        assertNull(HexTools.parseOffset("", 5000))
    }

    @Test fun parseQuery() {
        assertArrayEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()), HexTools.parseQuery("hex: DE ad BE ef"))
        assertNull(HexTools.parseQuery("hex: ABC"))
        assertNull(HexTools.parseQuery("hex: GG"))
        assertNull(HexTools.parseQuery("  "))
        assertArrayEquals("héllo".toByteArray(), HexTools.parseQuery("héllo"))
    }

    private fun source(size: Int, vararg hits: Pair<Int, String>): BytesRandomAccess {
        val data = ByteArray(size) { 'a'.code.toByte() }
        for ((at, text) in hits) text.toByteArray().copyInto(data, at)
        return BytesRandomAccess(data)
    }

    @Test fun findForwardAndBackward() {
        val s = source(5000, 10 to "NEEDLE", 3000 to "NEEDLE")
        val p = "NEEDLE".toByteArray()
        assertEquals(10L, HexTools.find(s, p, 0, true))
        assertEquals(3000L, HexTools.find(s, p, 11, true))
        assertEquals(-1L, HexTools.find(s, p, 3001, true))
        assertEquals(3000L, HexTools.find(s, p, 4999, false))
        assertEquals(10L, HexTools.find(s, p, 2999, false))
        assertEquals(-1L, HexTools.find(s, p, 9, false))
    }

    @Test fun findAcrossBlockBoundaries() {
        val boundary = (1 shl 20)
        val s = source(boundary * 3, (boundary - 3) to "SPLITMATCH", (boundary * 2 + 5) to "SPLITMATCH")
        val p = "SPLITMATCH".toByteArray()
        assertEquals((boundary - 3).toLong(), HexTools.find(s, p, 0, true))
        assertEquals((boundary * 2 + 5).toLong(), HexTools.find(s, p, (boundary - 2).toLong(), true))
        assertEquals((boundary * 2 + 5).toLong(), HexTools.find(s, p, (boundary * 3 - 1).toLong(), false))
        assertEquals((boundary - 3).toLong(), HexTools.find(s, p, (boundary * 2 + 4).toLong(), false))
    }

    @Test fun cancelledSearchReturnsNothing() {
        val s = source(3 shl 20, 100 to "X")
        assertEquals(-1L, HexTools.find(s, "X".toByteArray(), 0, true) { true })
    }
}
