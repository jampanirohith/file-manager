package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextDecodingTest {

    @Test fun utf8WithAndWithoutBom() {
        val plain = TextDecoding.decode("caf\u00e9 \u4e2d\u6587".toByteArray(Charsets.UTF_8))
        assertEquals("caf\u00e9 \u4e2d\u6587", plain.text)
        assertFalse(plain.hadBom)
        val withBom = TextDecoding.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "x".toByteArray())
        assertEquals("x", withBom.text)
        assertTrue(withBom.hadBom)
    }

    @Test fun utf16WithBomEitherEndian() {
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Hi \u00e9".toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Hi \u00e9".toByteArray(Charsets.UTF_16BE)
        assertEquals("Hi \u00e9", TextDecoding.decode(le).text)
        assertEquals("Hi \u00e9", TextDecoding.decode(be).text)
        assertEquals("UTF-16LE", TextDecoding.decode(le).charsetName)
    }

    @Test fun utf16WithoutBomIsRecognisedWhenMostlyAscii() {
        val bytes = "hello world, this is text".toByteArray(Charsets.UTF_16LE)
        assertEquals("hello world, this is text", TextDecoding.decode(bytes).text)
        assertTrue(TextDecoding.looksLikeText(bytes))
    }

    @Test fun invalidUtf8FallsBackToWindows1252() {
        val bytes = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0xE9.toByte())
        assertEquals("caf\u00e9", TextDecoding.decode(bytes).text)
    }

    @Test fun truncatedMultibyteTailIsTolerated() {
        val full = "ab\u00e9".toByteArray(Charsets.UTF_8) // 61 62 C3 A9
        val cut = full.copyOf(full.size - 1)
        assertEquals("ab", TextDecoding.decode(cut, truncated = true).text)
        assertEquals("UTF-8", TextDecoding.decode(cut, truncated = true).charsetName)
        // Without the truncation flag a lone lead byte is treated as legacy text, not silently dropped.
        assertEquals("ab\u00c3", TextDecoding.decode(cut).text)
    }

    @Test fun htmlMetaCharsetIsHonouredOnlyWhenNotUtf8() {
        val html = "<html><head><meta charset=\"windows-1251\"></head><body>".toByteArray() +
            byteArrayOf(0xCF.toByte(), 0xF0.toByte(), 0xE8.toByte(), 0xE2.toByte(), 0xE5.toByte(), 0xF2.toByte())
        assertTrue(TextDecoding.decodeHtml(html).text.endsWith("\u041f\u0440\u0438\u0432\u0435\u0442"))
    }

    @Test fun binaryIsNotText() {
        assertFalse(TextDecoding.looksLikeText(ByteArray(200) { (it * 7 % 31).toByte() }))
        assertFalse(TextDecoding.looksLikeText(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, 0, 0, 1, 0, 0)))
        assertTrue(TextDecoding.looksLikeText("plain\nlines\r\nand\ttabs".toByteArray()))
        assertTrue(TextDecoding.looksLikeText(ByteArray(0)))
    }

    @Test fun emptyInput() {
        assertEquals("", TextDecoding.decode(ByteArray(0)).text)
    }
}
