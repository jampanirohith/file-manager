package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class ShareNamingTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val now = 1_792_000_000_000L // fixed instant

    @Test fun sanitizeRemovesSeparatorsAndControlCharacters() {
        assertEquals("c.txt", ShareNaming.sanitizeFileName("a/b\\c.txt")) // only the last path segment is kept
        assertEquals("evil_name.txt", ShareNaming.sanitizeFileName("evil:name.txt"))
        assertEquals("file", ShareNaming.sanitizeFileName("..."))
        assertEquals("file", ShareNaming.sanitizeFileName("   "))
        assertFalse(ShareNaming.sanitizeFileName("../../etc/passwd").contains('/'))
        assertEquals("a_ b.txt", ShareNaming.sanitizeFileName("a\u0000 b.txt"))
    }

    @Test fun sanitizeKeepsExtensionWhenShortening() {
        val name = ShareNaming.sanitizeFileName("x".repeat(300) + ".pdf", 50)
        assertEquals(50, name.length)
        assertTrue(name.endsWith(".pdf"))
    }

    @Test fun uniqueNameNeverReturnsAnExistingName() {
        val taken = setOf("a.txt", "a (1).txt", "a (2).txt")
        assertEquals("a (3).txt", ShareNaming.uniqueName("a.txt") { it in taken })
        assertEquals("fresh.txt", ShareNaming.uniqueName("fresh.txt") { it in taken })
        assertEquals("noext (1)", ShareNaming.uniqueName("noext") { it == "noext" })
    }

    @Test fun urlExtractionTrimsProse() {
        val text = "See (https://example.com/a_(b)) and https://x.org/path?q=1, or http://y.io/z."
        assertEquals(
            listOf("https://example.com/a_(b)", "https://x.org/path?q=1", "http://y.io/z"),
            ShareNaming.extractUrls(text)
        )
    }

    @Test fun singleUrlDetection() {
        assertTrue(ShareNaming.isSingleUrl("  https://example.com/page  "))
        assertFalse(ShareNaming.isSingleUrl("read https://example.com/page"))
        assertFalse(ShareNaming.isSingleUrl("two https://a.com https://b.com"))
        assertEquals("example.com", ShareNaming.hostOf("https://www.example.com:8080/x?y#z"))
    }

    @Test fun sharedTextNames() {
        assertEquals("Trip notes.txt", ShareNaming.sharedTextFileName("Trip notes", "body", now, utc))
        assertEquals("shared-text-20261010-063600.txt".length, ShareNaming.sharedTextFileName(null, "hello", now, utc).length)
        assertEquals("shared-text-" + ShareNaming.timestamp(now, utc) + ".txt", ShareNaming.sharedTextFileName(null, "hello", now, utc))
        assertTrue(ShareNaming.sharedTextFileName(null, "hello", now, utc).startsWith("shared-text-"))
        val link = ShareNaming.sharedTextFileName(null, "https://www.example.com/a", now, utc)
        assertTrue(link, link.startsWith("shared-link-example.com-") && link.endsWith(".txt"))
        // A subject that is itself a URL is not a good file name.
        assertTrue(ShareNaming.sharedTextFileName("https://x.com/a", "https://x.com/a", now, utc).startsWith("shared-link-"))
        // Hostile subject cannot escape the Downloads folder.
        val hostile = ShareNaming.sharedTextFileName("../../x", "t", now, utc)
        assertFalse(hostile.contains('/') || hostile.contains('\\'))
    }

    @Test fun tempRecordsExpireOnlyWhenListedAndOldEnough() {
        val day = 24L * 60 * 60 * 1000
        val lines = listOf(
            TempShareRecords.encode(TempShareRecords.Record(1_000, "content://old")),
            TempShareRecords.encode(TempShareRecords.Record(1_000 + 6 * day, "content://recent")),
            "garbage line",
            "abc\tcontent://nonnumeric"
        )
        val expired = TempShareRecords.expired(lines, 1_000 + 8 * day)
        assertEquals(listOf("content://old"), expired.map { it.uri })
        assertEquals(emptyList<TempShareRecords.Record>(), TempShareRecords.expired(lines, 1_000 + day))
        // Round trip, including awkward characters.
        val record = TempShareRecords.Record(42, "content://a\tb\nc")
        assertEquals(42L, TempShareRecords.decode(TempShareRecords.encode(record))!!.createdAt)
    }
}
