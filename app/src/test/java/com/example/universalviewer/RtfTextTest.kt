package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtfTextTest {

    @Test fun plainParagraphs() {
        val rtf = "{\\rtf1\\ansi\\deff0{\\fonttbl{\\f0 Arial;}}\\pard Hello world\\par Second line\\par}"
        assertEquals("Hello world\nSecond line", RtfText.extract(rtf))
    }

    @Test fun destinationsAreSkipped() {
        val rtf = "{\\rtf1{\\fonttbl{\\f0 Times;}}{\\colortbl;\\red0\\green0\\blue0;}{\\info{\\author Someone}}Body\\par}"
        assertEquals("Body", RtfText.extract(rtf))
    }

    @Test fun escapesAndHexAndUnicode() {
        // \'e9 = é in windows-1252; 荤? = euro sign with a one-character fallback to skip
        val rtf = "{\\rtf1 caf\\'e9 \\u8364? 5 \\{braces\\} back\\\\slash}"
        assertEquals("café € 5 {braces} back\\slash", RtfText.extract(rtf))
    }

    @Test fun tabsQuotesAndDashes() {
        val rtf = "{\\rtf1 a\\tab b \\lquote q\\rquote  \\emdash x}"
        assertEquals("a\tb \u2018q\u2019 \u2014x", RtfText.extract(rtf))
    }

    @Test fun optionalDestinationIsIgnored() {
        val rtf = "{\\rtf1 Keep{\\*\\generator Msftedit 5.41;} this}"
        assertEquals("Keep this", RtfText.extract(rtf))
    }

    @Test fun detectsRtfSignature() {
        assertTrue(RtfText.looksLikeRtf("{\\rtf1\\ansi".toByteArray()))
        assertFalse(RtfText.looksLikeRtf("hello".toByteArray()))
    }

    @Test fun malformedInputDoesNotThrow() {
        RtfText.extract("{\\rtf1 \\u")
        RtfText.extract("{\\rtf1 \\'")
        RtfText.extract("}}}{{{")
        RtfText.extract("")
    }
}
