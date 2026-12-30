package com.personalserver.app.storage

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
import java.util.concurrent.atomic.AtomicLong

/** Offline copies follow their source by themselves. A local provider stands in for the other device, as in the offline store tests. */
class OfflineRefresherTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var sourceRoot: File
    private lateinit var source: LocalStorageProvider
    private lateinit var store: OfflineStore
    private val now = AtomicLong(1_000_000L)
    private var reachable = true
    private val updated = ArrayList<String>()
    private lateinit var refresher: OfflineRefresher

    @Before fun setUp() {
        sourceRoot = tmp.newFolder("source")
        source = LocalStorageProvider("dev:other", "Other phone", LocationKind.PHONE, sourceRoot)
        store = OfflineStore(File(tmp.newFolder("app"), "offline"))
        refresher = OfflineRefresher(store, { id -> source.takeIf { it.id == id } }, { reachable }, clock = { now.get() }, onUpdated = { updated += it })
    }

    private fun write(rel: String, text: String, modified: Long): StorageItem {
        val f = File(sourceRoot, rel); f.parentFile!!.mkdirs(); f.writeText(text); f.setLastModified(modified)
        return source.getItem(f.canonicalPath)!!
    }

    private fun keep(item: StorageItem) {
        val plan = store.plan(source, item, CancelToken()); store.download(source, plan, CancelToken()) { }; store.addMark(item)
    }

    @Test fun aChangedFileIsFetchedWithoutAnyoneTappingUpdate() {
        val a = write("gate/a.txt", "hello", 1_000_000L)
        keep(source.getItem(File(sourceRoot, "gate").canonicalPath)!!)
        write("gate/a.txt", "hello, longer now", 2_000_000L)
        now.addAndGet(60_000)
        val r = refresher.refresh(source.id)!!
        assertEquals(1, r.fetched)
        assertEquals("hello, longer now", store.fileFor(source.id, a.itemId)!!.readText())
        assertEquals(listOf(source.id), updated)
    }

    @Test fun aNewFileInASavedFolderIsAddedAndARemovedOneIsForgotten() {
        write("gate/a.txt", "a", 1_000_000L); val b = write("gate/b.txt", "b", 1_000_000L)
        keep(source.getItem(File(sourceRoot, "gate").canonicalPath)!!)
        val c = write("gate/c.txt", "c", 1_000_000L)
        File(sourceRoot, "gate/b.txt").delete()
        now.addAndGet(60_000)
        refresher.refresh(source.id)
        assertEquals("c", store.fileFor(source.id, c.itemId)!!.readText())
        assertNull("forgotten with the source", store.fileFor(source.id, b.itemId))
    }

    @Test fun nothingIsDownloadedWhenNothingChanged() {
        keep(write("gate/a.txt", "a", 1_000_000L).let { source.getItem(File(sourceRoot, "gate").canonicalPath)!! })
        now.addAndGet(60_000)
        assertEquals(0, refresher.refresh(source.id)!!.fetched)
        assertTrue(updated.isEmpty())
    }

    @Test fun aDeviceThatIsNotReachableIsLeftAloneAndItsCopiesStay() {
        val a = write("gate/a.txt", "old", 1_000_000L)
        keep(source.getItem(File(sourceRoot, "gate").canonicalPath)!!)
        write("gate/a.txt", "new and longer", 2_000_000L)
        reachable = false; now.addAndGet(60_000)
        val r = refresher.refresh(source.id)!!
        assertEquals(0, r.checked); assertEquals("old", store.fileFor(source.id, a.itemId)!!.readText())
    }

    @Test fun theSameItemIsNotCheckedAgainWithinTheMinimumGap() {
        keep(write("gate/a.txt", "a", 1_000_000L).let { source.getItem(File(sourceRoot, "gate").canonicalPath)!! })
        now.addAndGet(60_000)
        assertEquals(1, refresher.refresh(source.id, minGapMs = 30_000)!!.checked)
        now.addAndGet(5_000)
        assertEquals("checked 5 s ago", 0, refresher.refresh(source.id, minGapMs = 30_000)!!.checked)
        now.addAndGet(30_000)
        assertEquals(1, refresher.refresh(source.id, minGapMs = 30_000)!!.checked)
    }

    @Test fun anItemThatIsGoneAtTheSourceKeepsItsCopyUntilThePersonRemovesIt() {
        val a = write("solo.txt", "keep me", 1_000_000L)
        keep(a)
        File(sourceRoot, "solo.txt").delete()
        now.addAndGet(60_000)
        refresher.refresh(source.id)
        assertNotNull(store.fileFor(source.id, a.itemId)); assertTrue(store.isMarked(source.id, a.itemId))
    }

    @Test fun aRequestDuringARunIsRemembered() {
        keep(write("gate/a.txt", "a", 1_000_000L).let { source.getItem(File(sourceRoot, "gate").canonicalPath)!! })
        now.addAndGet(60_000)
        var nested: OfflineRefresher.Result? = OfflineRefresher.Result(-1, 0, 0)
        var calls = 0
        lateinit var busy: OfflineRefresher
        busy = OfflineRefresher(store, { source }, { if (calls++ == 0) nested = busy.refresh(null); true }, clock = { now.get() })
        busy.refresh(source.id, minGapMs = 0)
        assertNull("a second request while one is running returns at once", nested)
        assertTrue("and is served after the first run, not lost", calls >= 2)
    }

    @Test fun aFolderWithOnlySomeOfItsFilesKeptShowsThePartialMark() {
        val saved = write("photos/trip/a.jpg", "a", 1_000_000L); write("photos/trip/b.jpg", "b", 1_000_000L)
        val trip = source.getItem(File(sourceRoot, "photos/trip").canonicalPath)!!
        val photos = source.getItem(File(sourceRoot, "photos").canonicalPath)!!
        keep(saved)                                                           // only the one file is kept
        val inRoot = store.decorate(source.id, listOf(source.rootId), listOf(photos))
        assertEquals(OfflineState.PARTIAL, inRoot.single().offlineState)
        val inPhotos = store.decorate(source.id, listOf(source.rootId, photos.itemId), listOf(trip))
        assertEquals(OfflineState.PARTIAL, inPhotos.single().offlineState)
        val files = store.decorate(source.id, listOf(source.rootId, photos.itemId, trip.itemId), listOf(saved, source.getItem(File(sourceRoot, "photos/trip/b.jpg").canonicalPath)!!))
        assertEquals(listOf(OfflineState.PINNED, OfflineState.LOCAL), files.map { it.offlineState })
        keep(trip)                                                            // the whole folder is kept now
        assertEquals(OfflineState.PINNED, store.decorate(source.id, listOf(source.rootId, photos.itemId), listOf(trip)).single().offlineState)
    }

    @Test fun aSiblingWithTheSameStartOfNameIsNotMarked() {
        val kept = write("ab/x.txt", "x", 1_000_000L); write("abc/y.txt", "y", 1_000_000L)
        keep(kept)
        val abc = source.getItem(File(sourceRoot, "abc").canonicalPath)!!
        assertEquals(OfflineState.LOCAL, store.decorate(source.id, listOf(source.rootId), listOf(abc)).single().offlineState)
    }
}
