package com.personalserver.app.hub

import com.personalserver.app.commonstorage.CommonEngine
import com.personalserver.app.commonstorage.CommonStorageProvider
import com.personalserver.app.commonstorage.MemoryMetaStore
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.SyncState
import com.personalserver.app.storage.TrashStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PinStoreAndCommonProviderTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- Offline copies of Drive files --------------------------------------------------------------------

    @Test fun aCopyIsInvisibleUntilCommittedAndForgottenWhenRemoved() {
        val store = FilePinStore(tmp.newFolder("pins"))
        val part = store.newFile("me@x.com", "id/with/slash", "Report: final?.pdf")
        part.writeText("data")
        assertNull("a partial download is not a kept file", store.file("me@x.com", "id/with/slash"))
        store.commit("me@x.com", "id/with/slash", part, 1234L)
        val kept = store.file("me@x.com", "id/with/slash")!!
        assertEquals("data", kept.readText()); assertFalse(kept.name.endsWith(".part")); assertEquals(1234L, store.remoteModifiedAt("me@x.com", "id/with/slash"))
        assertTrue("stays inside the store", kept.canonicalPath.startsWith(tmp.root.canonicalPath))
        store.remove("me@x.com", "id/with/slash")
        assertNull(store.file("me@x.com", "id/with/slash")); assertEquals(0L, store.remoteModifiedAt("me@x.com", "id/with/slash"))
    }

    @Test fun aNewDownloadReplacesTheOldCopyAndAFailedOneLeavesItAlone() {
        val store = FilePinStore(tmp.newFolder("pins"))
        store.newFile("a", "f", "v.txt").also { it.writeText("old") }.let { store.commit("a", "f", it, 1) }
        val next = store.newFile("a", "f", "v.txt"); next.writeText("half")           // never committed: the download failed
        assertEquals("old", store.file("a", "f")!!.readText())
        store.newFile("a", "f", "v.txt").also { it.writeText("new") }.let { store.commit("a", "f", it, 2) }
        assertEquals("new", store.file("a", "f")!!.readText()); assertEquals(2L, store.remoteModifiedAt("a", "f"))
        assertEquals(1, File(tmp.root, "pins").walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.count())
    }

    @Test fun accountsAreKeptApartAndCanBeRemovedTogether() {
        val store = FilePinStore(tmp.newFolder("pins"))
        for (acct in listOf("a@x.com", "b@x.com")) store.newFile(acct, "same-id", "f.txt").also { it.writeText(acct) }.let { store.commit(acct, "same-id", it, 1) }
        assertEquals("a@x.com", store.file("a@x.com", "same-id")!!.readText()); assertEquals("b@x.com", store.file("b@x.com", "same-id")!!.readText())
        assertTrue(store.sizeOf("a@x.com") > 0)
        store.removeAccount("a@x.com")
        assertNull(store.file("a@x.com", "same-id")); assertNotNull(store.file("b@x.com", "same-id"))
    }

    // ---- Common Storage as a location ----------------------------------------------------------------------

    private fun provider(): Pair<CommonStorageProvider, CommonEngine> {
        val root = tmp.newFolder("phone"); var changes = 0
        val engine = CommonEngine(File(root, ".UniversalFiles/CommonStorage"), TrashStore(root), "self", "Self", MemoryMetaStore(), { 1_700_000_000_000L }, { Long.MAX_VALUE / 4 }, lowSpaceReserve = 0, settleMs = 0)
        return CommonStorageProvider(engine, { setOf("peer") }, onChanged = { changes++ }) to engine
    }

    @Test fun writesThroughTheProviderAreRecordedForSync() {
        val (p, engine) = provider()
        val out = p.openWrite(p.rootId, "note.txt", "text/plain", 0)
        out.stream.write("hi".toByteArray()); val item = out.commit()
        assertEquals("note.txt", item.name)
        assertTrue(engine.snapshot().any { it.path == "note.txt" && !it.deleted })
        val dir = p.createDirectory(p.rootId, "Docs"); assertTrue(dir.isDirectory)
        assertEquals(setOf("Docs", "note.txt"), p.listChildren(p.rootId).map { it.name }.toSet())
        assertTrue(p.getItem(item.itemId)!!.capabilities.has(Capability.WRITE))
        assertEquals(item.itemId, p.localFile(item.itemId)!!.path)
    }

    @Test fun deleteGoesThroughTheBinAndLeavesATombstone() {
        val (p, engine) = provider()
        val out = p.openWrite(p.rootId, "gone.txt", null, 0); out.stream.write(1); val item = out.commit()
        p.delete(item.itemId)
        assertTrue(p.listChildren(p.rootId).none { it.name == "gone.txt" })
        assertTrue("a tombstone tells other devices", engine.snapshot().any { it.path == "gone.txt" && it.deleted })
    }

    @Test fun theAppsPartialFolderNeverShowsUp() {
        val (p, engine) = provider()
        File(engine.root, CommonEngine.PARTIAL_DIR).apply { mkdirs() }.resolve("x.part").writeText("half")
        assertTrue(p.listChildren(p.rootId).none { it.name == CommonEngine.PARTIAL_DIR })
        assertEquals(SyncState.NONE, p.getItem(p.rootId)!!.syncState)
    }
}
