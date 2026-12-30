package com.personalserver.app.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Cached folder listings and previews, plain-column category queries, and copying between storages of every kind. */
class StorageListingAndCopyTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File

    @Before fun setUp() { dir = tmp.newFolder("cache") }

    private fun folder(id: String, name: String, parent: String? = null) = StorageItem("dev1", id, parent, name, true, capabilities = Capabilities.READ_ONLY, isVirtual = true)
    private fun file(id: String, name: String, size: Long = 10, parent: String? = null) =
        StorageItem("dev1", id, parent, name, false, size = size, modifiedAt = 1_700_000_000_000L, mime = "image/jpeg", capabilities = Capabilities.READ_ONLY, isVirtual = true, sourceLabel = "Realme")

    // ---- ListingCache -----------------------------------------------------------------------------------------

    @Test fun aSavedFolderComesBackWithItsBreadcrumbAndFiles() {
        val cache = ListingCache(dir, clock = { 5_000L })
        val chain = listOf(folder("", "Realme"), folder("sd", "SD card", ""), folder("sd/DCIM", "DCIM", "sd"))
        val items = listOf(folder("sd/DCIM/Camera", "Camera", "sd/DCIM"), file("sd/DCIM/a.jpg", "a.jpg", 1234, "sd/DCIM"))
        cache.put("dev1", "sd/DCIM", chain, items)
        val got = cache.get("dev1", "sd/DCIM")!!
        assertEquals(5_000L, got.savedAt)
        assertEquals(chain.map { it.itemId to it.name }, got.chain.map { it.itemId to it.name })
        assertEquals(listOf("Camera", "a.jpg"), got.items.map { it.name })
        assertTrue(got.items[0].isDirectory); assertFalse(got.items[1].isDirectory)
        assertEquals(1234L, got.items[1].size); assertEquals(1_700_000_000_000L, got.items[1].modifiedAt)
        assertEquals("sd/DCIM/a.jpg", got.items[1].itemId)
        assertTrue(cache.has("dev1", "sd/DCIM"))
        assertNull(cache.get("dev1", "sd"))
        assertNull(cache.get("other", "sd/DCIM"))
    }

    @Test fun savingAgainReplacesTheOldListing() {
        val cache = ListingCache(dir)
        cache.put("d", "f", emptyList(), listOf(file("f/a", "a")))
        cache.put("d", "f", emptyList(), listOf(file("f/b", "b"), file("f/c", "c")))
        assertEquals(listOf("b", "c"), cache.get("d", "f")!!.items.map { it.name })
        assertEquals(1, dir.listFiles { f -> f.name.endsWith(".lst") }!!.size)
        assertEquals(0, dir.listFiles { f -> f.name.endsWith(".tmp") }!!.size)
    }

    @Test fun aDamagedOrForeignFileIsNotAListingAndIsRemoved() {
        val cache = ListingCache(dir)
        cache.put("d", "f", emptyList(), listOf(file("f/a", "a")))
        val saved = dir.listFiles { f -> f.name.endsWith(".lst") }!!.single()
        saved.writeBytes(saved.readBytes().copyOf(20))   // cut off
        assertNull(cache.get("d", "f"))
        assertFalse(saved.exists())
        File(dir, "garbage.lst").writeText("not a listing")
        cache.forget("d")   // must not throw on junk
        assertFalse(File(dir, "garbage.lst").exists())
    }

    @Test fun forgettingALocationKeepsTheOthers() {
        val cache = ListingCache(dir)
        cache.put("dev1", "", emptyList(), listOf(file("a", "a"))); cache.put("dev1", "x", emptyList(), emptyList())
        cache.put("drive:me", "root", emptyList(), listOf(file("r", "r")))
        cache.forget("dev1")
        assertFalse(cache.has("dev1", "")); assertFalse(cache.has("dev1", "x"))
        assertTrue(cache.has("drive:me", "root"))
        assertTrue(cache.size() > 0)
        cache.clear()
        assertEquals(0L, cache.size())
    }

    @Test fun theOldestFoldersAreDroppedPastTheLimit() {
        val cache = ListingCache(dir, maxFolders = 5)
        repeat(9) { n ->
            cache.put("d", "f$n", emptyList(), emptyList())
            dir.listFiles { f -> f.name.endsWith(".lst") }!!.maxByOrNull { it.lastModified() }!!.setLastModified(1_000_000L + n * 1000L)
        }
        assertTrue(dir.listFiles { f -> f.name.endsWith(".lst") }!!.size <= 5)
        assertTrue("newest kept", cache.has("d", "f8"))
    }

    @Test fun aHugeFolderIsCutAtTheLimitInsteadOfFillingThePhone() {
        val cache = ListingCache(dir, maxItemsPerFolder = 100)
        cache.put("d", "big", emptyList(), List(250) { file("big/$it", "f$it") })
        assertEquals(100, cache.get("d", "big")!!.items.size)
    }

    @Test fun anUnwritableCacheFolderIsSilentlyNotThere() {
        val blocker = File(dir, "blocked").also { it.writeText("a file where the folder should be") }
        val cache = ListingCache(File(blocker, "sub"))
        cache.put("d", "f", emptyList(), emptyList())   // must not throw
        assertNull(cache.get("d", "f"))
        assertEquals(0L, cache.size())
    }

    // ---- ThumbDiskCache ---------------------------------------------------------------------------------------

    @Test fun previewsAreSavedAndReadBack() {
        val cache = ThumbDiskCache(dir)
        val bytes = ByteArray(300) { it.toByte() }
        assertNull(cache.get("dev1|a.jpg|160")); assertFalse(cache.has("dev1|a.jpg|160"))
        cache.put("dev1|a.jpg|160", bytes)
        assertArrayEquals(bytes, cache.get("dev1|a.jpg|160"))
        assertTrue(cache.has("dev1|a.jpg|160"))
        assertNull(cache.get("dev1|a.jpg|320"))
        cache.put("empty", ByteArray(0)); assertFalse(cache.has("empty"))
        assertEquals(300L, cache.size())
        cache.clear(); assertEquals(0L, cache.size()); assertNull(cache.get("dev1|a.jpg|160"))
    }

    @Test fun theOldestPreviewsGoWhenTheCacheIsFull() {
        val cache = ThumbDiskCache(dir, maxBytes = 10_000)
        repeat(40) { n ->
            cache.put("k$n", ByteArray(1000))
            dir.listFiles { f -> f.name.endsWith(".img") }!!.maxByOrNull { it.lastModified() }?.setLastModified(1_000_000L + n * 1000L)
        }
        cache.trim()
        assertTrue("under the cap, was ${cache.size()}", cache.size() <= 10_000)
        assertNotNull("the newest is kept", cache.get("k39"))
    }

    @Test fun previewSizesFallIntoThreeBuckets() {
        assertEquals(160, ThumbDiskCache.bucket(1)); assertEquals(160, ThumbDiskCache.bucket(160))
        assertEquals(320, ThumbDiskCache.bucket(161)); assertEquals(320, ThumbDiskCache.bucket(320))
        assertEquals(480, ThumbDiskCache.bucket(321)); assertEquals(480, ThumbDiskCache.bucket(4000))
    }

    // ---- Categories (Home: Images, Videos ...) -----------------------------------------------------------------

    @Test fun categoryQueriesUseNoSqlFunctions() {
        for (c in Category.values()) {
            val s = Categories.selection(c) ?: continue
            assertFalse("$c: ${s.clause}", Regex("\\b(lower|upper|substr|instr|length)\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(s.clause))
        }
        assertFalse(Categories.QUERY_ORDER.contains("("))
        assertTrue(Categories.QUERY_ORDER.endsWith("DESC"))
        assertTrue(Categories.isVisual(Category.IMAGES)); assertTrue(Categories.isVisual(Category.VIDEOS))
        assertFalse(Categories.isVisual(Category.AUDIO)); assertFalse(Categories.isVisual(Category.DOCUMENTS))
    }

    // ---- Copying between storages ------------------------------------------------------------------------------

    /** A provider that counts how often a folder is listed, to prove a big copy does not ask for the same listing again and again. */
    private class Counting(val inner: StorageProvider) : StorageProvider by inner {
        val lists = AtomicInteger()
        override fun listChildren(parentId: String): List<StorageItem> { lists.incrementAndGet(); return inner.listChildren(parentId) }
    }

    @Test fun aBigFolderIntoAnotherStorageListsTheDestinationOncePerFolder() {
        val aRoot = tmp.newFolder("a"); val bRoot = tmp.newFolder("b")
        repeat(60) { n -> File(aRoot, "photos/p$n.jpg").also { it.parentFile!!.mkdirs() }.writeText("x$n") }
        repeat(20) { n -> File(aRoot, "photos/sub/q$n.jpg").also { it.parentFile!!.mkdirs() }.writeText("y$n") }
        val a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot)
        val b = Counting(LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot))
        FileOps.copy(a, a.getItem(File(aRoot, "photos").canonicalPath)!!, b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals("x59", File(bRoot, "photos/p59.jpg").readText()); assertEquals("y19", File(bRoot, "photos/sub/q19.jpg").readText())
        assertEquals(80, File(bRoot, "photos").walkTopDown().count { it.isFile })
        // root + photos + sub = three listings, however many files there are
        assertTrue("destination listed ${b.lists.get()} times", b.lists.get() <= 3)
    }

    @Test fun conflictsInsideAFolderStillResolveWithTheCachedListing() {
        val aRoot = tmp.newFolder("a2"); val bRoot = tmp.newFolder("b2")
        File(aRoot, "d/a.txt").also { it.parentFile!!.mkdirs() }.writeText("new-a"); File(aRoot, "d/b.txt").writeText("new-b")
        File(bRoot, "d/a.txt").also { it.parentFile!!.mkdirs() }.writeText("old-a")
        val a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot); val b = LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot)
        FileOps.copy(a, a.getItem(File(aRoot, "d").canonicalPath)!!, b, b.rootId, ConflictPolicy.REPLACE, CancelToken())
        assertEquals("new-a", File(bRoot, "d/a.txt").readText()); assertEquals("new-b", File(bRoot, "d/b.txt").readText())
        // keep both: twice in a row must give (1) and (2), not overwrite the first copy
        val f = File(aRoot, "one.txt").also { it.writeText("1") }
        FileOps.copy(a, a.getItem(f.canonicalPath)!!, b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        FileOps.copy(a, a.getItem(f.canonicalPath)!!, b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals(setOf("one.txt", "one (1).txt"), bRoot.list()!!.filter { it.startsWith("one") }.toSet())
    }

    @Test fun twoSourceFilesWithTheSameNameInOneCopyBothSurvive() {
        // copying a folder whose children differ only by case into a case-insensitive destination must not lose either file
        val aRoot = tmp.newFolder("a3"); val bRoot = tmp.newFolder("b3")
        File(aRoot, "x/Report.txt").also { it.parentFile!!.mkdirs() }.writeText("1"); File(aRoot, "x/report.txt").writeText("2")
        val a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot); val b = LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot)
        FileOps.copy(a, a.getItem(File(aRoot, "x").canonicalPath)!!, b, b.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals(2, File(bRoot, "x").list()!!.size)
    }

    @Test fun aRemoteOnlySourceCanBeCopiedButNotMoved() {
        val aRoot = tmp.newFolder("a4"); val bRoot = tmp.newFolder("b4")
        File(aRoot, "f.txt").writeText("remote bytes")
        val real = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot)
        val remote = object : StorageProvider by real {
            override val id = "dev"; override val kind = LocationKind.DEVICE
            override fun delete(itemId: String) = throw StorageException(StorageException.Kind.UNSUPPORTED, "read only")
        }
        val dst = LocalStorageProvider("b", "B", LocationKind.COMMON, bRoot)
        val item = real.getItem(File(aRoot, "f.txt").canonicalPath)!!
        FileOps.copy(remote, item, dst, dst.rootId, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals("remote bytes", File(bRoot, "f.txt").readText())
        // a move from a read-only source copies, then cannot delete: the original is still there
        try { FileOps.move(remote, item, dst, dst.rootId, ConflictPolicy.KEEP_BOTH, CancelToken()); org.junit.Assert.fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.UNSUPPORTED, e.kind) }
        assertTrue(File(aRoot, "f.txt").exists())
    }

    @Test fun cancellingHalfWayLeavesNoPartialFolderAtTheDestination() {
        val aRoot = tmp.newFolder("a5"); val bRoot = tmp.newFolder("b5")
        repeat(5) { File(aRoot, "d/f$it.bin").also { f -> f.parentFile!!.mkdirs() }.writeBytes(ByteArray(2_000_000)) }
        val a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot); val b = LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot)
        val cancel = CancelToken()
        var seen = 0
        try {
            FileOps.copy(a, a.getItem(File(aRoot, "d").canonicalPath)!!, b, b.rootId, ConflictPolicy.KEEP_BOTH, cancel) { if (++seen == 12) cancel.cancel() }
            org.junit.Assert.fail("expected cancel")
        } catch (e: StorageException) { assertEquals(StorageException.Kind.CANCELLED, e.kind) }
        assertFalse("the half-copied folder is removed", File(bRoot, "d").exists())
        assertEquals(5, File(aRoot, "d").list()!!.size)
    }
}
