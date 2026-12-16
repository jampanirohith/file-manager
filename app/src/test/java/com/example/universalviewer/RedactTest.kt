package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactTest {

    @Test fun contentUriKeepsOnlyTheProviderAndAFingerprint() {
        val raw = "content://com.android.providers.downloads.documents/document/raw%3A%2Fstorage%2Femulated%2F0%2FDownload%2FJane%20Doe%20Tax%202025.pdf"
        val out = Redact.uriString(raw)
        assertTrue(out, out.startsWith("content://com.android.providers.downloads.documents/…#"))
        assertFalse(out, out.contains("Jane"))
        assertFalse(out, out.contains("Download"))
    }

    @Test fun sameUriAlwaysGetsTheSameTagAndDifferentUrisDiffer() {
        val a = Redact.uriString("content://media/external/file/42")
        assertEquals(a, Redact.uriString("content://media/external/file/42"))
        assertNotEquals(a, Redact.uriString("content://media/external/file/43"))
    }

    @Test fun credentialsAndQueriesNeverSurvive() {
        val out = Redact.uriString("https://user:secret@example.com/private/report.pdf?token=abc#frag")
        assertFalse(out, out.contains("secret"))
        assertFalse(out, out.contains("token"))
        assertFalse(out, out.contains("report"))
        assertTrue(out, out.startsWith("https://example.com/…#"))
    }

    @Test fun fileUriLosesItsPath() {
        val out = Redact.uriString("file:///storage/emulated/0/Documents/Salary.docx")
        assertFalse(out, out.contains("Salary"))
        assertFalse(out, out.contains("storage"))
    }

    @Test fun missingOrBrokenInputIsHandled() {
        assertEquals("<none>", Redact.uriString(null))
        assertEquals("<none>", Redact.uriString(""))
        assertTrue(Redact.uriString("not a uri at all").startsWith("<unparsable>#"))
    }

    @Test fun fileNamesKeepOnlyTheExtension() {
        assertEquals("•••.pdf", Redact.name("Jane Doe Tax 2025.pdf"))
        assertEquals("•••", Redact.name("README"))
        assertEquals("<none>", Redact.name(null))
    }

    @Test fun freeTextIsScrubbedOfUrisAndPaths() {
        val out = Redact.text("open failed: /storage/emulated/0/Download/Jane Doe.pdf (content://media/external/file/42) ENOENT")
        assertFalse(out, out.contains("storage"))
        assertFalse(out, out.contains("/external/file/42"))
        assertTrue(out, out.contains("ENOENT"))
    }

    @Test fun errorShowsTheClassAndAScrubbedMessageOnly() {
        val e = java.io.FileNotFoundException("/storage/emulated/0/Secret/plan.docx: open failed: ENOENT (No such file or directory)")
        val out = Redact.error(e)
        assertTrue(out, out.startsWith("FileNotFoundException:"))
        assertFalse(out, out.contains("Secret"))
        assertEquals("IllegalStateException", Redact.error(IllegalStateException()))
    }
}
