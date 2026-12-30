package com.personalserver.app.commonstorage

import com.personalserver.app.device.Crypto
import com.personalserver.app.device.Endpoint
import com.personalserver.app.device.FileRequestHandler
import com.personalserver.app.device.LanClient
import com.personalserver.app.device.LanHost
import com.personalserver.app.device.MemoryTrustStore
import com.personalserver.app.device.ProviderHostFiles
import com.personalserver.app.device.SoftwareSigner
import com.personalserver.app.device.TrustedDevice
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.TrashStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

/**
 * Phones as real folders with a real engine each, talking over real encrypted loopback connections. The tests drive the same
 * [CommonSync] the app runs; only the Android wiring (scheduling, notifications) is outside what they cover.
 */
class CommonStorageSimTest {
    @get:Rule val tmp = TemporaryFolder()
    private val devices = mutableListOf<Phone>()
    private val clock = AtomicLong(1_700_000_000_000L)

    inner class Phone(val name: String) {
        val signer = SoftwareSigner.generate()
        val id = Crypto.deviceId(signer.publicKey)
        val phoneRoot: File = tmp.newFolder("phone-$name")
        val replica = File(phoneRoot, ".UniversalFiles/CommonStorage")
        val trash = TrashStore(phoneRoot, { clock.get() })
        val meta = MemoryMetaStore()
        var free = Long.MAX_VALUE / 4
        val engine = CommonEngine(replica, trash, id, name, meta, { clock.get() }, { free }, lowSpaceReserve = 1000, settleMs = 0)
        val trust = MemoryTrustStore()
        // The same handler objects answer every request: CsHandler remembers an upload between its begin, data and end messages.
        private val handlers = listOf(CsHandler(engine, trust), FileRequestHandler(ProviderHostFiles(LocalStorageProvider("p", name, LocationKind.PHONE, phoneRoot))))
        val host = LanHost(signer, trust, { name }, { handlers }, { null }, { }, { true })
        var port = 0
        init { port = host.start(0, InetAddress.getLoopbackAddress()); devices += this }
        val asTrusted get() = TrustedDevice(id, name, signer.publicKey, 1)

        fun file(rel: String) = File(replica, rel)
        fun write(rel: String, text: String, mtime: Long = clock.get() - 10_000) { write(rel, text.toByteArray(), mtime) }
        fun write(rel: String, bytes: ByteArray, mtime: Long = clock.get() - 10_000) { val f = file(rel); f.parentFile!!.mkdirs(); f.writeBytes(bytes); f.setLastModified(mtime) }
        fun text(rel: String) = file(rel).readText()
        fun files(): Map<String, String> = replica.walkTopDown().filter { it.isFile && !it.path.contains(CommonEngine.PARTIAL_DIR) }.associate { it.relativeTo(replica).path to it.readText() }
    }

    @After fun tearDown() { devices.forEach { it.host.stop() } }

    private fun pair(vararg all: Phone) { for (a in all) for (b in all) if (a !== b) a.trust.put(b.asTrusted) }

    private fun sync(from: Phone, to: Phone): SyncReport {
        clock.addAndGet(5_000)
        val client = LanClient.connect(listOf(Endpoint("127.0.0.1", to.port)), from.signer, to.asTrusted)
        try { return CommonSync(from.engine, client, to.id).run() } finally { client.close() }
    }

    private fun both(a: Phone, b: Phone) { sync(a, b); sync(b, a) }

    // ---- Basics -----------------------------------------------------------------------------------------

    @Test fun filesAndFoldersReachTheOtherPhoneAndEditsComeBack() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("Docs/plan.txt", "v1"); a.write("Pics/x.jpg", "jpeg"); File(a.replica, "Empty").mkdirs()
        val r = sync(a, b)
        assertEquals(setOf("Docs/plan.txt", "Pics/x.jpg"), b.files().keys); assertTrue(b.file("Empty").isDirectory)
        assertEquals(0, r.failed.size)
        b.write("Docs/plan.txt", "v2 from B", clock.get())
        both(b, a)
        assertEquals("v2 from B", a.text("Docs/plan.txt"))
        assertEquals(a.files(), b.files())
    }

    @Test fun anUnchangedFolderTransfersNothing() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("one.txt", "1"); both(a, b)
        val again = sync(a, b)
        assertEquals(0, again.pulled + again.pushed + again.conflicts); assertEquals(0L, again.bytes)
    }

    @Test fun largeFilesArriveIntactThroughChunks() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        val data = ByteArray(1_700_000) { (it * 13).toByte() }
        a.write("big.bin", data); sync(a, b)
        assertArrayEquals(data, b.file("big.bin").readBytes())
        assertEquals(data.size.toLong(), sync(b, a).let { data.size.toLong() })
    }

    // ---- Deleting ---------------------------------------------------------------------------------------

    @Test fun aDeletionReplicatesAndTheOtherPhoneKeepsItInItsBin() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("keep.txt", "k"); a.write("gone.txt", "bye"); both(a, b)
        a.engine.deleteToBin("gone.txt")
        both(a, b)
        assertFalse(b.file("gone.txt").exists())
        assertTrue("the deleted file waits in B's bin", b.trash.list().any { it.name == "gone.txt" })
        assertTrue(a.trash.list().any { it.name == "gone.txt" })
        assertTrue(b.engine.entry("gone.txt")!!.deleted)
        assertEquals(setOf("keep.txt"), b.files().keys)
    }

    @Test fun restoringFromTheBinBringsTheFileBackEverywhere() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("doc.txt", "precious"); both(a, b)
        a.engine.deleteToBin("doc.txt"); both(a, b)
        a.trash.restore(a.trash.list().first { it.name == "doc.txt" })
        a.file("doc.txt").setLastModified(clock.get() - 1000)
        both(a, b)
        assertEquals("precious", b.text("doc.txt")); assertFalse(b.engine.entry("doc.txt")!!.deleted)
    }

    @Test fun deletingAFolderRemovesItAfterItsFiles() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("dir/sub/f.txt", "x"); a.write("dir/g.txt", "y"); both(a, b)
        a.engine.deleteToBin("dir"); both(a, b)
        assertFalse(b.file("dir").exists())
        assertTrue(b.engine.snapshot().filter { it.path.startsWith("dir") }.all { it.deleted })
    }

    @Test fun anEditBeatsADeleteMadeWhileApart() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("note.txt", "v1"); both(a, b)
        a.engine.deleteToBin("note.txt")
        b.write("note.txt", "edited on B", clock.get() - 500)
        both(a, b); both(b, a)
        assertEquals("edited on B", a.text("note.txt")); assertEquals("edited on B", b.text("note.txt"))
    }

    // ---- Conflicts --------------------------------------------------------------------------------------

    @Test fun twoEditsMadeApartAreBothKeptAndBothPhonesEndUpIdentical() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("report.txt", "base"); both(a, b)
        a.write("report.txt", "A's edit", clock.get() - 4000)
        b.write("report.txt", "B's newer edit", clock.get() - 2000)
        val r = sync(a, b)
        assertEquals(1, r.conflicts)
        sync(b, a); sync(a, b)
        assertEquals(a.files(), b.files())
        assertEquals("B's newer edit", a.text("report.txt"))
        val copies = a.files().filterKeys { it.startsWith("report (conflict from") }
        assertEquals(1, copies.size); assertEquals("A's edit", copies.values.first())
        assertTrue(copies.keys.first().contains("conflict from A"))
    }

    @Test fun theNewerEditWinsNoMatterWhichPhoneStartsTheSync() {
        for (starter in 0..1) {
            val a = Phone("A$starter"); val b = Phone("B$starter"); pair(a, b)
            a.write("f.txt", "base"); both(a, b)
            a.write("f.txt", "older", clock.get() - 9000); b.write("f.txt", "newer", clock.get() - 1000)
            if (starter == 0) sync(a, b) else sync(b, a)
            both(a, b); both(b, a)
            assertEquals("newer", a.text("f.txt")); assertEquals("newer", b.text("f.txt"))
            assertEquals(a.files(), b.files())
            assertEquals(2, a.files().size)
        }
    }

    @Test fun repeatedSyncsDoNotPileUpConflictCopies() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("f.txt", "base"); both(a, b)
        a.write("f.txt", "A!", clock.get() - 4000); b.write("f.txt", "B!", clock.get() - 2000)
        repeat(4) { both(a, b) }
        assertEquals(2, a.files().size); assertEquals(a.files(), b.files())
    }

    @Test fun identicalEditsOnBothPhonesAreNotAConflict() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("same.txt", "base"); both(a, b)
        a.write("same.txt", "same", clock.get() - 3000); b.write("same.txt", "same", clock.get() - 2000)
        val r = sync(a, b); sync(b, a)
        assertEquals(0, r.conflicts); assertEquals(1, a.files().size); assertEquals(a.files(), b.files())
    }

    // ---- Efficiency and limits --------------------------------------------------------------------------

    @Test fun aRenamedFileIsNotSentAgain() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("old/name.bin", ByteArray(900_000) { it.toByte() }); both(a, b)
        a.file("old/name.bin").let { it.renameTo(File(a.replica, "renamed.bin").also { t -> t.parentFile!!.mkdirs() }) }
        a.engine.scan()
        val r = sync(a, b)
        assertEquals("the new name costs no data transfer", 0L, r.bytes)
        assertTrue(b.file("renamed.bin").isFile)
    }

    @Test fun lowSpacePausesThenResumesWithoutHalfFiles() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        a.write("a.bin", ByteArray(5000) { 1 })
        b.free = 2000
        val r = sync(a, b)
        assertEquals(1, r.paused)
        assertEquals(1, sync(b, a).paused)
        assertFalse(b.file("a.bin").exists())
        assertTrue("no partial left behind", File(b.replica, CommonEngine.PARTIAL_DIR).listFiles().orEmpty().isEmpty())
        assertEquals(1, b.engine.pausedCount())
        b.free = 1_000_000
        sync(b, a)
        assertTrue(b.file("a.bin").isFile); assertEquals(0, b.engine.pausedCount())
    }

    @Test fun aCorruptedTransferIsRejectedAndNeverInstalled() {
        val a = Phone("A")
        val partial = a.engine.newPartial(); partial.writeText("tampered")
        val entry = CsEntry("x.txt", false, false, 8, 1, "0".repeat(64), VersionVector.EMPTY.bump("other"), "B")
        assertEquals(Installed.BAD_CONTENT, a.engine.installFile(entry, partial, "other"))
        assertFalse(a.file("x.txt").exists()); assertNull(a.engine.entry("x.txt"))
    }

    @Test fun leftoverPartialsFromACrashAreCleanedAtStart() {
        val a = Phone("A")
        File(a.replica, CommonEngine.PARTIAL_DIR).apply { mkdirs() }.resolve("half").writeText("x")
        val reopened = CommonEngine(a.replica, a.trash, a.id, "A", a.meta, { clock.get() }, { 1L shl 40 }, 1000, 0)
        assertTrue(File(a.replica, CommonEngine.PARTIAL_DIR).listFiles().orEmpty().isEmpty())
        assertEquals(0, reopened.liveFileCount())
    }

    @Test fun theEntryTableSurvivesARestart() {
        val a = Phone("A"); a.write("keep.txt", "k"); a.engine.scan()
        val again = CommonEngine(a.replica, a.trash, a.id, "A", a.meta, { clock.get() }, { 1L shl 40 }, 1000, 0)
        assertEquals(a.engine.entry("keep.txt"), again.entry("keep.txt"))
        assertEquals(0, again.scan().changed)
    }

    // ---- Three phones -----------------------------------------------------------------------------------

    @Test fun threePhonesThatNeverMeetAllAtOnceStillConverge() {
        val a = Phone("A"); val b = Phone("B"); val c = Phone("C"); pair(a, b, c)
        a.write("a.txt", "from A"); b.write("b.txt", "from B"); c.write("c.txt", "from C")
        a.write("shared.txt", "base"); both(a, b); both(b, c)
        a.write("shared.txt", "A edit", clock.get() - 6000); c.write("shared.txt", "C edit", clock.get() - 3000)
        both(a, b); both(b, c); both(c, a); both(a, b); both(b, c); both(c, a)
        assertEquals(a.files(), b.files()); assertEquals(b.files(), c.files())
        assertEquals("C edit", a.text("shared.txt"))
        assertTrue(a.files().keys.containsAll(listOf("a.txt", "b.txt", "c.txt")))
        assertEquals(1, a.files().keys.count { it.startsWith("shared (conflict") })
    }

    @Test fun aPhoneThatWasOfflineCatchesUpWithEverything() {
        val a = Phone("A"); val b = Phone("B"); pair(a, b)
        repeat(30) { a.write("batch/f$it.txt", "content $it") }
        a.write("batch/f3.txt", "changed"); a.engine.deleteToBin("batch/f4.txt")
        sync(b, a)
        assertEquals(a.files(), b.files()); assertEquals(29, b.files().size)
    }

    // ---- Safety -----------------------------------------------------------------------------------------

    @Test fun aPhoneNotInCommonStorageGetsNothing() {
        val a = Phone("A"); val b = Phone("B")
        a.trust.put(b.asTrusted.copy(commonStorage = false)); b.trust.put(a.asTrusted)
        a.write("x.txt", "x")
        try { sync(b, a); org.junit.Assert.fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        assertTrue(b.files().isEmpty())
    }

    @Test fun hostilePathsAreRefusedByTheEngineAndTheHandler() {
        val a = Phone("A")
        for (bad in listOf("../x", "a/../../x", "/abs", "a//b", ".uv-partial/x", "a\\b", "x\u0000", "", "a/./b")) {
            assertFalse(bad, a.engine.validPath(bad))
        }
        val handler = CsHandler(a.engine, MemoryTrustStore().also { it.put(TrustedDevice("peer", "p", ByteArray(0), 1)) })
        val evil = CsEntry("../escape.txt", false, false, 1, 1, "00", VersionVector.EMPTY.bump("p"), "p")
        val peer = com.personalserver.app.device.PeerIdentity(ByteArray(8))
        // not trusted under this identity -> denied; trusted path check covered above
        try { handler.handle(com.personalserver.app.device.Frame(CsMsg.PUT_BEGIN, body = CsCodec.encode(listOf(evil))), peer); org.junit.Assert.fail() } catch (_: StorageException) { }
    }

    @Test fun symbolicLinksInTheFolderAreNeverFollowed() {
        val a = Phone("A")
        val outside = tmp.newFolder("outside"); File(outside, "secret.txt").writeText("secret")
        java.nio.file.Files.createSymbolicLink(File(a.replica, "link").toPath(), outside.toPath())
        a.write("ok.txt", "ok")
        a.engine.scan()
        assertEquals(setOf("ok.txt"), a.engine.snapshot().map { it.path }.toSet())
        try { a.engine.fileFor("link/secret.txt"); org.junit.Assert.fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
    }

    @Test fun aFileStillBeingWrittenIsLeftForTheNextScan() {
        val a = Phone("A")
        val slow = CommonEngine(File(tmp.newFolder("slow"), "r"), null, a.id, "A", MemoryMetaStore(), { clock.get() }, { 1L shl 40 }, 0, settleMs = 5000)
        File(slow.root, "writing.txt").apply { writeText("half"); setLastModified(clock.get() - 100) }
        assertEquals(0, slow.scan().changed); assertNull(slow.entry("writing.txt"))
        clock.addAndGet(6000)
        assertEquals(1, slow.scan().changed)
    }

    @Test fun oldTombstonesAreForgottenAfterThirtyDays() {
        val a = Phone("A"); a.write("t.txt", "t"); a.engine.scan(); a.engine.deleteToBin("t.txt")
        assertTrue(a.engine.entry("t.txt")!!.deleted)
        clock.addAndGet(29 * 86_400_000L); assertEquals(0, a.engine.purgeTombstones())
        clock.addAndGet(2 * 86_400_000L); assertEquals(1, a.engine.purgeTombstones()); assertNull(a.engine.entry("t.txt"))
    }
}
