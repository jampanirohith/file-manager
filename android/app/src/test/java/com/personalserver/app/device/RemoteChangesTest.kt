package com.personalserver.app.device

import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.ConflictPolicy
import com.personalserver.app.storage.FileOps
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.TrashStore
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

/**
 * Changing another device's files over the real protocol on loopback: the owner's switch, every kind of change, uploads in pieces, and
 * what must never be reachable (the app's own hidden folder, paths outside the storage, a whole storage).
 */
class RemoteChangesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hostKey = SoftwareSigner.generate()
    private val guestKey = SoftwareSigner.generate()
    private lateinit var root: File
    private lateinit var provider: LocalStorageProvider
    private lateinit var trust: MemoryTrustStore
    private lateinit var host: LanHost
    private lateinit var uploads: UploadBook
    @Volatile private var allowed = false
    @Volatile private var asked = 0
    private var useTrash = true
    private var port = 0
    private val clients = mutableListOf<RpcClient>()

    @Before fun setUp() {
        root = tmp.newFolder("phone")
        provider = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root)
        trust = MemoryTrustStore()
        uploads = UploadBook()
        val files = ProviderHostFiles(provider, trash = HostTrash { _, item -> if (useTrash) { TrashStore(root).trash(File(item.itemId)); true } else false })
        host = LanHost(hostKey, trust, { "Host phone" }, { listOf(FileRequestHandler(files, { allowed }, { asked++ }, uploads)) }, { null }, { }, { true })
        port = host.start(0, java.net.InetAddress.getLoopbackAddress())
        trust.put(TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Guest", guestKey.publicKey, 1))
    }

    @After fun tearDown() { clients.forEach { it.close() }; host.stop() }

    private val hostDevice get() = TrustedDevice(Crypto.deviceId(hostKey.publicKey), "Host phone", hostKey.publicKey, 1)
    private fun connect(): RpcClient = LanClient.connect(listOf(Endpoint("127.0.0.1", port)), guestKey, hostDevice).also { clients += it }
    private fun remote(client: RpcClient = connect()) = RemoteDeviceProvider(hostDevice, { client })
    private fun write(rel: String, bytes: ByteArray): File { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeBytes(bytes); return f }
    private fun expect(kind: StorageException.Kind, block: () -> Unit): StorageException {
        try { block() } catch (e: StorageException) { assertEquals(e.message, kind, e.kind); return e }
        fail("expected $kind"); throw IllegalStateException()
    }
    private fun send(r: RemoteDeviceProvider, parent: String, name: String, data: ByteArray): com.personalserver.app.storage.StorageItem {
        val s = r.openWrite(parent, name, null, 1_700_000_000_000L)
        s.stream.write(data)
        return s.commit()
    }

    // ---- The owner's switch ---------------------------------------------------------------------------------

    @Test fun everyChangeIsRefusedAndTheOwnerIsToldWhileNotAllowed() {
        val r = remote()
        write("a.txt", "a".toByteArray())
        r.listChildren("")
        val e = expect(StorageException.Kind.DENIED) { r.createDirectory("", "New") }
        assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("doesn't allow"))
        expect(StorageException.Kind.DENIED) { r.rename("a.txt", "b.txt") }
        expect(StorageException.Kind.DENIED) { r.delete("a.txt") }
        expect(StorageException.Kind.DENIED) { r.move("a.txt", "") }
        expect(StorageException.Kind.DENIED) { send(r, "", "up.txt", ByteArray(5)) }
        assertTrue("the owner was asked", asked >= 5)
        assertTrue(File(root, "a.txt").exists()); assertFalse(File(root, "New").exists()); assertFalse(File(root, "up.txt").exists())
        assertEquals(0, uploads.count)
        assertEquals(ChangeState.ASK, r.changeState)
    }

    @Test fun allowingChangesTakesEffectOnTheNextRequest() {
        val r = remote()
        r.listChildren("")
        expect(StorageException.Kind.DENIED) { r.createDirectory("", "Docs") }
        allowed = true
        assertEquals("Docs", r.createDirectory("", "Docs").name)
        assertTrue(File(root, "Docs").isDirectory)
        assertEquals(ChangeState.YES, r.changeState)
        allowed = false
        expect(StorageException.Kind.DENIED) { r.createDirectory("", "More") }
        assertEquals(ChangeState.ASK, r.changeState)
    }

    @Test fun theButtonsFollowWhatTheOtherDeviceSaid() {
        val r = remote()
        assertFalse(r.getItem("")!!.capabilities.has(Capability.CREATE))
        assertEquals(Capabilities.READ_ONLY, r.folderCapabilities("d"))
        write("d/x.txt", ByteArray(1))
        r.listChildren("")
        val kids = r.listChildren("d")
        assertTrue(kids[0].capabilities.has(Capability.DELETE) && kids[0].capabilities.has(Capability.RENAME))
        // This host has one storage, so its root is a real folder where things can be made.
        assertTrue(r.getItem("")!!.capabilities.has(Capability.CREATE))
        assertEquals(Capabilities.FULL, r.folderCapabilities("d"))
    }

    @Test fun whatTheDeviceLearnedIsRememberedForNextTime() {
        var saved: ChangeState? = null
        val r = RemoteDeviceProvider(hostDevice, ChangeState.UNKNOWN, { saved = it }, { connect() })
        r.listChildren("")
        assertEquals(ChangeState.ASK, saved)
        // A new session starts from what was remembered, before anything is listed.
        val again = RemoteDeviceProvider(hostDevice, ChangeState.ASK, { }, { connect() })
        assertEquals(ChangeState.ASK, again.changeState)
        assertTrue(again.folderCapabilities("Docs").has(Capability.CREATE))
        assertEquals(ChangeState.UNKNOWN, ChangeState.of("bogus")); assertEquals(ChangeState.YES, ChangeState.of(ChangeState.YES.code))
    }

    // ---- Each change -----------------------------------------------------------------------------------------

    @Test fun foldersCanBeMadeRenamedAndMoved() {
        allowed = true
        val r = remote()
        write("a/file.txt", "x".toByteArray())
        val dir = r.createDirectory("", "Made")
        assertEquals("Made", dir.itemId)
        assertTrue(File(root, "Made").isDirectory)
        val renamed = r.rename("a/file.txt", "renamed.txt")
        assertEquals("a/renamed.txt", renamed.itemId)
        assertFalse(File(root, "a/file.txt").exists())
        val moved = r.move("a/renamed.txt", "Made")
        assertEquals("Made/renamed.txt", moved.itemId)
        assertEquals("x", File(root, "Made/renamed.txt").readText())
        expect(StorageException.Kind.EXISTS) { r.createDirectory("", "Made") }
        write("a/other.txt", ByteArray(0)); write("a/third.txt", ByteArray(0))
        expect(StorageException.Kind.EXISTS) { r.rename("a/third.txt", "other.txt") }
        write("Made/other.txt", ByteArray(0))
        expect(StorageException.Kind.EXISTS) { r.move("a/other.txt", "Made") }
        expect(StorageException.Kind.NOT_FOUND) { r.rename("missing.txt", "x.txt") }
        expect(StorageException.Kind.NOT_FOUND) { r.move("Made/renamed.txt", "nowhere") }
    }

    @Test fun deletingGoesToTheOwnersRecentlyDeletedWhenThereIsOne() {
        allowed = true
        val r = remote()
        write("x/doc.txt", "keep me".toByteArray())
        r.delete("x/doc.txt")
        assertFalse(File(root, "x/doc.txt").exists())
        val bin = TrashStore(root).list()
        assertEquals(1, bin.size)
        val back = TrashStore(root).restore(bin[0])
        assertEquals("keep me", back.readText())
        // A whole folder goes too.
        write("folder/in.txt", ByteArray(3))
        r.delete("folder")
        assertFalse(File(root, "folder").exists())
        assertEquals(1, TrashStore(root).list().size)
    }

    @Test fun deletingForGoodWhenTheHostHasNoBin() {
        allowed = true; useTrash = false
        val r = remote()
        write("gone.txt", ByteArray(2))
        val raw = connect().call(Rpc.DELETE, mapOf("path" to "gone.txt"))
        assertEquals("0", raw["trashed"])
        assertFalse(File(root, "gone.txt").exists())
        assertEquals(0, TrashStore(root).list().size)
        write("gone2.txt", ByteArray(2))
        r.delete("gone2.txt")
        assertFalse(File(root, "gone2.txt").exists())
    }

    // ---- Sending files ---------------------------------------------------------------------------------------

    @Test fun smallAndEmptyFilesArriveWithTheirContent() {
        allowed = true
        val r = remote()
        val item = send(r, "", "hello.txt", "hello".toByteArray())
        assertEquals("hello.txt", item.name); assertEquals(5L, item.size)
        assertEquals("hello", File(root, "hello.txt").readText())
        send(r, "", "empty.bin", ByteArray(0))
        assertTrue(File(root, "empty.bin").isFile); assertEquals(0L, File(root, "empty.bin").length())
        assertEquals(0, uploads.count)
        assertTrue("no half-written file is left", root.walkTopDown().none { it.name.endsWith(".uvpartial") })
    }

    @Test fun aBigFileIsSentInSeveralPiecesAndIsExact() {
        allowed = true
        val r = remote()
        val data = ByteArray(3 * Rpc.MAX_CHUNK + 1234) { (it * 31 + it / 7).toByte() }
        val s = r.openWrite("", "big.bin", null, 1_700_000_000_000L)
        var at = 0
        // The way a copy loop writes: odd-sized writes that do not line up with the pieces.
        val sizes = intArrayOf(1, 7, 65_535, 100_000, 3, 262_144, 400_000)
        var i = 0
        while (at < data.size) { val n = minOf(sizes[i++ % sizes.size], data.size - at); s.stream.write(data, at, n); at += n }
        val item = s.commit()
        assertEquals(data.size.toLong(), item.size)
        assertArrayEquals(data, File(root, "big.bin").readBytes())
        assertEquals(0, uploads.count)
        assertTrue(root.walkTopDown().none { it.name.endsWith(".uvpartial") })
    }

    @Test fun nothingAppearsUntilTheLastPieceAndAnAbortLeavesNothing() {
        allowed = true
        val r = remote()
        val s = r.openWrite("", "half.bin", null, 0)
        s.stream.write(ByteArray(Rpc.MAX_CHUNK * 2 + 10))
        assertFalse("not visible before commit", File(root, "half.bin").exists())
        assertEquals(1, uploads.count)
        s.abort()
        assertEquals(0, uploads.count)
        assertFalse(File(root, "half.bin").exists())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".uvpartial") })
    }

    @Test fun aFileThatAlreadyExistsIsNotOverwritten() {
        allowed = true
        val r = remote()
        write("same.txt", "original".toByteArray())
        expect(StorageException.Kind.EXISTS) { send(r, "", "Same.TXT", ByteArray(3)) }
        assertEquals("original", File(root, "same.txt").readText())
        assertEquals(0, uploads.count)
        // A big one is refused when the first piece arrives, not after everything was sent.
        val s = r.openWrite("", "same.txt", null, 0)
        try { s.stream.write(ByteArray(Rpc.MAX_CHUNK)); fail("expected the first piece to be refused") }
        catch (e: RemoteDeviceProvider.UploadFailed) { assertEquals(StorageException.Kind.EXISTS, e.reason.kind) }
        s.abort()
        assertEquals("original", File(root, "same.txt").readText())
    }

    @Test fun piecesMustFollowEachOtherExactly() {
        allowed = true
        val c = connect()
        val id = "up1"
        c.call(Rpc.PUT, mapOf("id" to id, "offset" to "0", "path" to "", "name" to "o.bin"), ByteArray(100))
        expect(StorageException.Kind.INVALID) { c.call(Rpc.PUT, mapOf("id" to id, "offset" to "5000"), ByteArray(100)) }
        // The broken upload was cancelled, so it cannot be continued either.
        expect(StorageException.Kind.INVALID) { c.call(Rpc.PUT, mapOf("id" to id, "offset" to "100", "last" to "1"), ByteArray(1)) }
        assertFalse(File(root, "o.bin").exists())
        assertEquals(0, uploads.count)
        expect(StorageException.Kind.INVALID) { c.call(Rpc.PUT, mapOf("id" to "bad id!", "offset" to "0", "path" to "", "name" to "z"), ByteArray(1)) }
        expect(StorageException.Kind.INVALID) { c.call(Rpc.PUT, mapOf("id" to "nostart", "offset" to "10"), ByteArray(1)) }
    }

    @Test fun anUploadCannotBeTakenOverByAnotherDeviceOrTooManyAtOnce() {
        allowed = true
        val c = connect()
        for (n in 1..4) c.call(Rpc.PUT, mapOf("id" to "u$n", "offset" to "0", "path" to "", "name" to "f$n.bin"), ByteArray(10))
        expect(StorageException.Kind.INVALID) { c.call(Rpc.PUT, mapOf("id" to "u5", "offset" to "0", "path" to "", "name" to "f5.bin"), ByteArray(10)) }
        assertEquals(4, uploads.count)
        uploads.abortFor(Crypto.deviceId(guestKey.publicKey))
        assertEquals(0, uploads.count)
        assertTrue(root.walkTopDown().none { it.name.endsWith(".uvpartial") })
        assertFalse(File(root, "f1.bin").exists())
    }

    @Test fun stoppingTheAllowanceCancelsTheFileThatWasBeingSent() {
        allowed = true
        val r = remote()
        val s = r.openWrite("", "mid.bin", null, 0)
        s.stream.write(ByteArray(Rpc.MAX_CHUNK + 5))
        allowed = false
        uploads.abortFor(Crypto.deviceId(guestKey.publicKey))
        expect(StorageException.Kind.DENIED) { s.commit() }
        assertFalse(File(root, "mid.bin").exists())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".uvpartial") })
    }

    @Test fun anAbandonedUploadIsCleanedUpAfterTheIdleTime() {
        var now = 1_000L
        val book = UploadBook({ now }, 120_000L, 4)
        val files = ProviderHostFiles(provider)
        book.begin("dev", "dev/a") { files.beginUpload("", "idle.bin", 0, -1) }.upload.write(ByteArray(10))
        now += 60_000; book.sweep(); assertEquals(1, book.count)
        now += 61_000; book.sweep(); assertEquals(0, book.count)
        assertTrue(root.walkTopDown().none { it.name.endsWith(".uvpartial") })
        assertFalse(File(root, "idle.bin").exists())
    }

    // ---- What must stay out of reach -------------------------------------------------------------------------

    @Test fun badNamesAndPathsAreRefusedAndNothingLeavesTheStorage() {
        allowed = true
        val r = remote()
        write("ok/a.txt", ByteArray(1))
        for (bad in listOf("", " ", ".", "..", "a/b", "x/y", "n\u0000ul", "line\nbreak", "x".repeat(300))) {
            expect(StorageException.Kind.INVALID) { r.createDirectory("", bad) }
            expect(StorageException.Kind.INVALID) { r.rename("ok/a.txt", bad) }
        }
        for (bad in listOf("../x", "ok/../../x", "..", "a\\b", "ok\u0000x")) {
            expect(StorageException.Kind.INVALID) { r.createDirectory(bad, "z") }
            expect(StorageException.Kind.INVALID) { r.rename(bad, "z") }
            expect(StorageException.Kind.INVALID) { r.delete(bad) }
            expect(StorageException.Kind.INVALID) { r.move(bad, "ok") }
            expect(StorageException.Kind.INVALID) { r.move("ok/a.txt", bad) }
            expect(StorageException.Kind.INVALID) { send(r, bad, "z.txt", ByteArray(1)) }
        }
        assertTrue(File(root, "ok/a.txt").exists())
        assertFalse(File(root.parentFile, "x").exists()); assertFalse(File(root.parentFile, "z").exists())
    }

    @Test fun theAppsOwnHiddenFolderCanNeitherBeUsedNorCreated() {
        allowed = true
        val r = remote()
        write(".UniversalFiles/Trash/secret", "s".toByteArray())
        expect(StorageException.Kind.NOT_FOUND) { r.createDirectory(".UniversalFiles", "x") }
        expect(StorageException.Kind.NOT_FOUND) { r.rename(".UniversalFiles", "other") }
        expect(StorageException.Kind.NOT_FOUND) { r.delete(".UniversalFiles") }
        expect(StorageException.Kind.NOT_FOUND) { r.delete(".UniversalFiles/Trash/secret") }
        expect(StorageException.Kind.NOT_FOUND) { send(r, ".UniversalFiles", "n.txt", ByteArray(1)) }
        expect(StorageException.Kind.INVALID) { r.createDirectory("", ".UniversalFiles") }
        write("a.txt", ByteArray(1))
        expect(StorageException.Kind.INVALID) { r.rename("a.txt", ".UniversalFiles") }
        expect(StorageException.Kind.INVALID) { send(r, "", ".UniversalFiles", ByteArray(1)) }
        assertEquals("s", File(root, ".UniversalFiles/Trash/secret").readText())
    }

    @Test fun theWholeStorageCannotBeRenamedMovedOrDeleted() {
        allowed = true
        val r = remote()
        write("a/b.txt", ByteArray(1))
        expect(StorageException.Kind.INVALID) { r.delete("") }
        expect(StorageException.Kind.INVALID) { r.rename("", "x") }
        expect(StorageException.Kind.INVALID) { r.move("", "a") }
        expect(StorageException.Kind.INVALID) { r.createDirectory("a/b.txt", "inside-a-file") }
        assertTrue(File(root, "a/b.txt").exists())
    }

    @Test fun aFolderCannotBeMovedIntoItself() {
        allowed = true
        val r = remote()
        write("p/q/r.txt", ByteArray(1))
        val e = try { r.move("p", "p/q"); null } catch (e: StorageException) { e }
        assertNotNull("moving a folder into its own subfolder must fail", e)
        assertTrue(File(root, "p/q/r.txt").exists())
    }

    // ---- Older devices and a phone with several storages ------------------------------------------------------

    @Test fun anOlderDeviceStaysReadOnlyWithAnHonestMessage() {
        val old = object : RequestHandler {
            val inner = FileRequestHandler(ProviderHostFiles(provider), { true })
            override fun handles(type: Int) = type in Rpc.LIST..Rpc.THUMB_R || type == Rpc.PING
            override fun handle(request: Frame, peer: PeerIdentity): Frame {
                val answer = inner.handle(request, peer)
                // An older host never sent the fields that came with 3.7.
                return Frame(answer.type, answer.id, answer.fields - "write" - "top", answer.body)
            }
        }
        val h2 = LanHost(hostKey, trust, { "Old phone" }, { listOf(old) }, { null }, { }, { true })
        val p2 = h2.start(0, java.net.InetAddress.getLoopbackAddress())
        try {
            val c = LanClient.connect(listOf(Endpoint("127.0.0.1", p2)), guestKey, hostDevice).also { clients += it }
            val r = RemoteDeviceProvider(hostDevice, ChangeState.YES, { }, { c })
            write("f.txt", ByteArray(2))
            r.listChildren("")
            assertEquals(ChangeState.NO, r.changeState)
            assertEquals(Capabilities.READ_ONLY, r.getItem("")!!.capabilities)
            val e = expect(StorageException.Kind.UNSUPPORTED) { r.createDirectory("", "x") }
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("too old"))
            expect(StorageException.Kind.UNSUPPORTED) { r.delete("f.txt") }
            assertTrue(File(root, "f.txt").exists())
        } finally { h2.stop() }
    }

    @Test fun aPhoneWithTwoStoragesListsThemAsReadOnlyAndChangesGoToTheRightOne() {
        val sd = tmp.newFolder("sd")
        val sdProvider = LocalStorageProvider("vol:SD", "SD card", LocationKind.REMOVABLE, sd)
        val files = VolumesHostFiles { listOf(HostMount("phone", "Internal storage", ProviderHostFiles(provider)), HostMount("vol-SD", "SD card", ProviderHostFiles(sdProvider))) }
        val h2 = LanHost(hostKey, trust, { "Two" }, { listOf(FileRequestHandler(files, { true }, { }, UploadBook())) }, { null }, { }, { true })
        val p2 = h2.start(0, java.net.InetAddress.getLoopbackAddress())
        try {
            val c = LanClient.connect(listOf(Endpoint("127.0.0.1", p2)), guestKey, hostDevice).also { clients += it }
            val r = RemoteDeviceProvider(hostDevice, { c })
            val top = r.listChildren("")
            assertEquals(setOf("phone", "vol-SD"), top.map { it.itemId }.toSet())
            // The storages themselves can't be changed, and nothing can be made beside them.
            assertFalse(r.getItem("")!!.capabilities.has(Capability.CREATE))
            for (t in top) { assertTrue(t.capabilities.has(Capability.CREATE)); assertFalse(t.capabilities.has(Capability.DELETE)); assertFalse(t.capabilities.has(Capability.RENAME)) }
            expect(StorageException.Kind.INVALID) { r.createDirectory("", "x") }
            expect(StorageException.Kind.INVALID) { r.delete("phone") }
            expect(StorageException.Kind.INVALID) { r.rename("vol-SD", "x") }
            assertEquals("vol-SD/Photos", r.createDirectory("vol-SD", "Photos").itemId)
            assertTrue(File(sd, "Photos").isDirectory); assertFalse(File(root, "Photos").exists())
            send(r, "vol-SD/Photos", "p.jpg", ByteArray(9))
            assertEquals(9L, File(sd, "Photos/p.jpg").length())
            // Between two storages a move is not one step: the caller is told so and copies instead.
            expect(StorageException.Kind.UNSUPPORTED) { r.move("vol-SD/Photos/p.jpg", "phone") }
            assertTrue(File(sd, "Photos/p.jpg").exists())
        } finally { h2.stop() }
    }

    // ---- Through the real copy and move code -----------------------------------------------------------------

    @Test fun copyingFromThisPhoneToAnotherDeviceAndBackKeepsEveryByte() {
        allowed = true
        val r = remote()
        val mine = tmp.newFolder("mine")
        val local = LocalStorageProvider("mine", "Mine", LocationKind.PHONE, mine)
        val big = ByteArray(700_000) { (it * 13).toByte() }
        File(mine, "set/one.bin").also { it.parentFile!!.mkdirs(); it.writeBytes(big) }
        File(mine, "set/two.txt").writeText("two")
        val src = local.getItem(File(mine, "set").path)!!
        r.listChildren("")
        val made = FileOps.copy(local, src, r, "", ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertEquals("set", made.name)
        assertArrayEquals(big, File(root, "set/one.bin").readBytes())
        assertEquals("two", File(root, "set/two.txt").readText())
        // Again: the name is taken, so both are kept.
        val second = FileOps.copy(local, src, r, "", ConflictPolicy.KEEP_BOTH, CancelToken())!!
        assertTrue(second.name != "set" && File(root, second.name).isDirectory)
        // Moving off the other device copies, then removes it there (to its bin).
        val remoteItem = r.getItem("set/two.txt")!!
        val dest = tmp.newFolder("dest")
        val destProvider = LocalStorageProvider("dest", "Dest", LocationKind.PHONE, dest)
        FileOps.move(r, remoteItem, destProvider, dest.path, ConflictPolicy.KEEP_BOTH, CancelToken())
        assertEquals("two", File(dest, "two.txt").readText())
        assertFalse(File(root, "set/two.txt").exists())
        assertEquals(1, TrashStore(root).list().size)
        // A refusal in the middle of a copy reports what really happened, not "I/O error".
        allowed = false
        val e = expect(StorageException.Kind.DENIED) { FileOps.copy(local, local.getItem(File(mine, "set/two.txt").path)!!, r, "", ConflictPolicy.KEEP_BOTH, CancelToken()) }
        assertTrue(e.message.orEmpty().contains("doesn't allow"))
    }

    // ---- What a device remembers -----------------------------------------------------------------------------

    @Test fun theAllowanceSurvivesSavingAndAnOlderSavedDeviceMayNotChange() {
        val d = TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Tab", guestKey.publicKey, 5L, commonStorage = false, mayChange = true)
        val back = TrustCodec.decode(TrustCodec.encode(listOf(d)))
        assertEquals(listOf(d), back); assertTrue(back[0].mayChange)
        val oldLine = TrustCodec.encode(listOf(d.copy(mayChange = false))).split('\t').take(5).joinToString("\t")
        assertFalse(TrustCodec.decode(oldLine)[0].mayChange)
        assertFalse(TrustedDevice("x", "n", ByteArray(0), 1).mayChange)
    }

    @Test fun aHostThatCannotChangeAnythingAnswersUnsupportedAndNeverAsks() {
        val readOnly = object : HostFiles {
            override fun list(path: String) = emptyList<RemoteEntry>()
            override fun stat(path: String) = RemoteEntry("", true, -1, 0, false, "")
            override fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override fun space(path: String) = -1L to -1L
            override fun search(path: String, query: String, limit: Int) = emptyList<RemoteEntry>()
        }
        var askedHere = 0
        val h = FileRequestHandler(readOnly, { true }, { askedHere++ })
        val peer = PeerIdentity(guestKey.publicKey)
        for (type in listOf(Rpc.MKDIR, Rpc.RENAME, Rpc.MOVE, Rpc.DELETE, Rpc.PUT)) {
            val e = try { h.handle(Frame(type, fields = mapOf("id" to "a", "path" to "", "name" to "n", "to" to "")), peer); null } catch (e: StorageException) { e }
            assertEquals(StorageException.Kind.UNSUPPORTED, e?.kind)
        }
        assertEquals(0, askedHere)
        assertNull(h.handle(Frame(Rpc.LIST, fields = mapOf("path" to "")), peer).fields["write"])
    }
}
