package com.filemanager.app.storage

import org.junit.After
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Save offline (3.6): files and folders of another phone or of Drive kept on this phone. A plain local provider stands in for the
 * other phone, because the store only talks to the [StorageProvider] contract.
 */
class Offline36Test {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var sourceRoot: File
    private lateinit var source: LocalStorageProvider
    private lateinit var store: OfflineStore

    @Before fun setUp() {
        sourceRoot = tmp.newFolder("source")
        source = LocalStorageProvider("dev:other", "Other phone", LocationKind.PHONE, sourceRoot)
        store = OfflineStore(File(tmp.newFolder("app"), "offline"))
    }

    private fun write(rel: String, text: String, modified: Long = 0L): StorageItem {
        val f = File(sourceRoot, rel); f.parentFile!!.mkdirs(); f.writeText(text)
        if (modified > 0) f.setLastModified(modified)
        return source.getItem(f.canonicalPath)!!
    }

    private fun folder(rel: String): StorageItem = source.getItem(File(sourceRoot, rel).canonicalPath)!!

    private fun save(item: StorageItem, cancel: CancelToken = CancelToken()): OfflineStore.Plan {
        val plan = store.plan(source, item, cancel)
        store.download(source, plan, cancel) { }
        store.addMark(item)
        return plan
    }

    // ---- Planning and saving -------------------------------------------------------------------------------------

    @Test fun aPlanListsEveryMissingFileOfAFolderAndItsSize() {
        write("gate/a.txt", "12345"); write("gate/notes/b.txt", "1234567890")
        val plan = store.plan(source, folder("gate"), CancelToken())
        assertEquals(setOf("a.txt", "b.txt"), plan.files.map { it.name }.toSet())
        assertEquals(15L, plan.bytes)
    }

    @Test fun savingKeepsTheFilesAndTheFolderListingsSoItBrowsesWithNoConnection() {
        val a = write("gate/a.txt", "hello"); write("gate/notes/b.txt", "world")
        val gate = folder("gate")
        save(gate)
        assertEquals("hello", store.fileFor(source.id, a.itemId)!!.readText())
        assertNotNull("the saved folder's own listing", store.listings.get(source.id, gate.itemId))
        assertNotNull("the listing of the folder inside it", store.listings.get(source.id, folder("gate/notes").itemId))
        assertNotNull("the way down from the top is listed too, so the folder can be reached", store.listings.get(source.id, source.rootId))
        assertTrue(store.isMarked(source.id, gate.itemId))
        assertEquals(2, store.fileCount())
    }

    @Test fun savingAgainFetchesNothingWhenNothingChanged() {
        write("gate/a.txt", "hello")
        save(folder("gate"))
        assertTrue(store.plan(source, folder("gate"), CancelToken()).files.isEmpty())
    }

    @Test fun aFileThatChangedAtTheSourceIsFetchedAgain() {
        val a = write("gate/a.txt", "hello", modified = 1_000_000L)
        save(folder("gate"))
        assertNotNull(store.currentFor(source.id, a))
        val changed = write("gate/a.txt", "hello, longer now", modified = 2_000_000L)
        assertNull("the copy is of an older version", store.currentFor(source.id, changed))
        val plan = store.plan(source, folder("gate"), CancelToken())
        assertEquals(listOf("a.txt"), plan.files.map { it.name })
        store.download(source, plan, CancelToken()) { }
        assertEquals("hello, longer now", store.fileFor(source.id, a.itemId)!!.readText())
    }

    @Test fun aFileThatIsGoneAtTheSourceIsForgottenWhenSavingAgain() {
        val a = write("gate/a.txt", "hello"); write("gate/b.txt", "world")
        save(folder("gate"))
        File(sourceRoot, "gate/a.txt").delete()
        store.plan(source, folder("gate"), CancelToken())
        assertNull(store.fileFor(source.id, a.itemId))
        assertEquals(1, store.fileCount())
    }

    @Test fun aCancelledSaveLeavesNoHalfFinishedCopy() {
        val a = write("gate/a.txt", "x".repeat(10_000))
        val plan = store.plan(source, folder("gate"), CancelToken())
        val cancel = CancelToken().apply { cancel() }
        try { store.download(source, plan, cancel) { }; org.junit.Assert.fail("expected a cancel") } catch (e: StorageException) { assertEquals(StorageException.Kind.CANCELLED, e.kind) }
        assertNull(store.fileFor(source.id, a.itemId))
        assertEquals(0, store.fileCount())
    }

    @Test fun aFileGoneBetweenPlanAndDownloadIsSkippedAndTheRestIsStillSaved() {
        val gone = write("gate/gone.txt", "1"); val kept = write("gate/kept.txt", "2")
        val plan = store.plan(source, folder("gate"), CancelToken())
        File(sourceRoot, "gate/gone.txt").delete()
        try { store.download(source, plan, CancelToken()) { }; org.junit.Assert.fail("expected the report of the missing file") }
        catch (e: StorageException) { assertEquals(StorageException.Kind.NOT_FOUND, e.kind) }
        assertNull(store.fileFor(source.id, gone.itemId))
        assertEquals("2", store.fileFor(source.id, kept.itemId)!!.readText())
    }

    @Test fun progressReachesTheTotal() {
        write("gate/a.txt", "x".repeat(1000)); write("gate/b.txt", "y".repeat(500))
        val plan = store.plan(source, folder("gate"), CancelToken())
        var last: OpProgress? = null
        store.download(source, plan, CancelToken()) { last = it }
        assertEquals(1500L, last!!.totalBytes)
        assertEquals(1500L, last!!.doneBytes)
    }

    // ---- What the lists show -------------------------------------------------------------------------------------

    @Test fun savedFilesAndFoldersAreMarkedAvailableOffline() {
        write("gate/a.txt", "hello"); write("gate/notes/b.txt", "world"); write("other/c.txt", "x")
        save(folder("gate"))
        val gateChain = source.pathChain(folder("gate").itemId).map { it.itemId }
        val inside = store.decorate(source.id, gateChain, source.listChildren(folder("gate").itemId))
        assertTrue("everything inside a saved folder is available", inside.all { it.offlineState == OfflineState.PINNED })
        val rootChain = source.pathChain(source.rootId).map { it.itemId }
        val top = store.decorate(source.id, rootChain, source.listChildren(source.rootId)).associateBy { it.name }
        assertEquals(OfflineState.PINNED, top["gate"]!!.offlineState)
        assertFalse("a folder that was not saved is not marked", top["other"]!!.offlineState == OfflineState.PINNED)
    }

    @Test fun anAllSavedSelectionOffersRemoveInsteadOfSave() {
        val a = write("a.txt", "1"); val b = write("b.txt", "2")
        save(a)
        val chain = source.pathChain(source.rootId).map { it.itemId }
        assertTrue(store.allSaved(source.id, chain, listOf(a)))
        assertFalse(store.allSaved(source.id, chain, listOf(a, b)))
        assertFalse(store.allSaved(source.id, chain, emptyList()))
    }

    // ---- Removing ------------------------------------------------------------------------------------------------

    @Test fun removingAFolderRemovesItsFilesListingsAndMark() {
        write("gate/a.txt", "hello"); write("gate/notes/b.txt", "world")
        val gate = folder("gate")
        save(gate)
        store.forget(source.id, gate)
        assertEquals(0, store.fileCount())
        assertNull(store.listings.get(source.id, gate.itemId))
        assertFalse(store.isMarked(source.id, gate.itemId))
        assertTrue(store.marks().isEmpty())
    }

    @Test fun removingADeviceRemovesTheCopiesInsideItsSavedFoldersToo() {
        write("gate/a.txt", "hello"); write("gate/notes/b.txt", "world")
        save(folder("gate"))
        assertEquals(2, store.fileCount())
        store.forgetStorage(source.id)
        assertEquals("the files inside a saved folder do not stay behind", 0, store.fileCount())
        assertTrue(store.marks().isEmpty())
        assertNull(store.listings.get(source.id, folder("gate").itemId))
    }

    @Test fun removingOneDeviceLeavesTheOthersAlone() {
        val a = write("a.txt", "1")
        save(a)
        store.forgetStorage("dev:somebody-else")
        assertEquals(1, store.fileCount())
        assertTrue(store.isMarked(source.id, a.itemId))
    }

    @Test fun clearRemovesEverything() {
        write("gate/a.txt", "hello")
        save(folder("gate"))
        store.clear()
        assertEquals(0, store.fileCount())
        assertTrue(store.marks().isEmpty())
        assertEquals(0L, store.size())
    }

    @Test fun theMarksSurviveARestart() {
        val a = write("a.txt", "1")
        save(a)
        val again = OfflineStore(File(tmp.root, "app/offline"))
        assertTrue(again.isMarked(source.id, a.itemId))
        assertEquals("1", again.fileFor(source.id, a.itemId)!!.readText())
        assertEquals(listOf("a.txt"), again.marks().map { it.name })
    }

    @Test fun aHostileFileNameCannotEscapeTheStore() {
        val item = StorageItem(source.id, "/x/../../evil", "/x", "../../evil.txt", false, 3, 0)
        val fake = object : StorageProvider by source {
            override fun openRead(itemId: String) = java.io.ByteArrayInputStream("abc".toByteArray())
        }
        store.download(fake, OfflineStore.Plan(listOf(item), 3), CancelToken()) { }
        val saved = store.fileFor(source.id, item.itemId)!!
        assertTrue(saved.canonicalPath.startsWith(File(tmp.root, "app/offline").canonicalPath))
        assertFalse(saved.name.contains("/"))
    }

    // ---- As a queued job -----------------------------------------------------------------------------------------

    @Test fun theTransferQueueSavesAndRemovesOfflineCopiesWithAProgressLine() {
        write("gate/a.txt", "hello"); write("gate/b.txt", "world")
        val gate = folder("gate")
        val tm = TransferManager()
        try {
            fun await(id: Long): TransferStatus {
                val latch = CountDownLatch(1)
                var result: TransferStatus? = null
                val l = object : TransferManager.Listener {
                    override fun onTransferChanged(status: TransferStatus) { if (status.id == id && status.isFinished) { result = status; latch.countDown() } }
                }
                tm.addListener(l)
                tm.snapshot().firstOrNull { it.id == id && it.isFinished }?.let { tm.removeListener(l); return it }
                assertTrue("job did not finish", latch.await(10, TimeUnit.SECONDS))
                tm.removeListener(l)
                return result!!
            }
            val saved = await(tm.submit(TransferRequest(TransferKind.OFFLINE_SAVE, source, listOf(gate), offline = store)))
            assertEquals(TransferState.DONE, saved.state)
            assertEquals("Saved 1 item offline", TransferText.describe(saved))
            assertEquals(2, store.fileCount())
            assertTrue(store.isMarked(source.id, gate.itemId))

            val removed = await(tm.submit(TransferRequest(TransferKind.OFFLINE_REMOVE, source, listOf(gate), offline = store)))
            assertEquals(TransferState.DONE, removed.state)
            assertEquals("Removed the offline copy of 1 item", TransferText.describe(removed))
            assertEquals(0, store.fileCount())
        } finally { tm.shutdown() }
    }

    @Test fun theBannerWordsForSavingOffline() {
        fun status(state: TransferState, done: Long = 0, total: Long = 0, name: String = "Notes.pdf", msg: String? = null, failed: List<String> = emptyList()) =
            TransferStatus(1, TransferKind.OFFLINE_SAVE, state, 1, 0, total, done, name, msg, failed)
        assertEquals("Saving \"Notes.pdf\" offline… 40%", TransferText.describe(status(TransferState.RUNNING, 40, 100)))
        assertEquals("Getting ready to save \"Notes.pdf\" offline…", TransferText.describe(status(TransferState.RUNNING)))
        assertEquals("Couldn't save 1 item offline: Not enough space", TransferText.describe(status(TransferState.FAILED, msg = "Not enough space", failed = listOf("Notes.pdf"))))
        assertEquals("Cancelled", TransferText.describe(status(TransferState.CANCELLED)))
    }
}
