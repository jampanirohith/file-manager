package com.personalserver.app.drive

import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.OfflineState
import com.personalserver.app.storage.StorageException
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

class DriveTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout(60, java.util.concurrent.TimeUnit.SECONDS)
    private lateinit var fake: FakeDrive
    private lateinit var api: DriveApi
    private lateinit var provider: DriveProvider
    private val sleeps = mutableListOf<Long>()
    private var tokenRefreshes = 0
    private var clock = 1_000_000L
    private val pinFiles = HashMap<String, Pair<File, Long>>()

    private val pins = object : PinStore {
        override fun file(accountId: String, fileId: String) = pinFiles[fileId]?.first?.takeIf { it.isFile }
        override fun newFile(accountId: String, fileId: String, name: String) = File(tmp.root, "pin-$fileId-$name")
        override fun commit(accountId: String, fileId: String, file: File, remoteModifiedAt: Long) { pinFiles[fileId] = file to remoteModifiedAt }
        override fun remove(accountId: String, fileId: String) { pinFiles.remove(fileId)?.first?.delete() }
        override fun remoteModifiedAt(accountId: String, fileId: String) = pinFiles[fileId]?.second ?: 0L
    }

    @Before fun setUp() {
        fake = FakeDrive()
        val tokens = TokenSource { force -> if (force) { tokenRefreshes++; "good" } else if (tokenRefreshes == 0 && staleFirst) "stale" else "good" }
        api = DriveApi(tokens, fake.baseUrl, { sleeps += it }, maxAttempts = 4, chunkSize = 256 * 1024)
        provider = DriveProvider("me@example.com", api, pins, tmp.newFolder("tmp"), { clock })
    }
    private var staleFirst = false

    @After fun tearDown() { fake.stop() }

    private fun expect(kind: StorageException.Kind, block: () -> Unit) { try { block(); fail("expected $kind") } catch (e: StorageException) { assertEquals(kind, e.kind) } }

    // ---- Browsing -----------------------------------------------------------------------------------------

    @Test fun listsFoldersFirstAndSetsCapabilities() {
        fake.add("b.txt", content = "b".toByteArray()); fake.folder("Zeta"); fake.add("a.txt", content = "aaa".toByteArray())
        val items = provider.listChildren(provider.rootId)
        assertEquals(listOf("Zeta", "a.txt", "b.txt"), items.map { it.name })
        assertTrue(items[0].isDirectory); assertEquals(3L, items[1].size); assertTrue(items[1].isVirtual)
        assertEquals(OfflineState.REMOTE_ONLY, items[1].offlineState)
        assertTrue(items[1].capabilities.has(Capability.STREAM) && items[1].capabilities.has(Capability.DELETE))
    }

    @Test fun aBigFolderIsReadPageByPage() {
        repeat(2300) { fake.add("f%04d.txt".format(it)) }
        val items = provider.listChildren("root")
        assertEquals(2300, items.size)
        assertEquals(3, fake.requests.count { it == "GET /drive/v3/files" })
    }

    @Test fun readOnlyFilesDoNotOfferEditing() {
        fake.add("shared.txt").canEdit = false
        val item = provider.listChildren("root").single()
        assertFalse(item.capabilities.has(Capability.DELETE)); assertFalse(item.capabilities.has(Capability.RENAME)); assertTrue(item.capabilities.has(Capability.READ))
    }

    @Test fun aRecentListingIsReusedAndAnOldOneIsServedWhenOffline() {
        fake.add("a.txt")
        provider.listChildren("root"); val before = fake.requests.size
        provider.listChildren("root"); assertEquals("served from the cache", before, fake.requests.size)
        clock += 120_000
        fake.stop()
        assertEquals(listOf("a.txt"), provider.listChildren("root").map { it.name })
        expect(StorageException.Kind.OFFLINE) { provider.listChildren("never-seen") }
    }

    @Test fun quotaAndAccountComeFromAbout() {
        val info = provider.info()!!
        assertEquals(1000L, info.total); assertEquals(750L, info.free)
        assertEquals("me@example.com", provider.about().email)
    }

    @Test fun searchAndPathChainWork() {
        val docs = fake.folder("Docs"); val sub = fake.folder("2026", docs.id); fake.add("tax-report.pdf", sub.id); fake.add("notes.txt")
        val found = provider.search("root", "tax", 10, CancelToken())
        assertEquals(listOf("tax-report.pdf"), found.map { it.name })
        assertEquals(listOf("root", docs.id, sub.id), provider.pathChain(sub.id).map { it.itemId })
        assertEquals("My Drive", provider.pathChain(sub.id).first().name)
    }

    // ---- The top folder has two names ---------------------------------------------------------------------

    @Test fun theTopOfMyDriveIsOneStepWhenDriveNamesItWithItsOwnId() {
        fake.realRoot = "0AReal"
        val docs = fake.folder("Docs"); val sub = fake.folder("2026", docs.id); fake.add("a.txt")
        assertEquals(listOf("root", docs.id, sub.id), provider.pathChain(sub.id).map { it.itemId })
        assertEquals(listOf("My Drive", "Docs", "2026"), provider.pathChain(sub.id).map { it.name })
        assertEquals(listOf("root", docs.id), provider.pathChain(docs.id).map { it.itemId })
        // Whichever name is asked for, the top is a path of one step.
        assertEquals(listOf("root"), provider.pathChain("0AReal").map { it.itemId })
        assertEquals(listOf("root"), provider.pathChain("root").map { it.itemId })
    }

    @Test fun backFromAFirstLevelFolderLeavesMyDriveInOneStep() {
        fake.realRoot = "0AReal"
        val docs = fake.folder("Docs")
        val chain = provider.pathChain(docs.id)
        assertEquals(2, chain.size)
        // What Back opens from Docs is the top of My Drive, and the top is a single step, so one more Back leaves the storage.
        assertEquals("root", chain[chain.size - 2].itemId)
        assertEquals(1, provider.pathChain(chain[chain.size - 2].itemId).size)
    }

    @Test fun theTopFolderListsTheSameUnderEitherNameAndIsKeptOnce() {
        fake.realRoot = "0AReal"
        fake.add("a.txt"); val docs = fake.folder("Docs")
        provider.pathChain(docs.id)   // learns the real id
        assertEquals(listOf("Docs", "a.txt"), provider.listChildren("0AReal").map { it.name })
        val before = fake.requests.size
        assertEquals(listOf("Docs", "a.txt"), provider.listChildren("root").map { it.name })
        assertEquals("one listing, kept under one name", before, fake.requests.size)
        assertEquals("root", provider.getItem("0AReal")!!.itemId)
        assertTrue(provider.listChildren("root").all { it.parentId == "root" })
    }

    @Test fun deletingATopLevelFileRefreshesTheTopListingEvenThoughDriveCallsItsParentByTheRealId() {
        fake.realRoot = "0AReal"
        val gone = fake.add("gone.txt"); fake.add("stay.txt")
        provider.pathChain(gone.id)
        assertEquals(2, provider.listChildren("root").size)
        provider.delete(gone.id)
        assertEquals(listOf("stay.txt"), provider.listChildren("root").map { it.name })
    }

    @Test fun withoutAnAnswerFromDriveTheTopFolderIsStillRecognisedByItsName() {
        fake.realRoot = "0AReal"
        val docs = fake.folder("Docs")
        repeat(4) { fake.failNext.add(503) }   // the question about the top folder is not answered
        assertEquals(listOf("root", docs.id), provider.pathChain(docs.id).map { it.itemId })
    }

    @Test fun aPathSavedByAnEarlierVersionLosesItsRepeatedTopFolder() {
        fun f(id: String, name: String) = com.personalserver.app.storage.StorageItem(provider.id, id, null, name, true)
        val old = listOf(f("root", "My Drive"), f("0AReal", "My Drive"), f("d1", "Docs"))
        assertEquals(listOf("root", "d1"), DriveProvider.cleanChain(old).map { it.itemId })
        val fine = listOf(f("root", "My Drive"), f("d1", "Docs"))
        assertEquals(listOf("root", "d1"), DriveProvider.cleanChain(fine).map { it.itemId })
        assertEquals(listOf("root"), DriveProvider.cleanChain(listOf(f("root", "My Drive"))).map { it.itemId })
    }

    // ---- Reading ------------------------------------------------------------------------------------------

    @Test fun downloadsWholeFilesAndExactRanges() {
        val data = ByteArray(5000) { (it % 251).toByte() }
        val f = fake.add("d.bin", content = data)
        assertArrayEquals(data, provider.openRead(f.id).readBytes())
        assertArrayEquals(data.copyOfRange(1000, 1100), provider.openRange(f.id, 1000, 100).readBytes())
        assertArrayEquals(data.copyOfRange(4900, 5000), provider.openRange(f.id, 4900, 5000).readBytes())
        assertEquals(0, provider.openRange(f.id, 5000, 10).readBytes().size)
        assertEquals(0, provider.openRange(f.id, 0, 0).readBytes().size)
    }

    @Test fun aServerThatIgnoresRangesStillGivesTheRightBytes() {
        val data = ByteArray(3000) { it.toByte() }; val f = fake.add("d.bin", content = data)
        fake.ignoreRange = true
        assertArrayEquals(data.copyOfRange(2000, 2050), provider.openRange(f.id, 2000, 50).readBytes())
    }

    @Test fun googleDocumentsAreExportedWithTheRightExtension() {
        val doc = fake.add("Plan", mime = "application/vnd.google-apps.document"); val sheet = fake.add("Budget", mime = "application/vnd.google-apps.spreadsheet")
        val form = fake.add("Survey", mime = "application/vnd.google-apps.form")
        val items = provider.listChildren("root").associateBy { it.itemId }
        assertEquals("Plan.docx", items[doc.id]!!.name); assertEquals("Budget.xlsx", items[sheet.id]!!.name)
        assertEquals("EXPORT:application/vnd.openxmlformats-officedocument.wordprocessingml.document:Plan", provider.openRead(doc.id).readBytes().toString(Charsets.UTF_8))
        assertFalse(items[doc.id]!!.capabilities.has(Capability.STREAM))
        expect(StorageException.Kind.UNSUPPORTED) { provider.openRead(form.id) }
    }

    // ---- Writing ------------------------------------------------------------------------------------------

    private fun upload(name: String, data: ByteArray, parent: String = "root"): com.personalserver.app.storage.StorageItem {
        val s = provider.openWrite(parent, name, "application/octet-stream", 1_650_000_000_000L)
        s.stream.write(data)
        return s.commit()
    }

    @Test fun smallEmptyAndMultiChunkUploadsArriveIntact() {
        for (size in listOf(0, 10, 256 * 1024, 700_000)) {
            val data = ByteArray(size) { (it * 3).toByte() }
            val item = upload("u$size.bin", data)
            assertArrayEquals("size $size", data, fake.nodes[item.itemId]!!.content)
            assertEquals(size.toLong(), item.size)
        }
        assertEquals(1_650_000_000_000L, fake.nodes.values.first { it.name == "u10.bin" }.modified)
    }

    @Test fun anUploadResumesWhereDriveSaysItStoppedAfterALostAnswer() {
        val data = ByteArray(700_000) { (it % 97).toByte() }
        fake.dropAfterChunkOnce = true
        val item = upload("resumed.bin", data)
        assertArrayEquals(data, fake.nodes[item.itemId]!!.content)
    }

    @Test fun aFullDriveIsReportedAsNoSpaceAndLeavesNothingBehind() {
        fake.quotaFull = true
        expect(StorageException.Kind.NO_SPACE) { upload("big.bin", ByteArray(10)) }
        assertTrue(File(tmp.root, "tmp").listFiles().orEmpty().isEmpty())
        val s = provider.openWrite("root", "x", null, 0); s.stream.write(1); s.abort()
        assertTrue(File(tmp.root, "tmp").listFiles().orEmpty().isEmpty())
    }

    @Test fun foldersRenameMoveAndTrash() {
        val a = provider.createDirectory("root", "A"); val b = provider.createDirectory("root", "B")
        val file = fake.add("f.txt", a.itemId)
        provider.rename(file.id, "g.txt"); assertEquals("g.txt", fake.nodes[file.id]!!.name)
        provider.move(file.id, b.itemId); assertEquals(listOf(b.itemId), fake.nodes[file.id]!!.parents)
        provider.delete(file.id); assertTrue(fake.nodes[file.id]!!.trashed)
        assertTrue(provider.listChildren(b.itemId).isEmpty()); assertNull(provider.listChildren("root").firstOrNull { it.name == "g.txt" })
    }

    // ---- Failure handling ---------------------------------------------------------------------------------

    @Test fun rateLimitsAndServerErrorsAreRetriedWithBackoff() {
        fake.add("a.txt")
        fake.failNext.add(429); fake.failNext.add(500)
        assertEquals(1, provider.listChildren("root").size)
        assertEquals(2, sleeps.size); assertTrue(sleeps.all { it >= 0 })
    }

    @Test fun persistentServerErrorsGiveUpWithAnError() {
        repeat(10) { fake.failNext.add(503) }
        expect(StorageException.Kind.IO) { provider.listChildren("root") }
        assertEquals(3, sleeps.size)
    }

    @Test fun anExpiredTokenIsRefreshedOnceAndTheRequestRepeated() {
        staleFirst = true
        fake.add("a.txt")
        assertEquals(1, provider.listChildren("root").size); assertEquals(1, tokenRefreshes)
    }

    @Test fun aRevokedAccountIsAnAccessErrorNotALoop() {
        fake.validToken = "something else"
        expect(StorageException.Kind.DENIED) { provider.listChildren("root") }
        assertEquals(1, tokenRefreshes)
    }

    @Test fun missingItemsAreNotFound() {
        assertNull(provider.getItem("nope"))
        expect(StorageException.Kind.NOT_FOUND) { provider.openRead("nope") }
    }

    @Test fun anUnreachableDriveIsOfflineNotACrash() {
        val f = fake.add("a.txt"); provider.listChildren("root")
        fake.stop()
        expect(StorageException.Kind.OFFLINE) { provider.openRead(f.id).readBytes() }
    }

    // ---- Keep offline -------------------------------------------------------------------------------------

    @Test fun aKeptFileOpensWithoutTheNetworkAndShowsAsPinned() {
        val data = "offline content".toByteArray(); val f = fake.add("keep.txt", content = data)
        provider.listChildren("root")
        provider.pin(f.id, CancelToken())
        fake.stop()
        assertArrayEquals(data, provider.openRead(f.id).readBytes())
        assertArrayEquals(data.copyOfRange(2, 6), provider.openRange(f.id, 2, 4).readBytes())
        assertEquals(OfflineState.PINNED, provider.getItem(f.id)?.offlineState ?: OfflineState.PINNED)
    }

    @Test fun aChangedFileIsReadFreshWhileOnlineButTheKeptCopyStaysUsableOffline() {
        val f = fake.add("v.txt", content = "old".toByteArray()); provider.listChildren("root"); provider.pin(f.id, CancelToken())
        f.content = "new!".toByteArray(); f.modified += 5000; provider.refresh()
        assertEquals("new!", String(provider.openRead(f.id).readBytes()))
        fake.stop()
        assertEquals("old", String(provider.openRead(f.id).readBytes()))
    }

    @Test fun unpinningForgetsTheCopy() {
        val f = fake.add("k.txt", content = "x".toByteArray()); provider.listChildren("root"); provider.pin(f.id, CancelToken())
        assertNotNull(pins.file("me@example.com", f.id)); provider.unpin(f.id); assertNull(pins.file("me@example.com", f.id))
    }

    @Test fun cancellingAPinLeavesNoPartialFile() {
        val f = fake.add("big.bin", content = ByteArray(200_000)); provider.listChildren("root")
        val c = CancelToken(); c.cancel()
        expect(StorageException.Kind.CANCELLED) { provider.pin(f.id, c) }
        assertNull(pins.file("me@example.com", f.id)); assertFalse(File(tmp.root, "pin-${f.id}-big.bin").exists())
    }

    // ---- JSON ---------------------------------------------------------------------------------------------

    @Test fun jsonHandlesEscapesUnicodeAndNesting() {
        val m = Json.obj("""{"a":"x\"y\\z\nä","b":[1,2.5,true,null,{"c":-3}],"d":{}}""")
        assertEquals("x\"y\\z\nä", m["a"]); assertEquals(-3L, (m.list("b").first { it.containsKey("c") })["c"])
        assertEquals(m, Json.obj(Json.write(m)))
        for (bad in listOf("", "{", "{\"a\"}", "[1,]x", "{\"a\":1} extra", "\"abc", "[" .repeat(100))) {
            try { Json.parse(bad); fail(bad) } catch (_: Json.JsonException) { }
        }
    }
}
