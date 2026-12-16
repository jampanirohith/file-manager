package com.example.universalviewer.office

import com.example.universalviewer.office.OfficeFailure.Kind
import com.example.universalviewer.xml.XmlParseException
import com.example.universalviewer.zip.ZipEncryptedException
import com.example.universalviewer.zip.ZipFormatException
import com.example.universalviewer.zip.ZipLimitException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeFailureTest {

    private fun kind(t: Throwable) = OfficeFailure.classify(t).kind

    @Test fun packageProblemsAreTold() {
        assertEquals(Kind.NOT_A_PACKAGE, kind(ZipFormatException("Not a ZIP archive (no end-of-central-directory record)")))
        assertEquals(Kind.DAMAGED, kind(ZipFormatException("Truncated ZIP directory")))
        assertEquals(Kind.DAMAGED, kind(XmlParseException("Unexpected end inside <w:p>")))
        assertEquals(Kind.ENCRYPTED, kind(ZipEncryptedException("\"x\" is password-protected")))
    }

    @Test fun limitsAreSeparateFromDefects() {
        assertEquals(Kind.TOO_LARGE, kind(ZipLimitException("too big")))
        assertEquals(Kind.TOO_LARGE, kind(OfficeEngine.TooLarge("many nodes")))
        assertEquals(Kind.TOO_LARGE, kind(OutOfMemoryError()))
        assertEquals(Kind.TOO_LARGE, kind(StackOverflowError()))
        assertEquals(Kind.RENDERER, kind(IllegalStateException("bug")))
        assertEquals(Kind.RENDERER, kind(NullPointerException()))
    }

    @Test fun formatAndContentFailures() {
        assertEquals(Kind.UNSUPPORTED, kind(OfficeEngine.UnsupportedFormat("binary")))
        assertEquals(Kind.EMPTY, kind(OfficeEngine.EmptyDocument("no content")))
    }

    @Test fun accessAndTransientIo() {
        assertEquals(Kind.ACCESS, kind(SecurityException("revoked")))
        assertEquals(Kind.ACCESS, kind(java.io.FileNotFoundException("gone")))
        assertEquals(Kind.IO, kind(java.io.IOException("socket closed")))
    }

    @Test fun onlyTransientKindsOfferRetry() {
        assertTrue(Kind.IO.retryable)
        assertTrue(Kind.WEBVIEW.retryable)
        for (k in listOf(Kind.NOT_A_PACKAGE, Kind.ENCRYPTED, Kind.DAMAGED, Kind.UNSUPPORTED, Kind.EMPTY, Kind.TOO_LARGE, Kind.ACCESS, Kind.RENDERER)) {
            assertFalse("$k must not offer retry", k.retryable)
        }
    }

    @Test fun technicalDetailNeverCarriesAPathOrAStackTrace() {
        val f = OfficeFailure.classify(java.io.IOException("cannot read /storage/emulated/0/Documents/Tax Return 2025.docx"))
        assertFalse(f.technical, f.technical.contains("Tax"))
        assertFalse(f.technical, f.technical.contains("\n\tat "))
        assertTrue(f.technical.startsWith("IOException"))
    }

    @Test fun everyKindHasAPlainSentence() {
        for (k in Kind.values()) {
            val m = OfficeFailure(k, "x").message()
            assertTrue("$k", m.length > 20 && m.endsWith("."))
        }
    }
}
