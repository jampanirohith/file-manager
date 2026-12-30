package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileOpsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var aRoot: File
    private lateinit var bRoot: File
    private lateinit var a: LocalStorageProvider
    private lateinit var b: LocalStorageProvider

    @Before fun setUp() {
        aRoot = tmp.newFolder("a"); bRoot = tmp.newFolder("b")
        a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot)
        b = LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot)
    }

    private fun put(root: File, rel: String, text: String): File { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeText(text); return f }
    private fun item(p: LocalStorageProvider, f: File) = p.getItem(f.canonicalPath)!!

    // ---- uniqueName ----
    @Test fun uniqueNameKeepsFreeNames() = assertEquals("a.txt", FileOps.uniqueName(setOf("b.txt"), "a.txt"))
    @Test fun uniqueNameAddsCounterBeforeExtension() = assertEquals("a (1).txt", FileOps.uniqueName(setOf("a.txt"), "a.txt"))
    @Test fun uniqueNameSkipsTakenCounters() = assertEquals("a (3).txt", FileOps.uniqueName(setOf("a.txt", "a (1).txt", "a (2).txt"), "a.txt"))
    @Test fun uniqueNameIsCaseInsensitive() = assertEquals("A (1).TXT", FileOps.uniqueName(setOf("a.txt"), "A.TXT"))
    @Test fun uniqueNameWorksWithoutExtension() = assertEquals("notes (1)", FileOps.uniqueName(setOf("notes"), "notes"))
    @Test fun uniqueNameTreatsLeadingDotAsNoExtension() = assertEquals(".bashrc (1)", FileOps.uniqueName(setOf(".bashrc"), ".bashrc"))
    @Test fun uniqueNameKeepsOnlyTheLastExtension() = assertEquals("x.tar (1).gz", FileOps.uniqueName(setOf("x.tar.gz"), "x.tar.gz"))

    // ---- copy ----
    @Test fun copiesAFileBetweenProviders() {
        val f = put(aRoot, "a.txt", "hello")
        val r = FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals("hello", File(r.itemId).readText())
        assertTrue(f.exists())
    }

    @Test fun copiesAFolderRecursively() {
        put(aRoot, "d/x.txt", "1"); put(aRoot, "d/e/y.txt", "2"); File(aRoot, "d/empty").mkdirs()
        FileOps.copy(a, item(a, File(aRoot, "d")), b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals("1", File(bRoot, "d/x.txt").readText())
        assertEquals("2", File(bRoot, "d/e/y.txt").readText())
        assertTrue(File(bRoot, "d/empty").isDirectory)
    }

    @Test fun keepBothRenamesTheCopy() {
        val f = put(aRoot, "a.txt", "new"); put(bRoot, "a.txt", "old")
        val r = FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals("a (1).txt", r.name)
        assertEquals("old", File(bRoot, "a.txt").readText())
        assertEquals("new", File(bRoot, "a (1).txt").readText())
    }

    @Test fun replaceOverwrites() {
        val f = put(aRoot, "a.txt", "new"); put(bRoot, "a.txt", "old")
        FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.REPLACE, CancelToken())
        assertEquals("new", File(bRoot, "a.txt").readText())
        assertEquals(1, bRoot.list()!!.size)
    }

    @Test fun skipLeavesBothAlone() {
        val f = put(aRoot, "a.txt", "new"); put(bRoot, "a.txt", "old")
        assertNull(FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.SKIP, CancelToken()))
        assertEquals("old", File(bRoot, "a.txt").readText())
    }

    @Test fun replaceMergesFolders() {
        put(aRoot, "d/x.txt", "new"); put(bRoot, "d/x.txt", "old"); put(bRoot, "d/keep.txt", "keep")
        FileOps.copy(a, item(a, File(aRoot, "d")), b, b.rootId, ConflictPolicy.REPLACE, CancelToken())
        assertEquals("new", File(bRoot, "d/x.txt").readText())
        assertEquals("keep", File(bRoot, "d/keep.txt").readText())
    }

    @Test fun cannotCopyAFolderIntoItself() {
        val d = File(aRoot, "d"); d.mkdirs(); val inner = File(d, "inner"); inner.mkdirs()
        try { FileOps.copy(a, item(a, d), a, inner.canonicalPath, ConflictPolicy.KEEP_BOTH, CancelToken()); fail() }
        catch (e: StorageException) { assertEquals(StorageException.Kind.INVALID, e.kind) }
        assertEquals(0, inner.list()!!.size)
    }

    @Test fun copyingIntoTheSameFolderMakesACopy() {
        val f = put(aRoot, "a.txt", "x")
        val r = FileOps.copy(a, item(a, f), a, a.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals("a (1).txt", r.name)
    }

    @Test fun cancelledCopyLeavesNoPartialFile() {
        val f = put(aRoot, "big.bin", "x".repeat(2_000_000))
        val token = CancelToken()
        try {
            FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.KEEP_BOTH, token) { token.cancel() }
            fail()
        } catch (e: StorageException) { assertEquals(StorageException.Kind.CANCELLED, e.kind) }
        assertEquals(0, bRoot.list()!!.size)
        assertTrue(f.exists())
    }

    @Test fun progressReachesTheTotal() {
        val f = put(aRoot, "a.bin", "x".repeat(700_000))
        var last: OpProgress? = null
        FileOps.copy(a, item(a, f), b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken()) { last = it }
        assertEquals(700_000L, last!!.totalBytes)
        assertEquals(700_000L, last!!.doneBytes)
    }

    // ---- move ----
    @Test fun moveInsideOneProviderIsARename() {
        val f = put(aRoot, "a.txt", "x"); val d = a.createDirectory(a.rootId, "D")
        val r = FileOps.move(a, item(a, f), a, d.itemId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertTrue(File(r.itemId).exists()); assertFalse(f.exists())
    }

    @Test fun moveAcrossProvidersCopiesThenDeletes() {
        val f = put(aRoot, "a.txt", "payload")
        FileOps.move(a, item(a, f), b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertFalse(f.exists())
        assertEquals("payload", File(bRoot, "a.txt").readText())
    }

    @Test fun moveToTheSameFolderChangesNothing() {
        val f = put(aRoot, "a.txt", "x")
        val r = FileOps.move(a, item(a, f), a, a.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals(f.canonicalPath, r.itemId)
    }

    @Test fun moveKeepBothInsideOneProvider() {
        val f = put(aRoot, "a.txt", "new"); val d = a.createDirectory(a.rootId, "D"); put(aRoot, "D/a.txt", "old")
        val r = FileOps.move(a, item(a, f), a, d.itemId, ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals("a (1).txt", r.name)
        assertEquals("old", File(aRoot, "D/a.txt").readText())
        assertEquals("new", File(aRoot, "D/a (1).txt").readText())
    }

    @Test fun moveSkipKeepsSource() {
        val f = put(aRoot, "a.txt", "new"); val d = a.createDirectory(a.rootId, "D"); put(aRoot, "D/a.txt", "old")
        assertNull(FileOps.move(a, item(a, f), a, d.itemId, ConflictPolicy.SKIP, CancelToken()))
        assertTrue(f.exists())
    }

    @Test fun failedMoveKeepsTheOriginal() {
        val f = put(aRoot, "a.txt", "x")
        val ro = LocalStorageProvider("ro", "RO", LocationKind.REMOVABLE, bRoot, readOnly = true)
        try { FileOps.move(a, item(a, f), ro, ro.rootId, ConflictPolicy.KEEP_BOTH, CancelToken()); fail() } catch (e: StorageException) { }
        assertTrue(f.exists())
    }

    @Test fun sizeOfAddsUpAFolder() {
        put(aRoot, "d/a", "12345"); put(aRoot, "d/e/b", "123")
        assertEquals(8L, FileOps.sizeOf(a, item(a, File(aRoot, "d")), CancelToken()))
    }
}
