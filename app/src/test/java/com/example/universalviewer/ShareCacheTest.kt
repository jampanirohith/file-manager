package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ShareCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(dir: String, name: String, text: String, modified: Long): File {
        val folder = File(tmp.root, dir).apply { mkdirs() }
        return File(folder, name).apply { writeText(text); setLastModified(modified) }
    }

    private val root get() = File(tmp.root, "cache/shared")

    @Test fun twoDifferentFilesWithTheSameNameAndSizeNeverShareACopy() {
        // The old cache keyed on name + length only, so the second share would have sent the first file's bytes.
        val a = file("a", "report.pdf", "AAAA", 1_000_000)
        val b = file("b", "report.pdf", "BBBB", 1_000_000)
        val copyA = ShareCache.ensureCopy(root, a)
        val copyB = ShareCache.ensureCopy(root, b)
        assertNotEquals(copyA.parentFile, copyB.parentFile)
        assertEquals("AAAA", copyA.readText())
        assertEquals("BBBB", copyB.readText())
    }

    @Test fun editingTheSourceInPlaceProducesAFreshCopy() {
        val src = file("a", "notes.txt", "one1", 1_000_000)
        val first = ShareCache.ensureCopy(root, src)
        src.writeText("two2") // same length
        src.setLastModified(2_000_000)
        val second = ShareCache.ensureCopy(root, src)
        assertEquals("one1", first.readText())
        assertEquals("two2", second.readText())
    }

    @Test fun anUnchangedSourceReusesItsCopy() {
        val src = file("a", "same.txt", "data", 1_000_000)
        val first = ShareCache.ensureCopy(root, src, nowMs = 10)
        first.writeText("DATA") // a reader must not see the source changed, only that the copy is complete
        val second = ShareCache.ensureCopy(root, src, nowMs = 20)
        assertEquals(first, second)
        assertEquals(20L, second.lastModified())
    }

    @Test fun aTruncatedCopyIsReplacedNotReused() {
        val src = file("a", "big.bin", "0123456789", 1_000_000)
        val copy = ShareCache.ensureCopy(root, src)
        copy.writeText("0123") // simulate an interrupted earlier copy that somehow got the final name
        val again = ShareCache.ensureCopy(root, src)
        assertEquals("0123456789", again.readText())
    }

    @Test fun noPartFilesAreLeftBehind() {
        val src = file("a", "x.txt", "hello", 1_000_000)
        val copy = ShareCache.ensureCopy(root, src)
        assertEquals(listOf(copy.name), copy.parentFile.list()!!.toList())
    }

    @Test fun hostileNamesStayInsideTheirFolder() {
        val src = file("a", "..evil name?.txt", "x", 1_000_000)
        val copy = ShareCache.ensureCopy(root, src)
        assertTrue(copy.canonicalPath.startsWith(root.canonicalPath + File.separator))
    }

    @Test fun missingSourceFails() {
        try {
            ShareCache.ensureCopy(root, File(tmp.root, "nope.txt"))
            fail("expected an IOException")
        } catch (_: IOException) { }
    }

    @Test fun cleanupRemovesOnlyFoldersUnusedForADay() {
        val day = ShareCache.MAX_AGE_MS
        val oldSrc = file("a", "old.txt", "old", 1_000_000)
        val newSrc = file("b", "new.txt", "new", 1_000_000)
        val now = 10 * day
        val oldCopy = ShareCache.ensureCopy(root, oldSrc, nowMs = now - 2 * day)
        val newCopy = ShareCache.ensureCopy(root, newSrc, nowMs = now - 1000)
        val legacy = File(root, "legacy.pdf").apply { writeText("x"); setLastModified(now - 3 * day) }

        val removed = ShareCache.cleanup(root, nowMs = now)

        assertEquals(2, removed)
        assertFalse(oldCopy.exists())
        assertFalse(oldCopy.parentFile.exists())
        assertFalse(legacy.exists())
        assertTrue(newCopy.exists())
    }

    @Test fun cleanupOfAMissingFolderIsANoOp() {
        assertEquals(0, ShareCache.cleanup(File(tmp.root, "does-not-exist")))
    }
}
