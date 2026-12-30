package com.personalserver.app.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarcodeScanTest {
    private fun pixels(m: BitMatrix, scale: Int = 4, margin: Int = 16, invert: Boolean = false): Triple<IntArray, Int, Int> {
        val w = m.width * scale + margin * 2; val h = m.height * scale + margin * 2
        val bg = if (invert) 0xFF000000.toInt() else 0xFFFFFFFF.toInt(); val fg = if (invert) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val px = IntArray(w * h) { bg }
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) for (dy in 0 until scale) for (dx in 0 until scale) px[(margin + y * scale + dy) * w + margin + x * scale + dx] = fg
        return Triple(px, w, h)
    }

    private fun encode(text: String, format: BarcodeFormat, size: Int = 120): BitMatrix =
        MultiFormatWriter().encode(text, format, size, size, mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.CHARACTER_SET to "UTF-8"))

    private fun scan(m: BitMatrix, invert: Boolean = false): List<ScanHit> { val (p, w, h) = pixels(m, invert = invert); return BarcodeScan.find(p, w, h) }

    @Test fun aQrCodeIsRead() {
        val hits = scan(encode("https://example.org/a?b=1", BarcodeFormat.QR_CODE, 160))
        assertEquals(1, hits.size); assertEquals("https://example.org/a?b=1", hits[0].text); assertEquals("QR code", hits[0].format)
    }

    @Test fun textWithAccentsAndEmojiSurvives() {
        assertEquals("café ✓ 日本", scan(encode("café ✓ 日本", BarcodeFormat.QR_CODE, 160)).single().text)
    }

    @Test fun commonBarcodesAreRead() {
        assertEquals("Code 128 barcode", scan(encode("ABC-12345", BarcodeFormat.CODE_128, 300)).single().format)
        val ean = scan(encode("5901234123457", BarcodeFormat.EAN_13, 300)).single()
        assertEquals("5901234123457", ean.text); assertEquals("EAN-13 barcode", ean.format)
    }

    @Test fun aCodePrintedLightOnDarkIsReadToo() {
        assertEquals("inverted", scan(encode("inverted", BarcodeFormat.QR_CODE, 160), invert = true).single().text)
    }

    @Test fun aBlankOrTinyOrInconsistentPictureGivesNothing() {
        assertTrue(BarcodeScan.find(IntArray(100 * 100) { -1 }, 100, 100).isEmpty())
        assertTrue(BarcodeScan.find(IntArray(0), 0, 0).isEmpty())
        assertTrue(BarcodeScan.find(IntArray(10), 100, 100).isEmpty())
        assertTrue(BarcodeScan.find(IntArray(100), -5, 20).isEmpty())
    }

    @Test fun twoCodesInOnePictureAreBothFound() {
        val a = encode("first", BarcodeFormat.QR_CODE, 100); val b = encode("second", BarcodeFormat.QR_CODE, 100)
        val scale = 4; val margin = 24; val w = (a.width + b.width) * scale + margin * 3; val h = maxOf(a.height, b.height) * scale + margin * 2
        val px = IntArray(w * h) { -1 }
        fun draw(m: BitMatrix, left: Int) { for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) for (dy in 0 until scale) for (dx in 0 until scale) px[(margin + y * scale + dy) * w + left + x * scale + dx] = 0xFF000000.toInt() }
        draw(a, margin); draw(b, margin * 2 + a.width * scale)
        assertEquals(setOf("first", "second"), BarcodeScan.find(px, w, h).map { it.text }.toSet())
    }

    // ---- What a code means -------------------------------------------------------------------------------------------

    @Test fun onlyWebAddressesBecomeLinks() {
        assertTrue(ScanContent.classify("https://a.b/c") is ScanContent.Link); assertTrue(ScanContent.classify("HTTP://A.B") is ScanContent.Link)
        assertTrue("a space means it is not one address", ScanContent.classify("https://a.b c") is ScanContent.Plain)
        for (t in listOf("javascript:alert(1)", "file:///etc/passwd", "intent://x#Intent;end", "content://x", "ftp://a.b", "market://details?id=x", "www.example.org")) assertTrue(t, ScanContent.classify(t) is ScanContent.Plain)
    }

    @Test fun phoneEmailSmsAndPlaceAreRecognised() {
        assertEquals("+911234", (ScanContent.classify("tel:+911234") as ScanContent.Phone).number)
        val mail = ScanContent.classify("mailto:a@b.org?subject=Hi") as ScanContent.Email
        assertEquals("a@b.org", mail.address)
        val sms = ScanContent.classify("SMSTO:123:hello there") as ScanContent.Sms
        assertEquals("123", sms.number); assertEquals("hello there", sms.body)
        assertNull((ScanContent.classify("sms:555") as ScanContent.Sms).body)
        assertTrue(ScanContent.classify("geo:12.5,77.1") is ScanContent.Place)
        assertTrue(ScanContent.classify("BEGIN:VCARD\nFN:A") is ScanContent.Contact); assertTrue(ScanContent.classify("MECARD:N:A;;") is ScanContent.Contact)
    }

    @Test fun wifiCodesAreReadIncludingEscapes() {
        val w = ScanContent.classify("WIFI:T:WPA;S:Home\\;Net;P:pa\\:ss\\\\word;H:true;;") as ScanContent.Wifi
        assertEquals("Home;Net", w.ssid); assertEquals("pa:ss\\word", w.password); assertEquals("WPA", w.security); assertTrue(w.hidden)
        val open = ScanContent.classify("WIFI:S:Cafe;;") as ScanContent.Wifi
        assertEquals("nopass", open.security); assertNull(open.password); assertFalse(open.hidden)
        assertTrue("no network name", ScanContent.classify("WIFI:T:WPA;P:x;;") is ScanContent.Plain)
        assertEquals("a", (ScanContent.classify("WIFI:s:a;;") as ScanContent.Wifi).ssid)
    }

    @Test fun leadingSpacesAreIgnoredAndOddInputNeverCrashes() {
        assertTrue(ScanContent.classify("  https://a.b  ") is ScanContent.Link)
        for (t in listOf("", " ", "tel:", "mailto:", "sms:", "WIFI:", "WIFI:S", "WIFI:S:", "\\", "WIFI:S:a\\")) ScanContent.classify(t)
    }
}
