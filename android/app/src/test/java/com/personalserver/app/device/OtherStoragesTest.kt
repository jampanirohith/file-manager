package com.personalserver.app.device

import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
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

/**
 * Another phone shows every storage it has (internal storage and its SD card), not just the internal one, and can hand out small
 * previews of its pictures. The host is a real [LanHost] on loopback with two real folders; the client speaks the real protocol.
 */
class OtherStoragesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hostKey = SoftwareSigner.generate()
    private val guestKey = SoftwareSigner.generate()
    private lateinit var phoneRoot: File
    private lateinit var sdRoot: File
    private lateinit var host: LanHost
    private lateinit var trust: MemoryTrustStore
    private var port = 0
    private var sdInserted = true
    private val clients = mutableListOf<RpcClient>()
    private val thumbCalls = java.util.concurrent.atomic.AtomicInteger()

    private val sdKey = HostMount.keyFor("vol:ABCD-1234")

    @Before fun setUp() {
        phoneRoot = tmp.newFolder("phone")
        sdRoot = tmp.newFolder("sd")
        val phone = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, phoneRoot)
        val sd = LocalStorageProvider("vol:ABCD-1234", "SD card", LocationKind.REMOVABLE, sdRoot)
        val maker = ThumbMaker { file, px -> thumbCalls.incrementAndGet(); "T:${file.name}:$px".toByteArray() }
        val mounts = {
            listOfNotNull(
                HostMount("phone", "Internal storage", ProviderHostFiles(phone, thumbs = maker)),
                if (sdInserted) HostMount(sdKey, "SD card", ProviderHostFiles(sd, thumbs = maker)) else null
            )
        }
        trust = MemoryTrustStore()
        host = LanHost(hostKey, trust, { "Host phone" }, { listOf(FileRequestHandler(VolumesHostFiles(mounts))) }, { null }, { }, { true })
        port = host.start(0, java.net.InetAddress.getLoopbackAddress())
        trust.put(TrustedDevice(Crypto.deviceId(guestKey.publicKey), "Guest", guestKey.publicKey, 1))
    }

    @After fun tearDown() { clients.forEach { it.close() }; host.stop() }

    private val hostDevice get() = TrustedDevice(Crypto.deviceId(hostKey.publicKey), "Host phone", hostKey.publicKey, 1)
    private fun remote(): RemoteDeviceProvider {
        val client = LanClient.connect(listOf(Endpoint("127.0.0.1", port)), guestKey, hostDevice).also { clients += it }
        return RemoteDeviceProvider(hostDevice, { client })
    }

    private fun write(root: File, rel: String, bytes: ByteArray): File { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeBytes(bytes); return f }

    private fun expectOneOf(kinds: Set<StorageException.Kind>, block: () -> Unit) {
        try { block(); fail("expected one of $kinds") } catch (e: StorageException) { assertTrue("${e.kind}", e.kind in kinds) }
    }

    @Test fun theRootListsInternalStorageAndTheSdCard() {
        val top = remote().listChildren("")
        assertEquals(listOf("Internal storage", "SD card"), top.map { it.name })
        assertEquals(listOf("phone", sdKey), top.map { it.itemId })
        assertTrue(top.all { it.isDirectory })
    }

    @Test fun theSdCardCanBeBrowsedAndReadFromTheOtherDevice() {
        write(sdRoot, "DCIM/Camera/a.jpg", "pic".toByteArray()); write(sdRoot, "Movies/m.mp4", ByteArray(2_000_000) { it.toByte() })
        write(phoneRoot, "Download/d.txt", "internal".toByteArray())
        val r = remote()
        assertEquals(listOf("DCIM", "Movies"), r.listChildren(sdKey).map { it.name }.sorted())
        val cam = r.listChildren("$sdKey/DCIM/Camera")
        assertEquals(listOf("a.jpg"), cam.map { it.name })
        assertEquals("$sdKey/DCIM/Camera/a.jpg", cam[0].itemId)
        assertEquals("pic", r.openRead(cam[0].itemId).readBytes().toString(Charsets.UTF_8))
        val movie = ByteArray(2_000_000) { it.toByte() }
        assertArrayEquals(movie.copyOfRange(1_500_000, 1_500_100), r.openRange("$sdKey/Movies/m.mp4", 1_500_000, 100).readBytes())
        // the internal storage is still its own place
        assertEquals("internal", r.openRead("phone/Download/d.txt").readBytes().toString(Charsets.UTF_8))
        assertEquals(listOf("Download"), r.listChildren("phone").map { it.name })
    }

    @Test fun theBreadcrumbNamesTheStorageNotItsInternalKey() {
        write(sdRoot, "DCIM/x.jpg", ByteArray(1))
        val r = remote()
        val chain = r.pathChain("$sdKey/DCIM")
        assertEquals(listOf("", sdKey, "$sdKey/DCIM"), chain.map { it.itemId })
        assertEquals("SD card", chain[1].name)
        assertEquals("DCIM", chain[2].name)
    }

    @Test fun searchLooksInEveryStorageAndInOneStorage() {
        write(phoneRoot, "docs/holiday.txt", ByteArray(1)); write(sdRoot, "DCIM/holiday-2.jpg", ByteArray(1)); write(sdRoot, "other.bin", ByteArray(1))
        val r = remote()
        val all = r.search("", "holiday", 50, CancelToken()).map { it.itemId }.toSet()
        assertEquals(setOf("phone/docs/holiday.txt", "$sdKey/DCIM/holiday-2.jpg"), all)
        val onlySd = r.search(sdKey, "holiday", 50, CancelToken()).map { it.itemId }
        assertEquals(listOf("$sdKey/DCIM/holiday-2.jpg"), onlySd)
    }

    @Test fun anUnknownStorageOrAnEscapeAttemptIsRefusedWithoutLeakingAnything() {
        write(phoneRoot, "secret.txt", "s".toByteArray()); write(sdRoot, "ok.txt", "ok".toByteArray())
        val r = remote()
        val refused = setOf(StorageException.Kind.NOT_FOUND, StorageException.Kind.INVALID)
        expectOneOf(refused) { r.listChildren("nowhere") }
        expectOneOf(refused) { r.listChildren("$sdKey/../phone") }
        expectOneOf(refused) { r.openRead("$sdKey/../phone/secret.txt").readBytes() }
        expectOneOf(refused) { r.listChildren("../x") }
        expectOneOf(refused) { r.openRead(sdKey).readBytes() }   // a storage is a folder, not a file
    }

    @Test fun anSdCardTakenOutWhileConnectedStopsAnsweringAndPutsBack() {
        write(sdRoot, "ok.txt", "ok".toByteArray())
        val r = remote()
        assertEquals(2, r.listChildren("").size)
        sdInserted = false
        assertEquals(listOf("Internal storage"), r.listChildren("").map { it.name })
        expectOneOf(setOf(StorageException.Kind.NOT_FOUND)) { r.listChildren(sdKey) }
        sdInserted = true
        assertEquals(listOf("ok.txt"), r.listChildren(sdKey).map { it.name })
    }

    @Test fun theOtherDeviceIsNotChangedUntilItsOwnerAllowsIt() {
        val r = remote()
        expectOneOf(setOf(StorageException.Kind.DENIED)) { r.createDirectory(sdKey, "x") }
        expectOneOf(setOf(StorageException.Kind.DENIED)) { r.delete("$sdKey/ok.txt") }
        assertFalse(File(sdRoot, "x").exists())
    }

    // ---- Previews ---------------------------------------------------------------------------------------------

    @Test fun previewsComeFromTheStorageTheFileIsOn() {
        write(sdRoot, "DCIM/a.jpg", ByteArray(5)); write(phoneRoot, "Pictures/b.jpg", ByteArray(5))
        val r = remote()
        assertEquals("T:a.jpg:160", String(r.thumbnail("$sdKey/DCIM/a.jpg", 160)!!))
        assertEquals("T:b.jpg:320", String(r.thumbnail("phone/Pictures/b.jpg", 320)!!))
        assertEquals(2, thumbCalls.get())
    }

    @Test fun aFolderOrAMissingFileHasNoPreviewAndDoesNotBreakTheLoader() {
        write(sdRoot, "DCIM/a.jpg", ByteArray(5))
        val r = remote()
        assertNull(r.thumbnail("$sdKey/DCIM", 160))
        assertNull(r.thumbnail("$sdKey/DCIM/missing.jpg", 160))
        assertNull(r.thumbnail("", 160))
        assertNotNull(r.thumbnail("$sdKey/DCIM/a.jpg", 160))   // still works afterwards
    }

    @Test fun anOlderHostWithoutPreviewsIsRememberedNotAskedAgain() {
        // A plain (single-storage) host built without a preview maker answers every THUMB with "nothing", which the client treats as no preview.
        val provider = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, phoneRoot)
        write(phoneRoot, "a.jpg", ByteArray(3))
        val plain = LanHost(hostKey, trust, { "Old" }, { listOf(FileRequestHandler(ProviderHostFiles(provider))) }, { null }, { }, { true })
        val p2 = plain.start(0, java.net.InetAddress.getLoopbackAddress())
        try {
            val client = LanClient.connect(listOf(Endpoint("127.0.0.1", p2)), guestKey, hostDevice).also { clients += it }
            val r = RemoteDeviceProvider(hostDevice, { client })
            assertNull(r.thumbnail("a.jpg", 160))
            assertEquals(listOf("a.jpg"), r.listChildren("").map { it.name })   // the session is fine
        } finally { plain.stop() }
    }

    @Test fun hostFilesDefaultsKeepOlderImplementationsWorking() {
        val minimal = object : HostFiles {
            override fun list(path: String) = emptyList<RemoteEntry>()
            override fun stat(path: String) = RemoteEntry("", true, -1, 0, false, "")
            override fun read(path: String, offset: Long, length: Int) = ByteArray(0)
            override fun space(path: String) = -1L to -1L
            override fun search(path: String, query: String, limit: Int) = emptyList<RemoteEntry>()
        }
        assertNull(minimal.thumbnail("a", 160))
    }

    @Test fun volumeKeysAreSafePathSegments() {
        assertEquals("vol-ABCD-1234", HostMount.keyFor("vol:ABCD-1234"))
        assertEquals("phone", HostMount.keyFor("phone"))
        assertEquals("storage", HostMount.keyFor(""))
        assertFalse(HostMount.keyFor("a/b\\c").contains('/') || HostMount.keyFor("a/b\\c").contains('\\'))
    }
}
