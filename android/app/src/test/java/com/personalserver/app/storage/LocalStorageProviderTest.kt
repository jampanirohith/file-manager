package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LocalStorageProviderTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var p: LocalStorageProvider

    @Before fun setUp() {
        root = tmp.newFolder("phone")
        p = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root, mimeOf = { "application/octet-stream" })
    }

    private fun write(rel: String, text: String): File {
        val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeText(text); return f
    }

    private fun expectKind(kind: StorageException.Kind, block: () -> Unit) {
        try { block(); fail("expected $kind") } catch (e: StorageException) { assertEquals(kind, e.kind) }
    }

    @Test fun listsFilesAndFolders() {
        write("a.txt", "hi"); write("sub/b.txt", "yo")
        val names = p.listChildren(p.rootId).map { it.name }.sorted()
        assertEquals(listOf("a.txt", "sub"), names)
        assertTrue(p.listChildren(p.rootId).first { it.name == "sub" }.isDirectory)
    }

    @Test fun rootItemUsesTheLocationLabel() {
        assertEquals("This phone", p.getItem(p.rootId)!!.name)
        assertNull(p.getItem(p.rootId)!!.parentId)
    }

    @Test fun hiddenFilesAreFlaggedNotRemoved() {
        write(".secret", "x")
        val it = p.listChildren(p.rootId).single()
        assertTrue(it.isHidden)
    }

    @Test fun idsOutsideTheRootAreRefused() {
        val outside = tmp.newFile("outside.txt")
        assertNull(p.getItem(outside.path))
        expectKind(StorageException.Kind.DENIED) { p.listChildren(root.parentFile!!.path) }
        expectKind(StorageException.Kind.DENIED) { p.openRead(outside.path).close() }
        expectKind(StorageException.Kind.DENIED) { p.delete(outside.path) }
    }

    @Test fun dotDotCannotEscape() {
        val outside = tmp.newFile("victim.txt")
        val sneaky = File(root, "../victim.txt").path
        expectKind(StorageException.Kind.DENIED) { p.delete(sneaky) }
        assertTrue(outside.exists())
    }

    @Test fun symlinkToOutsideIsRefused() {
        val outsideDir = tmp.newFolder("elsewhere"); File(outsideDir, "x.txt").writeText("secret")
        val link = File(root, "link")
        try { Files.createSymbolicLink(link.toPath(), outsideDir.toPath()) } catch (e: Exception) { return } // filesystem without links
        expectKind(StorageException.Kind.DENIED) { p.listChildren(link.path) }
    }

    @Test fun deletingASymlinkDoesNotTouchItsTarget() {
        val outsideDir = tmp.newFolder("target"); val keep = File(outsideDir, "keep.txt"); keep.writeText("keep")
        val link = File(root, "link")
        try { Files.createSymbolicLink(link.toPath(), outsideDir.toPath()) } catch (e: Exception) { return }
        // The id of a link resolves to its target, which is outside the root: refused, and nothing is deleted.
        expectKind(StorageException.Kind.DENIED) { p.delete(link.path) }
        assertTrue(keep.exists())
    }

    @Test fun writeIsInvisibleUntilCommit() {
        val s = p.openWrite(p.rootId, "new.txt")
        s.stream.write("hello".toByteArray())
        assertEquals(emptyList<String>(), p.listChildren(p.rootId).map { it.name })
        val item = s.commit()
        assertEquals("new.txt", item.name)
        assertEquals("hello", File(root, "new.txt").readText())
        assertEquals(listOf("new.txt"), root.list()!!.toList())
    }

    @Test fun abortLeavesNothingBehind() {
        val s = p.openWrite(p.rootId, "gone.txt")
        s.stream.write("x".toByteArray())
        s.abort()
        assertEquals(0, root.list()!!.size)
    }

    @Test fun commitRefusesToOverwrite() {
        write("a.txt", "old")
        val s = p.openWrite(p.rootId, "a.txt")
        s.stream.write("new".toByteArray())
        expectKind(StorageException.Kind.EXISTS) { s.commit() }
        assertEquals("old", File(root, "a.txt").readText())
        assertEquals(listOf("a.txt"), root.list()!!.toList())
    }

    @Test fun commitKeepsTheModifiedTime() {
        val s = p.openWrite(p.rootId, "t.txt", null, 1_600_000_000_000L)
        s.stream.write(1)
        s.commit()
        assertEquals(1_600_000_000_000L, File(root, "t.txt").lastModified())
    }

    @Test fun partialFilesAreNotListed() {
        write("a.txt", "x"); write(".a.txt.1234${LocalStorageProvider.PARTIAL_SUFFIX}", "half")
        assertEquals(listOf("a.txt"), p.listChildren(p.rootId).map { it.name })
    }

    @Test fun namesAreValidated() {
        for (bad in listOf("", " ", ".", "..", "a/b", "a\u0000b", "x".repeat(300))) {
            expectKind(StorageException.Kind.INVALID) { p.createDirectory(p.rootId, bad) }
        }
        assertNotNull(p.createDirectory(p.rootId, "Photos 2026"))
    }

    @Test fun createDirectoryRefusesExisting() {
        p.createDirectory(p.rootId, "A")
        expectKind(StorageException.Kind.EXISTS) { p.createDirectory(p.rootId, "A") }
    }

    @Test fun renameWorksAndRefusesClash() {
        val f = write("a.txt", "1"); write("b.txt", "2")
        val renamed = p.rename(f.path, "c.txt")
        assertEquals("c.txt", renamed.name)
        assertFalse(f.exists())
        expectKind(StorageException.Kind.EXISTS) { p.rename(renamed.itemId, "b.txt") }
    }

    @Test fun renameChangingOnlyCaseWorks() {
        val f = write("a.txt", "1")
        val r = p.rename(f.path, "A.txt")
        assertEquals("A.txt", r.name)
        assertTrue(root.list()!!.contains("A.txt"))
    }

    @Test fun cannotRenameOrDeleteTheRoot() {
        expectKind(StorageException.Kind.INVALID) { p.rename(p.rootId, "x") }
        expectKind(StorageException.Kind.INVALID) { p.delete(p.rootId) }
    }

    @Test fun deleteRemovesFolderTrees() {
        write("d/e/f.txt", "x"); write("d/g.txt", "y")
        p.delete(File(root, "d").path)
        assertFalse(File(root, "d").exists())
    }

    @Test fun moveWithinTheRoot() {
        val f = write("a.txt", "1"); val dir = p.createDirectory(p.rootId, "D")
        val moved = p.move(f.path, dir.itemId)
        assertEquals(File(dir.itemId, "a.txt").path, moved.itemId)
        assertFalse(f.exists())
    }

    @Test fun cannotMoveAFolderIntoItself() {
        val d = p.createDirectory(p.rootId, "D"); val e = p.createDirectory(d.itemId, "E")
        expectKind(StorageException.Kind.INVALID) { p.move(d.itemId, e.itemId) }
        expectKind(StorageException.Kind.INVALID) { p.move(d.itemId, d.itemId) }
    }

    @Test fun moveRefusesClash() {
        val d = p.createDirectory(p.rootId, "D"); write("a.txt", "1"); write("D/a.txt", "2")
        expectKind(StorageException.Kind.EXISTS) { p.move(File(root, "a.txt").path, d.itemId) }
    }

    @Test fun searchFindsNestedMatchesAndHonoursLimit() {
        write("x/report.pdf", "1"); write("x/y/Report2.txt", "2"); write("z/other.txt", "3")
        val hits = p.search(p.rootId, "report", 10, CancelToken()).map { it.name }.sorted()
        assertEquals(listOf("Report2.txt", "report.pdf"), hits)
        assertEquals(1, p.search(p.rootId, "report", 1, CancelToken()).size)
        assertEquals(emptyList<StorageItem>(), p.search(p.rootId, "  ", 10, CancelToken()))
    }

    @Test fun searchStopsWhenCancelled() {
        write("a.txt", "x")
        val t = CancelToken(); t.cancel()
        expectKind(StorageException.Kind.CANCELLED) { p.search(p.rootId, "a", 10, t) }
    }

    @Test fun pathChainGoesFromRootDown() {
        val f = write("a/b/c.txt", "x")
        val chain = p.pathChain(f.canonicalPath).map { it.name }
        assertEquals(listOf("This phone", "a", "b", "c.txt"), chain)
        assertEquals(emptyList<StorageItem>(), p.pathChain(tmp.root.path))
    }

    @Test fun openRangeReturnsOnlyTheRequestedBytes() {
        val f = write("r.bin", "0123456789")
        assertEquals("345", p.openRange(f.path, 3, 3).use { String(it.readBytes()) })
        assertEquals("89", p.openRange(f.path, 8, 100).use { String(it.readBytes()) })
    }

    @Test fun readOnlyProviderRefusesWrites() {
        val ro = LocalStorageProvider("ro", "RO", LocationKind.REMOVABLE, root, readOnly = true)
        write("a.txt", "x")
        expectKind(StorageException.Kind.DENIED) { ro.delete(File(root, "a.txt").path) }
        expectKind(StorageException.Kind.DENIED) { ro.createDirectory(ro.rootId, "n") }
        assertFalse(ro.listChildren(ro.rootId).single().capabilities.has(Capability.DELETE))
    }

    @Test fun capabilitiesReflectWritePermission() {
        val f = write("a.txt", "x")
        assertTrue(p.getItem(f.path)!!.capabilities.has(Capability.RENAME))
    }

    @Test fun infoReportsCapacity() {
        val q = LocalStorageProvider("t", "T", LocationKind.PHONE, root, spaceOf = { StorageInfo(1000, 250) })
        assertEquals(750, q.info()!!.used)
        assertEquals(0.75f, q.info()!!.usedFraction, 0.001f)
    }
}
