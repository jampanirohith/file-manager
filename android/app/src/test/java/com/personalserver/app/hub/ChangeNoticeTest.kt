package com.personalserver.app.hub

import com.personalserver.app.commonstorage.CommonEngine
import com.personalserver.app.commonstorage.CommonStorageProvider
import com.personalserver.app.commonstorage.CsHandler
import com.personalserver.app.commonstorage.MemoryMetaStore
import com.personalserver.app.device.Crypto
import com.personalserver.app.device.Frame
import com.personalserver.app.device.MemoryTrustStore
import com.personalserver.app.device.PairingLink
import com.personalserver.app.device.PeerIdentity
import com.personalserver.app.device.SoftwareSigner
import com.personalserver.app.device.TrustedDevice
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.MapKeyValueStore
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** A device that changed Common Storage tells the others once; only they sync, and only with it. No timer. */
class ChangeNoticeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val net = FakeNet()
    private val clock = AtomicLong(1_700_000_000_000L)
    private val phones = mutableListOf<Phone>()

    inner class Phone(val name: String) {
        val signer = SoftwareSigner.generate()
        val id = Crypto.deviceId(signer.publicKey)
        val root: File = tmp.newFolder("phone-$name")
        val registry = StorageRegistry()
        val phone = LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root)
        val notices = CopyOnWriteArrayList<Pair<String, String>>()
        val hub = DeviceHub(
            signer, MemoryTrustStore(), MapKeyValueStore(), FakeDirectory(net), registry, { phone },
            { trust ->
                val engine = CommonEngine(File(root, ".PersonalServer/CommonStorage"), null, id, name, MemoryMetaStore(), { clock.get() }, { Long.MAX_VALUE / 4 }, lowSpaceReserve = 1000, settleMs = 0)
                CommonStorage(engine, CommonStorageProvider(engine, { trust.all().filter { it.commonStorage }.map { it.deviceId }.toSet() }), CsHandler(engine, trust))
            },
            name, { clock.get() }
        )
        init { phones += this; hub.onNotice = { from, kind -> notices += from to kind }; hub.start() }
        fun replica(rel: String) = File(root, ".PersonalServer/CommonStorage/$rel")
    }

    @After fun tearDown() { phones.forEach { it.hub.shutdown() } }

    private fun pairUp(a: Phone, b: Phone) {
        val s = a.hub.beginPairing()
        b.hub.pair(PairingLink.parseQr(s.qrText)!!, true)
        a.hub.endPairing()
    }

    private fun join(vararg ps: Phone) { ps.forEach { it.hub.commonEnabled = true; it.hub.setAppVisible(true) } }

    private fun eventually(what: String, check: () -> Boolean) { val end = System.currentTimeMillis() + 3000; while (!check() && System.currentTimeMillis() < end) Thread.sleep(20); assertTrue(what, check()) }

    @Test fun aNoticeReachesTheOtherDeviceAndNamesTheSenderAndTheKind() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); join(a, b)
        val told = a.hub.announceCommonChange()
        assertEquals(listOf(b.id), told.told); assertTrue(told.notUnderstood.isEmpty() && told.unreachable.isEmpty())
        eventually("B heard it") { b.notices.isNotEmpty() }
        assertEquals(a.id to Notice.KIND_COMMON, b.notices.single())
    }

    @Test fun aNoticeAloneSyncsNothingTheReceiverDecidesWhatToDo() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); join(a, b)
        File(a.replica("Docs/n.txt").parentFile!!.apply { mkdirs() }, "n.txt").writeText("from A"); clock.addAndGet(5_000)
        a.hub.announceCommonChange()
        eventually("B heard it") { b.notices.isNotEmpty() }
        assertFalse("hearing the notice copies nothing by itself", b.replica("Docs/n.txt").exists())
        // The app answers a notice by syncing with the sender only: that is what pulls the file.
        val r = b.hub.syncNow(only = setOf(a.id))
        assertEquals(1, r.reached)
        assertEquals("from A", b.replica("Docs/n.txt").readText())
    }

    @Test fun syncingWithOneDeviceLeavesTheOthersAlone() {
        val a = Phone("A"); val b = Phone("B"); val c = Phone("C"); pairUp(a, b); pairUp(a, c); join(a, b, c)
        assertEquals(1, a.hub.syncNow(only = setOf(b.id)).results.size)
        assertEquals(2, a.hub.syncNow().results.size)
        assertEquals(0, a.hub.syncNow(only = setOf("someone-else")).results.size)
    }

    @Test fun aDeviceNotInCommonStorageCannotSendOrReceiveACommonStorageNotice() {
        val trust = MemoryTrustStore()
        val signer = SoftwareSigner.generate(); val peer = PeerIdentity(signer.publicKey)
        val got = CopyOnWriteArrayList<String>()
        val handler = NoticeHandler(trust) { _, kind -> got += kind }
        try { handler.handle(Frame(Notice.CHANGED, fields = mapOf(Notice.FIELD_KIND to Notice.KIND_COMMON)), peer); fail("an unpaired device is refused") }
        catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        trust.put(TrustedDevice(peer.deviceId, "Other", signer.publicKey, 1L, commonStorage = false))
        try { handler.handle(Frame(Notice.CHANGED, fields = mapOf(Notice.FIELD_KIND to Notice.KIND_COMMON)), peer); fail("not part of Common Storage") }
        catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
        assertEquals("a files notice only says offline copies may be old, so any paired device may send it", Notice.CHANGED_R, handler.handle(Frame(Notice.CHANGED, fields = mapOf(Notice.FIELD_KIND to Notice.KIND_FILES)), peer).type)
        try { handler.handle(Frame(Notice.CHANGED, fields = mapOf(Notice.FIELD_KIND to "nonsense")), peer); fail("unknown kind") }
        catch (e: StorageException) { assertEquals(StorageException.Kind.INVALID, e.kind) }
        assertEquals(listOf(Notice.KIND_FILES), got)
    }

    @Test fun aDeviceThatIsAwayIsReportedNotWaitedForForLong() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); join(a, b)
        b.hub.shutdown(); net.table.remove(b.id)
        val started = System.currentTimeMillis()
        val told = a.hub.announceCommonChange(timeoutMs = 4_000)
        assertEquals(listOf(b.id), told.unreachable); assertTrue(told.told.isEmpty())
        assertTrue("an unreachable device does not hold things up", System.currentTimeMillis() - started < 6_000)
    }

    @Test fun syncModeDecidesWhetherThePhoneKeepsListeningInTheBackground() {
        val a = Phone("A"); val b = Phone("B"); pairUp(a, b); join(a, b)
        assertTrue(a.hub.keepsSyncing); assertTrue(a.hub.backgroundWanted)
        a.hub.syncAllTheTime = false
        assertFalse("only when I open a device: nothing runs in the background", a.hub.keepsSyncing)
        assertFalse(a.hub.backgroundWanted)
        a.hub.setAppVisible(false)
        assertFalse("and nothing listens when the app is closed", a.hub.isHosting)
        a.hub.setAppVisible(true); assertTrue("but it listens while the app is open, so notices are heard", a.hub.isHosting)
        assertEquals(SyncMode.ALWAYS, SyncMode.parse(null)); assertEquals(SyncMode.ON_OPEN, SyncMode.parse("ON_OPEN")); assertEquals(SyncMode.ALWAYS, SyncMode.parse("junk"))
    }

    @Test fun nothingInTheAppChecksOnATimerAnyMore() {
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
        val src = File(dir, "src/main/java/com/personalserver/app")
        val services = File(src, "fm/AppServices.kt").readText()
        assertFalse(services.contains("scheduleWithFixedDelay") || services.contains("scheduleAtFixedRate"))
        assertTrue(File(src, "hub/SyncWorker.kt").readText().contains("keepsSyncing"))
    }
}
