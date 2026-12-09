package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ArchivePolicyTest {

    @Test fun zipSlipAndAbsolutePathsAreRefused() {
        assertNull(ArchivePolicy.safeRelativePath("../evil.txt"))
        assertNull(ArchivePolicy.safeRelativePath("a/../../evil.txt"))
        assertNull(ArchivePolicy.safeRelativePath("a/b/../../../evil.txt"))
        assertNull(ArchivePolicy.safeRelativePath("..\\evil.txt"))
        assertNull(ArchivePolicy.safeRelativePath("/etc/passwd"))
        assertNull(ArchivePolicy.safeRelativePath("\\windows\\system32"))
        assertNull(ArchivePolicy.safeRelativePath("C:\\temp\\x"))
        assertNull(ArchivePolicy.safeRelativePath("c:/temp/x"))
        assertNull(ArchivePolicy.safeRelativePath("a\u0000b"))
        assertNull(ArchivePolicy.safeRelativePath(""))
        assertNull(ArchivePolicy.safeRelativePath("./"))
    }

    @Test fun ordinaryPathsAreNormalised() {
        assertEquals("a/b.txt", ArchivePolicy.safeRelativePath("a/b.txt"))
        assertEquals("a/b.txt", ArchivePolicy.safeRelativePath("./a//b.txt"))
        assertEquals("a/b.txt", ArchivePolicy.safeRelativePath("a\\b.txt"))
        assertEquals("dir", ArchivePolicy.safeRelativePath("dir/"))
        assertEquals("..hidden/ok", ArchivePolicy.safeRelativePath("..hidden/ok"))
        assertEquals("caf\u00e9/\u4e2d.txt", ArchivePolicy.safeRelativePath("caf\u00e9/\u4e2d.txt"))
    }

    @Test fun entryCountLimit() {
        val guard = ArchivePolicy.Guard(1000, maxEntries = 3)
        repeat(3) { guard.startEntry() }
        try { guard.startEntry(); fail() } catch (e: ArchivePolicy.LimitException) { assertTrue(e.reason.contains("entries")) }
    }

    @Test fun singleFileAndTotalByteLimits() {
        val perFile = ArchivePolicy.Guard(1000, maxTotalBytes = 1_000_000, maxEntryBytes = 100)
        perFile.startEntry()
        perFile.addBytes(100)
        try { perFile.addBytes(1); fail() } catch (_: ArchivePolicy.LimitException) { }
        val total = ArchivePolicy.Guard(1000, maxTotalBytes = 150, maxEntryBytes = 100)
        total.startEntry(); total.addBytes(100)
        total.startEntry()
        try { total.addBytes(60); fail() } catch (_: ArchivePolicy.LimitException) { }
        val remaining = ArchivePolicy.Guard(1000, maxTotalBytes = 150, maxEntryBytes = 100).also { it.startEntry(); it.addBytes(60) }
        assertEquals(40L, remaining.remainingForEntry())
    }

    @Test fun expansionRatioCatchesArchiveBombs() {
        val guard = ArchivePolicy.Guard(1024) // a 1 KB archive
        guard.startEntry()
        guard.addBytes(ArchivePolicy.RATIO_FLOOR_BYTES) // exactly at the floor: still allowed
        try {
            guard.addBytes(1024L * 1024)
            fail("expected a bomb refusal")
        } catch (e: ArchivePolicy.LimitException) {
            assertTrue(e.reason.contains("bomb"))
        }
        // A big archive that is merely well compressed is fine.
        val ok = ArchivePolicy.Guard(100L * 1024 * 1024)
        ok.startEntry()
        ok.addBytes(500L * 1024 * 1024)
    }

    private fun item(name: String, size: Long = 0, dir: Boolean = false) = ArchivePolicy.Item(name, name, dir, size)

    @Test fun sortingKeepsFoldersFirstAndIsPredictable() {
        val items = listOf(item("b.txt", 5), item("a10.png", 50), item("dir2", dir = true), item("a2.png", 70), item("Dir1", dir = true), item("c.md", 1))
        assertEquals(listOf("Dir1", "dir2", "a2.png", "a10.png", "b.txt", "c.md"), ArchivePolicy.sort(items, ArchivePolicy.SortMode.NAME).map { it.displayName })
        assertEquals(listOf("Dir1", "dir2", "a2.png", "a10.png", "b.txt", "c.md"), ArchivePolicy.sort(items, ArchivePolicy.SortMode.NAME).map { it.displayName })
        assertEquals(listOf("Dir1", "dir2", "a2.png", "a10.png", "b.txt", "c.md"), ArchivePolicy.sort(items, ArchivePolicy.SortMode.SIZE).map { it.displayName })
        assertEquals(listOf("Dir1", "dir2", "c.md", "a2.png", "a10.png", "b.txt"), ArchivePolicy.sort(items, ArchivePolicy.SortMode.TYPE).map { it.displayName })
    }
}
