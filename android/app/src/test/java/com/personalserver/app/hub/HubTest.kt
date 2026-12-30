package com.personalserver.app.hub

import com.personalserver.app.commonstorage.CommonEngine
import com.personalserver.app.commonstorage.CommonStorageProvider
import com.personalserver.app.commonstorage.CsHandler
import com.personalserver.app.commonstorage.MemoryMetaStore
import com.personalserver.app.device.ChannelException
import com.personalserver.app.device.Crypto
import com.personalserver.app.device.Endpoint
import com.personalserver.app.device.LinkState
import com.personalserver.app.device.MemoryTrustStore
import com.personalserver.app.device.PairingLink
import com.personalserver.app.device.RemoteDeviceProvider
import com.personalserver.app.device.SoftwareSigner
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.MapKeyValueStore
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageRegistry
import org.junit.After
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The "network" the test phones find each other on: advertised ports by device id. */
class FakeNet { val table = ConcurrentHashMap<String, Endpoint>() }

class FakeDirectory(private val net: FakeNet) : EndpointDirectory {
    private var advertised: String? = null
    val remembered = ConcurrentHashMap<String, List<Endpoint>>()
    var advertising = false
    override fun lookup(deviceId: String): List<Endpoint> = listOfNotNull(net.table[deviceId])
    override fun remember(deviceId: String, endpoints: List<Endpoint>) { remembered[deviceId] = endpoints }
    override fun forget(deviceId: String) { remembered.remove(deviceId) }
    override fun findByFingerprint(fingerprint: String, waitMs: Long): List<Endpoint> =
        net.table.filterKeys { PairingLink.fingerprintOf(it).startsWith(fingerprint) }.values.toList()
    override fun advertise(deviceId: String, port: Int) { advertised = deviceId; advertising = true; net.table[deviceId] = Endpoint("127.0.0.1", port) }
    override fun stopAdvertising() { advertised?.let { net.table.remove(it) }; advertising = false }
    override fun localEndpoints(port: Int) = listOf(Endpoint("127.0.0.1", port))
}

class HubTest {
    @get:Rule val tmp = TemporaryFolder()
    private val net = FakeNet()
    private val clock = AtomicLong(1_700_000_000_000L)
    private val phones = mutableListOf<Phone>()

    inner class Phone(val name: String) {
        val signer = SoftwareSigner.generate()
        val id = Crypto.deviceId(signer.publicKey)
        val root: File = tmp.newFolder("phone-$name")
        val registry = StorageRegistry()
        val dir = FakeDirectory(net)
        val prefs = MapKeyValueStore()
        val phone = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root)
        val hub = DeviceHub(
            signer, MemoryTrustStore(), prefs, dir, registry, { phone },
            { trust ->
                val engine = CommonEngine(File(root, ".UniversalFiles/CommonStorage"), null, id, name, MemoryMetaStore(), { clock.get() }, { Long.MAX_VALUE / 4 }, lowSpaceReserve = 1000, settleMs = 0)
                CommonStorage(engine, CommonStorageProvider(engine, { trust.all().filter { it.commonStorage }.map { it.deviceId }.toSet() }), CsHandler(engine, trust))
            },
            name, { clock.get() }
        )
        init { phones += this; hub.start() }
        fun write(rel: String, text: String) { val f = File(root, rel); f.parentFile!!.mkdirs(); f.writeText(text) }
        fun replica(rel: String) = File(root, ".UniversalFiles/CommonStorage/$rel")
        fun provider(of: Phone) = registry.get(RemoteDeviceProvider.idFor(of.id)) as RemoteDeviceProvider
    }

    @After fun tearDown() { phones.forEach { it.hub.shutdown() } }

    private fun pairUp(shower: Phone, scanner: Phone, join: Boolean = true) {
        val s = shower.hub.beginPairing()
        val link = PairingLink.parseQr(s.qrText)!!
        scanner.hub.pair(link, join)
        shower.hub.endPairing()
    }

    /** The host side learns of a new device a moment after the scanner is told it worked. */
    private fun eventually(what: String, check: () -> Boolean) { val end = System.currentTimeMillis() + 3000; while (!check() && System.currentTimeMillis() < end) Thread.sleep(20); assertTrue(what, check()) }

    private fun expectOffline(block: () -> Unit) { try { block(); fail("expected OFFLINE") } catch (e: StorageException) { assertEquals(StorageException.Kind.OFFLINE, e.kind) } }

    // ---- Hosting -------------------------------------------------------------------------------------------

    @Test fun nothingListensUntilSomethingNeedsIt() {
        val a = Phone("A")
        assertFalse(a.hub.isHosting); assertFalse(a.dir.advertising)
        a.hub.setAppVisible(true); assertFalse("a visible app alone needs no listener", a.hub.isHosting)
        val s = a.hub.beginPairing(); assertTrue(a.hub.isHosting); assertTrue(a.dir.advertising)
        assertTrue(s.qrText.startsWith("UF1;")); assertEquals(1, s.link.endpoints.size)
        a.hub.endPairing(); assertFalse(a.hub.isHosting); assertFalse(a.dir.advertising)
        a.hub.available = true; assertTrue(a.hub.isHosting)
        a.hub.setAppVisible(false); assertTrue("available devices keep listening", a.hub.isHosting)
        a.hub.available = false; assertFalse(a.hub.isHosting)
    }

    // ---- Pairing and browsing ------------------------------------------------------------------------------

    @Test fun pairingRegistersEachPhoneForTheOther() {
        val a = Phone("Aphone"); val b = Phone("Bphone")
        pairUp(a, b)
        assertEquals(listOf("Aphone"), b.hub.devices().map { it.name }); assertEquals(listOf("Bphone"), a.hub.devices().map { it.name })
        assertNotNull(b.registry.get(RemoteDeviceProvider.idFor(a.id)))
        eventually("the showing phone lists the new device") { a.registry.get(RemoteDeviceProvider.idFor(b.id)) != null }
    }

    @Test fun aPairedPhoneCanBrowseOnlyWhileTheOtherIsAvailable() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        a.write("Download/report.txt", "hello")
        val remote = b.provider(a)
        expectOffline { remote.listChildren("") }                         // A is not sharing
        assertEquals(LinkState.UNREACHABLE, b.hub.linkState(a.id))
        a.hub.available = true
        assertEquals(listOf("Download"), remote.listChildren("").map { it.name })
        assertEquals("hello", remote.openRead("Download/report.txt").readBytes().toString(Charsets.UTF_8))
        assertEquals(LinkState.CONNECTED, b.hub.linkState(a.id))
        a.hub.available = false                                            // turning it off ends the open session too
        Thread.sleep(200)
        expectOffline { remote.listChildren("Download") }
    }

    @Test fun theRemoteListingNeverShowsTheAppsOwnFolder() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); a.hub.available = true
        a.write(".UniversalFiles/secret.bin", "x"); a.write("Pics/p.jpg", "x")
        assertEquals(listOf("Pics"), b.provider(a).listChildren("").map { it.name })
    }

    @Test fun typedCodePairingFindsThePhoneByItsFingerprint() {
        val a = Phone("A"); val b = Phone("B")
        val s = a.hub.beginPairing()
        val link = PairingLink.parseTyped(s.typedCode)!!
        assertTrue(link.endpoints.isEmpty())
        b.hub.pair(link)
        assertEquals(listOf(a.id), b.hub.devices().map { it.deviceId })
    }

    @Test fun aWrongOrExpiredCodeIsRefusedAndPairsNothing() {
        val a = Phone("A"); val b = Phone("B")
        val s = a.hub.beginPairing()
        val bad = PairingLink(s.link.name, s.link.fingerprint, ByteArray(16), s.link.expiresAt, s.link.endpoints)
        try { b.hub.pair(bad); fail() } catch (_: ChannelException) { }
        assertTrue(b.hub.devices().isEmpty()); assertTrue(a.hub.devices().isEmpty())
        clock.addAndGet(10 * 60_000)
        try { b.hub.pair(s.link); fail() } catch (_: ChannelException) { }
        assertTrue(a.hub.devices().isEmpty())
        assertNull(a.hub.pairingOpen)
    }

    @Test fun aCodeWorksOnceOnly() {
        val a = Phone("A"); val b = Phone("B"); val c = Phone("C")
        val s = a.hub.beginPairing()
        b.hub.pair(s.link)
        try { c.hub.pair(s.link); fail() } catch (_: ChannelException) { }
        assertEquals(listOf(b.id), a.hub.devices().map { it.deviceId })
    }

    @Test fun removingADeviceEndsItsAccessAndRemovesItsLocation() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); a.hub.available = true
        val remote = b.provider(a); remote.listChildren("")
        a.hub.remove(b.id)
        assertTrue(a.hub.devices().isEmpty()); assertNull(a.registry.get(RemoteDeviceProvider.idFor(b.id)))
        Thread.sleep(200)
        expectOffline { remote.listChildren("") }                          // A no longer accepts B
        b.hub.remove(a.id); assertNull(b.registry.get(RemoteDeviceProvider.idFor(a.id)))
    }

    @Test fun renamingKeepsTheTrustAndUpdatesTheLabel() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        b.hub.rename(a.id, "  Mum's phone\u0007 ")
        assertEquals("Mum's phone", b.hub.devices().single().name)
        assertEquals("Mum's phone", b.provider(a).label)
    }

    // ---- Common Storage through the hub --------------------------------------------------------------------

    private fun joinCommon(vararg ps: Phone) { ps.forEach { it.hub.commonEnabled = true; it.hub.setAppVisible(true) } }

    @Test fun commonStorageSyncsBetweenTwoHubsAndAppearsAsALocation() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        assertNull(a.registry.get("common")); joinCommon(a, b); assertNotNull(a.registry.get("common"))
        File(a.replica("Docs/notes.txt").parentFile!!.apply { mkdirs() }, "notes.txt").writeText("from A")
        clock.addAndGet(5_000)
        val r = a.hub.syncNow()
        assertEquals(1, r.reached); assertTrue(r.changed)
        assertEquals("from A", b.replica("Docs/notes.txt").readText())
        b.replica("Docs/notes.txt").writeText("edited on B"); clock.addAndGet(5_000)
        b.hub.syncNow()
        assertEquals("edited on B", a.replica("Docs/notes.txt").readText())
        assertNull("a never-synced path stays absent", a.replica("Docs/other.txt").takeIf { it.exists() })
    }

    @Test fun aDeviceThatChoseNotToShareRefusesAndDoesNotSync() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b, join = false)          // B (the scanner) answered "don't share Common Storage"
        joinCommon(a, b)
        a.replica("x.txt").also { it.parentFile!!.mkdirs() }.writeText("x"); clock.addAndGet(5_000)
        val fromA = a.hub.syncNow()
        assertEquals(1, fromA.results.size); assertNotNull("B refuses A", fromA.results.single().error)
        assertFalse(b.replica("x.txt").exists())
        assertEquals("B does not sync with a device it chose not to share with", 0, b.hub.syncNow().results.size)
        b.hub.setCommonStorage(a.id, true); clock.addAndGet(5_000)
        val again = a.hub.syncNow(); assertEquals(again.results.joinToString { it.error.orEmpty() }, 1, again.reached); assertTrue(b.replica("x.txt").exists())
    }

    @Test fun turningCommonStorageOffRemovesTheLocationAndStopsServingIt() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); joinCommon(a, b)
        a.hub.commonEnabled = false
        assertNull(a.registry.get("common"))
        val r = b.hub.syncNow()
        assertEquals(0, r.reached)
    }

    @Test fun anUnreachablePeerIsReportedNotThrown() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); joinCommon(a, b)
        b.hub.commonEnabled = false; b.hub.setAppVisible(false)            // B stops syncing and stops listening
        val r = a.hub.syncNow()
        assertEquals(0, r.reached); assertEquals(1, r.problems.size); assertTrue(r.problems[0].error!!.contains("B"))
    }

    @Test fun aDeviceThatKeepsCommonStorageInSyncKeepsListeningEvenWithTheAppClosed() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); joinCommon(a, b)
        b.hub.setAppVisible(false)
        assertTrue("sync needs the other device to be reachable at any time", b.hub.keepsSyncing)
        assertTrue(b.hub.isHosting); assertTrue(b.hub.backgroundWanted)
        a.replica("n.txt").also { it.parentFile!!.mkdirs() }.writeText("kept in step"); clock.addAndGet(5_000)
        val r = a.hub.syncNow()
        assertEquals(r.results.joinToString { it.error.orEmpty() }, 1, r.reached)
        assertEquals("kept in step", b.replica("n.txt").readText())
    }

    @Test fun withoutCommonStorageTheListenerStopsWhenTheAppCloses() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        b.hub.setAppVisible(true); assertTrue("a paired device can find this phone while the app is open", b.hub.isHosting)
        b.hub.setAppVisible(false); assertFalse(b.hub.isHosting); assertFalse(b.hub.backgroundWanted)
    }

    @Test fun withoutLocalNetworkAccessNothingListensEvenForSync() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); joinCommon(a, b)
        b.hub.networkAllowed = false; b.hub.setAppVisible(false)
        assertFalse(b.hub.isHosting)
        b.hub.networkAllowed = true; assertTrue(b.hub.isHosting)
    }

    @Test fun aPhoneThatIsNotSharingAsksItsOwnerWhenAPairedDeviceTriesToBrowse() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        a.write("Download/report.txt", "hello")
        a.hub.setAppVisible(true)                                          // A's app is open, so A listens
        val remote = b.provider(a)
        try { remote.listChildren(""); fail("A is not sharing yet") } catch (e: StorageException) {
            assertEquals(StorageException.Kind.DENIED, e.kind); assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("asking its owner"))
        }
        assertEquals("B", a.hub.pendingShareRequest?.name)
        // The owner taps Allow: the session B already has starts working, without B connecting again.
        a.hub.available = true
        assertNull(a.hub.pendingShareRequest)
        assertEquals(listOf("Download"), remote.listChildren("").map { it.name })
    }

    @Test fun theOwnerIsAskedAtMostOncePerFiveMinutes() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); a.hub.setAppVisible(true)
        val remote = b.provider(a)
        fun tryList() { try { remote.listChildren("") } catch (_: StorageException) { } }
        tryList(); assertNotNull(a.hub.pendingShareRequest)
        a.hub.declineShareRequest(); assertNull(a.hub.pendingShareRequest)
        tryList(); assertNull("declined a moment ago: not asked again", a.hub.pendingShareRequest)
        clock.addAndGet(ShareRequestTiming.ASK_AGAIN_MS + 1_000)
        tryList(); assertNotNull(a.hub.pendingShareRequest)
        clock.addAndGet(ShareRequestTiming.EXPIRES_MS + 1_000)
        assertNull("an unanswered request goes away", a.hub.pendingShareRequest)
    }

    @Test fun aPairedDeviceChangesFilesOnlyAfterTheOwnerAllowsIt() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        a.hub.available = true
        val remote = b.provider(a)
        remote.listChildren("")
        try { remote.createDirectory("", "New"); fail("changes are off until the owner allows them") } catch (e: StorageException) {
            assertEquals(StorageException.Kind.DENIED, e.kind); assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("doesn't allow"))
        }
        assertFalse(File(a.root, "New").exists())
        assertEquals("B", a.hub.pendingChangeRequest?.name)
        // The owner taps Allow: B's open session works at once.
        a.hub.setMayChange(b.id, true)
        assertNull(a.hub.pendingChangeRequest)
        assertTrue(a.hub.devices().first { it.deviceId == b.id }.mayChange)
        remote.createDirectory("", "New")
        assertTrue(File(a.root, "New").isDirectory)
        // And stops at once when switched off again.
        a.hub.setMayChange(b.id, false)
        try { remote.createDirectory("", "Again"); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        assertFalse(File(a.root, "Again").exists())
    }

    @Test fun aDeviceThatMayChangeCanDelete() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b)
        a.hub.available = true; a.hub.setMayChange(b.id, true)
        a.write("Download/report.txt", "x")
        val remote = b.provider(a)
        remote.listChildren("")
        remote.delete("Download/report.txt")
        // This test hub has no bin hook, so it is deleted for good; the real app passes one (see AppServices).
        assertFalse(File(a.root, "Download/report.txt").exists())
    }

    @Test fun theOwnerIsAskedToAllowChangesAtMostOncePerFiveMinutes() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); a.hub.available = true
        val remote = b.provider(a)
        fun tryChange() { try { remote.createDirectory("", "X${clock.get()}") } catch (_: StorageException) { } }
        tryChange(); assertNotNull(a.hub.pendingChangeRequest)
        a.hub.declineChangeRequest(); assertNull(a.hub.pendingChangeRequest)
        tryChange(); assertNull("declined a moment ago: not asked again", a.hub.pendingChangeRequest)
        clock.addAndGet(ShareRequestTiming.ASK_AGAIN_MS + 1_000)
        tryChange(); assertNotNull(a.hub.pendingChangeRequest)
        clock.addAndGet(ShareRequestTiming.EXPIRES_MS + 1_000)
        assertNull("an unanswered request goes away", a.hub.pendingChangeRequest)
    }

    @Test fun theAllowanceBelongsToOneDeviceAndIsForgottenWithIt() {
        val a = Phone("A"); val b = Phone("B"); val c = Phone("C")
        pairUp(a, b); pairUp(a, c)
        a.hub.available = true
        a.hub.setMayChange(b.id, true)
        assertTrue(a.hub.devices().first { it.deviceId == b.id }.mayChange)
        assertFalse(a.hub.devices().first { it.deviceId == c.id }.mayChange)
        val remoteC = c.provider(a)
        remoteC.listChildren("")
        try { remoteC.createDirectory("", "FromC"); fail() } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        a.hub.setCommonStorage(b.id, false)
        assertTrue("other settings do not reset it", a.hub.devices().first { it.deviceId == b.id }.mayChange)
        a.hub.rename(b.id, "Bee")
        assertTrue("renaming does not reset it", a.hub.devices().first { it.deviceId == b.id }.mayChange)
        a.hub.remove(b.id)
        assertNull(a.hub.devices().firstOrNull { it.deviceId == b.id })
    }

    @Test fun pairingTeachesTheShowingPhoneWhereTheScanningPhoneIs() {
        val a = Phone("A"); val b = Phone("B")
        pairUp(a, b)
        val learnt = a.dir.remembered[b.id]
        assertNotNull("the QR-showing phone could not find the scanner again", learnt)
        assertEquals("127.0.0.1", learnt!!.first().host); assertTrue(learnt.first().port > 0)
    }

    @Test fun twoSyncsAtOnceDoNotRunTogether() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); joinCommon(a, b)
        val big = ByteArray(3_000_000) { it.toByte() }
        a.replica("big.bin").also { it.parentFile!!.mkdirs() }.writeBytes(big); clock.addAndGet(5_000)
        val first = Thread { a.hub.syncNow() }.apply { start() }
        Thread.sleep(30)
        val second = a.hub.syncNow()
        first.join()
        assertTrue(second.skippedBecauseBusy || second.results.isNotEmpty())
        assertEquals(big.size.toLong(), b.replica("big.bin").length())
    }

    @Test fun hubSettingsSurviveARestart() {
        val a = Phone("A"); a.hub.deviceName = "Kitchen tablet"; a.hub.available = true; a.hub.commonEnabled = true
        val again = DeviceHub(a.signer, a.hub.trust, a.prefs, FakeDirectory(net), StorageRegistry(), { a.phone }, { null }, "fallback")
        assertEquals("Kitchen tablet", again.deviceName); assertTrue(again.available); assertTrue(again.commonEnabled)
        assertEquals(a.id, again.deviceId)
    }
}
