package com.personalserver.app.device

import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageException
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

/** The host on one side (a real folder, a real LanHost on loopback), the client on the other, speaking the real protocol. */
class RemoteFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hostKey = SoftwareSigner.generate()
    private val guestKey = SoftwareSigner.generate()
    private lateinit var root: File
    private lateinit var provider: LocalStorageProvider
    private lateinit var trust: MemoryTrustStore
    private lateinit var host: LanHost
    private var sharing = true
    private var port = 0
    private var offer: PairingOffer? = null
    private val clients = mutableListOf<RpcClient>()

    @Before fun setUp() {
        root = tmp.newFolder("phone")
        provider = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root)
        trust = MemoryTrustStore()
        host = LanHost(hostKey, trust, { "Host phone" }, { listOf(FileRequestHandler(ProviderHostFiles(provider))) }, { offer }, { }, { sharing })
        port = host.start(0, java.net.InetAddress.getLoopbackAddress())
        trust.put(TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Guest", guestKey.publicKey, 1))
    }

    @After fun tearDown() { clients.forEach { it.close() }; host.stop() }

    private val hostDevice get() = TrustedDevice(Crypto.deviceId(hostKey.publicKey), "Host phone", hostKey.publicKey, 1)

    private fun connect(signer: Signer = guestKey): RpcClient =
        LanClient.connect(listOf(Endpoint("127.0.0.1", port)), signer, hostDevice).also { clients += it }

    private fun remote(client: RpcClient = connect()) = RemoteDeviceProvider(hostDevice, { client })

    private fun write(rel: String, bytes: ByteArray): File { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeBytes(bytes); return f }

    private fun expect(kind: StorageException.Kind, block: () -> Unit) {
        try { block(); fail("expected $kind") } catch (e: StorageException) { assertEquals(kind, e.kind) }
    }

    @Test fun aPairedDeviceBrowsesAndReadsFiles() {
        write("Download/a.txt", "hello".toByteArray()); write("Download/sub/b.bin", ByteArray(10) { it.toByte() })
        val r = remote()
        val top = r.listChildren("").map { it.name }
        assertEquals(listOf("Download"), top)
        val dl = r.listChildren("Download").sortedBy { it.name }
        assertEquals(listOf("a.txt", "sub"), dl.map { it.name })
        assertTrue(dl[1].isDirectory); assertEquals(5L, dl[0].size); assertTrue(dl[0].isVirtual)
        assertEquals("hello", r.openRead("Download/a.txt").readBytes().toString(Charsets.UTF_8))
        assertEquals("Download/a.txt", r.getItem("Download/a.txt")!!.itemId)
        assertNull(r.getItem("nope.txt"))
        assertEquals(listOf("", "Download", "Download/sub"), r.pathChain("Download/sub").map { it.itemId })
    }

    @Test fun largeFilesStreamInChunksAndRangesAreExact() {
        val data = ByteArray(1_300_000) { (it * 7).toByte() }
        write("big.bin", data)
        val r = remote()
        assertArrayEquals(data, r.openRead("big.bin").readBytes())
        assertArrayEquals(data.copyOfRange(300_000, 300_050), r.openRange("big.bin", 300_000, 50).readBytes())
        assertArrayEquals(data.copyOfRange(262_000, 262_400), r.openRange("big.bin", 262_000, 400).readBytes()) // crosses a chunk edge
        assertEquals(0, r.openRange("big.bin", data.size.toLong(), 10).readBytes().size)
        val s = r.openRead("big.bin"); s.skip(1_000_000); assertEquals(data[1_000_000], s.read().toByte())
    }

    @Test fun pagingReturnsEveryEntryOfABigFolder() {
        repeat(3300) { write("many/f$it.txt", ByteArray(0)) }
        val names = remote().listChildren("many").map { it.name }
        assertEquals(3300, names.size); assertEquals(3300, names.toSet().size)
    }

    @Test fun pathTricksAndInternalFoldersAreNotReachable() {
        write("secret/x", "x".toByteArray()); write(".UniversalFiles/Trash/a", "t".toByteArray()); write("ok.txt", "ok".toByteArray())
        val r = remote()
        for (bad in listOf("../etc", "a/../../x", "..", "/../x", "a\\b", "x\u0000y")) expect(StorageException.Kind.INVALID) { r.listChildren(bad) }
        expect(StorageException.Kind.NOT_FOUND) { r.listChildren(".UniversalFiles") }
        expect(StorageException.Kind.NOT_FOUND) { r.openRead(".UniversalFiles/Trash/a").readBytes() }
        assertFalse(r.listChildren("").any { it.name == ".UniversalFiles" })
        expect(StorageException.Kind.NOT_FOUND) { r.openRead("missing").readBytes() }
        expect(StorageException.Kind.INVALID) { r.openRead("secret").readBytes() }
    }

    @Test fun aDeviceIsReadOnlyUntilItsOwnerAllowsChanges() {
        val r = remote()
        // Nothing is known before the first listing, so only reading is offered.
        assertFalse(r.getItem("")!!.capabilities.has(com.personalserver.app.storage.Capability.WRITE))
        r.listChildren("")
        // This host can be changed, but its owner has not allowed it for this device: changes are offered (they ask the owner) and refused.
        assertEquals(ChangeState.ASK, r.changeState)
        expect(StorageException.Kind.DENIED) { r.createDirectory("", "x") }
        expect(StorageException.Kind.DENIED) { r.delete("a") }
        expect(StorageException.Kind.DENIED) { r.rename("a", "b") }
        val session = r.openWrite("", "a")
        session.stream.write(1)
        expect(StorageException.Kind.DENIED) { session.commit() }
        assertFalse(File(root, "x").exists()); assertFalse(File(root, "a").exists())
    }

    @Test fun searchAndSpaceWork() {
        write("docs/report.pdf", ByteArray(3)); write("docs/deep/report-2.pdf", ByteArray(3)); write("other.txt", ByteArray(3))
        val r = remote()
        assertEquals(setOf("report.pdf", "report-2.pdf"), r.search("", "report", 50, com.personalserver.app.storage.CancelToken()).map { it.name }.toSet())
        val info = r.info()!!
        assertTrue(info.total > 0 && info.free >= 0)
    }

    @Test fun anUnpairedDeviceIsRefused() {
        val stranger = SoftwareSigner.generate()
        try { connect(stranger); fail() } catch (e: ChannelException) { assertTrue(e.message.orEmpty().isNotEmpty()) }
    }

    @Test fun turningSharingOffRefusesEveryone() {
        sharing = false
        try { connect(); fail() } catch (_: ChannelException) { }
        sharing = true
        connect()
    }

    @Test fun removingADeviceEndsItsAccessAtOnce() {
        val client = connect()
        remote(client).listChildren("")
        trust.remove(Crypto.deviceId(guestKey.publicKey)); host.disconnect(Crypto.deviceId(guestKey.publicKey))
        expect(StorageException.Kind.OFFLINE) { remote(client).listChildren("") }
        try { connect(); fail() } catch (_: ChannelException) { }
    }

    @Test fun aHostThatIsNotTheExpectedDeviceIsRefused() {
        val impostor = TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Wrong", guestKey.publicKey, 1)
        try { LanClient.connect(listOf(Endpoint("127.0.0.1", port)), guestKey, impostor); fail() } catch (_: ChannelException) { }
    }

    @Test fun callsToAGoneHostFailAsOfflineNotAsCrashes() {
        val client = connect()
        host.stop()
        Thread.sleep(200)
        expect(StorageException.Kind.OFFLINE) { remote(client).listChildren("") }
    }

    @Test fun pairingOverTheRealHostAddsTheScannerToTheTrustStore() {
        val newcomer = SoftwareSigner.generate()
        offer = Pairing.newOffer()
        val link = PairingLink("Host phone", PairingLink.fingerprintOf(hostDevice.deviceId), offer!!.code, offer!!.expiresAt, listOf(Endpoint("127.0.0.1", port)))
        val device = LanClient.pair(link, emptyList(), newcomer, "Newcomer")
        assertEquals(hostDevice.deviceId, device.deviceId)
        assertEquals("Newcomer", trust.get(Crypto.deviceId(newcomer.publicKey))?.name)
        // and the newcomer can now open a session
        val client = LanClient.connect(listOf(Endpoint("127.0.0.1", port)), newcomer, device).also { clients += it }
        remote(client).listChildren("")
    }

    @Test fun manyReadsAtOnceAllGetTheirOwnAnswers() {
        val data = ByteArray(600_000) { (it % 251).toByte() }
        write("f.bin", data)
        val r = remote()
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val threads = (0 until 12).map { n ->
            Thread {
                try {
                    val off = n * 40_000L
                    if (!r.openRange("f.bin", off, 30_000).readBytes().contentEquals(data.copyOfRange(off.toInt(), off.toInt() + 30_000))) failures.incrementAndGet()
                } catch (_: Exception) { failures.incrementAndGet() }
            }.apply { start() }
        }
        threads.forEach { it.join(20_000) }
        assertEquals(0, failures.get())
    }
}
