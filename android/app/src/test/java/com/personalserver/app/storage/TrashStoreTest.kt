package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TrashStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File
    private var now = 1_000_000_000_000L
    private lateinit var store: TrashStore

    @Before fun setUp() { root = tmp.newFolder("vol"); store = TrashStore(root, { now }, 30) }
    private fun put(rel: String, text: String = "x"): File { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeText(text); return f }
    private fun kind(block: () -> Unit): StorageException.Kind? = try { block(); null } catch (e: StorageException) { e.kind }

    @Test fun trashMovesTheFileAndListsIt() {
        val f = put("docs/a.txt", "hello")
        val e = store.trash(f)
        assertFalse(f.exists())
        assertEquals(listOf("a.txt"), store.list().map { it.name })
        assertEquals(5L, e.size)
        assertEquals(File(root, "docs").canonicalPath, e.originalParent)
    }

    @Test fun restorePutsItBack() {
        val f = put("docs/a.txt", "hello")
        val e = store.trash(f)
        val back = store.restore(e)
        assertEquals("hello", back.readText())
        assertEquals(f.canonicalPath, back.canonicalPath)
        assertEquals(0, store.count())
    }

    @Test fun restoreRecreatesAMissingFolder() {
        val f = put("a/b/c.txt")
        val e = store.trash(f)
        File(root, "a").deleteRecursively()
        assertTrue(store.restore(e).exists())
    }

    @Test fun restoreNeverOverwrites() {
        val f = put("a.txt", "old")
        val e = store.trash(f)
        put("a.txt", "new")
        val back = store.restore(e)
        assertEquals("a (1).txt", back.name)
        assertEquals("new", File(root, "a.txt").readText())
        assertEquals("old", back.readText())
    }

    @Test fun foldersAreTrashedWholeAndCountTheirSize() {
        put("d/x.txt", "123"); put("d/e/y.txt", "45")
        val e = store.trash(File(root, "d"))
        assertTrue(e.isDirectory); assertEquals(5L, e.size)
        val back = store.restore(e)
        assertTrue(File(back, "e/y.txt").exists())
    }

    @Test fun expiredEntriesAreRemovedAndFreshOnesKept() {
        val old = store.trash(put("old.txt"))
        now += 31L * 24 * 3600 * 1000
        val fresh = store.trash(put("fresh.txt"))
        assertEquals(1, store.purgeExpired())
        assertEquals(listOf("fresh.txt"), store.list().map { it.name })
        assertEquals(30, fresh.daysLeft(now, 30))
        assertEquals(0, old.daysLeft(now, 30))
    }

    @Test fun daysLeftCountsDown() {
        val e = store.trash(put("a.txt"))
        now += 10L * 24 * 3600 * 1000
        assertEquals(20, e.daysLeft(now, 30))
    }

    @Test fun purgeAndEmptyRemoveForGood() {
        val a = store.trash(put("a.txt")); store.trash(put("b.txt"))
        store.purge(a)
        assertEquals(1, store.count())
        assertEquals(1, store.emptyAll()); assertEquals(0, store.count())
    }

    @Test fun nothingOutsideTheVolumeCanBeTrashed() {
        val outside = tmp.newFile("outside.txt")
        assertEquals(StorageException.Kind.DENIED, kind { store.trash(outside) })
        assertTrue(outside.exists())
        assertEquals(StorageException.Kind.DENIED, kind { store.trash(root) })
    }

    @Test fun theBinItselfCannotBeTrashed() {
        put("a.txt"); store.trash(File(root, "a.txt"))
        assertEquals(StorageException.Kind.INVALID, kind { store.trash(File(root, LocalStorageProvider.INTERNAL_DIR)) })
    }

    @Test fun missingFileIsReported() {
        assertEquals(StorageException.Kind.NOT_FOUND, kind { store.trash(File(root, "nope.txt")) })
    }

    @Test fun corruptMetadataIsIgnoredNotFatal() {
        store.trash(put("a.txt"))
        val bin = File(File(root, LocalStorageProvider.INTERNAL_DIR), "Trash")
        File(bin, "garbage").mkdirs(); File(bin, "garbage/meta.properties").writeText("name=x")
        assertEquals(1, store.list().size)
    }

    @Test fun providerHidesTheAppFolder() {
        store.trash(put("a.txt"))
        val p = LocalStorageProvider("p", "P", LocationKind.PHONE, root)
        assertEquals(emptyList<String>(), p.listChildren(p.rootId).map { it.name })
        assertEquals(0, p.childCount(p.rootId))
        assertEquals(emptyList<String>(), p.search(p.rootId, "a", 10, CancelToken()).map { it.name })
    }

    @Test fun childCountAndDateFormatting() {
        put("d/a"); put("d/b"); File(root, "d/sub").mkdirs()
        val p = LocalStorageProvider("p", "P", LocationKind.PHONE, root)
        assertEquals(3, p.childCount(File(root, "d").path))
        assertEquals(-1, p.childCount(File(root, "missing").path))
        assertEquals("3 items", PathUtil.itemCount(3)); assertEquals("1 item", PathUtil.itemCount(1)); assertEquals("", PathUtil.itemCount(-1))
        val zone = java.time.ZoneId.of("UTC")
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val thisYear = java.time.ZonedDateTime.of(2026, 7, 26, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val lastYear = java.time.ZonedDateTime.of(2025, 7, 26, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("26 July", PathUtil.formatDate(thisYear, now, zone, java.util.Locale.ENGLISH))
        assertEquals("26 Jul 2025", PathUtil.formatDate(lastYear, now, zone, java.util.Locale.ENGLISH))
        assertEquals("", PathUtil.formatDate(0, now, zone, java.util.Locale.ENGLISH))
    }
}
