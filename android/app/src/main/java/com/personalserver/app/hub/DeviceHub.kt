package com.personalserver.app.hub

import com.personalserver.app.commonstorage.CommonEngine
import com.personalserver.app.commonstorage.CommonStorageProvider
import com.personalserver.app.commonstorage.CommonSync
import com.personalserver.app.commonstorage.CsHandler
import com.personalserver.app.commonstorage.SyncReport
import com.personalserver.app.device.ChannelException
import com.personalserver.app.device.Crypto
import com.personalserver.app.device.Endpoint
import com.personalserver.app.device.ChangeState
import com.personalserver.app.device.FileRequestHandler
import com.personalserver.app.device.HostTrash
import com.personalserver.app.device.UploadBook
import com.personalserver.app.device.SharingOffHandler
import com.personalserver.app.device.LanClient
import com.personalserver.app.device.LanHost
import com.personalserver.app.device.LinkState
import com.personalserver.app.device.Pairing
import com.personalserver.app.device.PairingLink
import com.personalserver.app.device.PairingOffer
import com.personalserver.app.device.HostFiles
import com.personalserver.app.device.HostMount
import com.personalserver.app.device.ProviderHostFiles
import com.personalserver.app.device.ThumbMaker
import com.personalserver.app.device.VolumesHostFiles
import com.personalserver.app.device.RemoteDeviceProvider
import com.personalserver.app.device.RequestHandler
import com.personalserver.app.device.RpcClient
import com.personalserver.app.device.Signer
import com.personalserver.app.device.TrustStore
import com.personalserver.app.device.TrustedDevice
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.KeyValueStore
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.StorageRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock

/** Where other devices on the network can be found. The Android implementation uses NSD (mDNS); tests use a fixed table. */
interface EndpointDirectory {
    /** The addresses known for a paired device right now (found on the network, or remembered from last time). */
    fun lookup(deviceId: String): List<Endpoint>
    fun remember(deviceId: String, endpoints: List<Endpoint>)
    fun forget(deviceId: String)

    /** Finds a phone that is showing a pairing code, by the start of its fingerprint; waits up to [waitMs]. */
    fun findByFingerprint(fingerprint: String, waitMs: Long): List<Endpoint>

    fun advertise(deviceId: String, port: Int)
    fun stopAdvertising()

    /** This phone's own addresses on the local network, for the QR code. */
    fun localEndpoints(port: Int): List<Endpoint>
}

/** Common Storage as this device runs it: the replica, its location, and the host-side handler for peers that sync with us. */
class CommonStorage(val engine: CommonEngine, val provider: CommonStorageProvider, val handler: CsHandler)

/** What the pairing screen shows on the phone that offers a code. */
class PairingSession(val link: PairingLink, val offer: PairingOffer) {
    val qrText: String get() = link.toQrText()
    val typedCode: String get() = link.toTypedCode()
    val expiresAt: Long get() = offer.expiresAt
}

class DeviceSyncResult(val deviceName: String, val report: SyncReport?, val error: String?)
class SyncSummary(val results: List<DeviceSyncResult>, val skippedBecauseBusy: Boolean = false) {
    val changed: Boolean get() = results.any { it.report?.didAnything == true }
    val reached: Int get() = results.count { it.report != null }
    val problems: List<DeviceSyncResult> get() = results.filter { it.error != null || (it.report?.failed?.isNotEmpty() == true) }
}

/**
 * Everything about other devices in one place: who is paired, whether they can be reached, hosting for them, pairing, Common Storage
 * sync, and keeping the storage registry in step. It holds no Android types; the app supplies key storage, address discovery and the
 * Common Storage folder, and tests supply fakes, so the behaviour that matters is covered by plain unit tests over a real loopback.
 */
class DeviceHub(
    val signer: Signer,
    val trust: TrustStore,
    private val prefs: KeyValueStore,
    val directory: EndpointDirectory,
    private val registry: StorageRegistry,
    private val sharedFiles: () -> StorageProvider?,
    private val commonFactory: (TrustStore) -> CommonStorage?,
    private val defaultName: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val postToMain: (() -> Unit) -> Unit = { it() },
    /** Every storage of this phone that paired devices may browse (internal storage, SD card, USB). When empty, [sharedFiles] alone is shared. */
    private val sharedVolumes: () -> List<StorageProvider> = { emptyList() },
    /** Makes the small previews paired devices ask for. Null: this phone answers such a request with "no preview". */
    private val thumbMaker: ThumbMaker? = null,
    /** Where a file that a paired device removes goes on this phone (its Recently deleted). Null: it is removed for good. */
    private val hostTrash: HostTrash? = null
) {
    val deviceId: String = Crypto.deviceId(signer.publicKey)

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val states = ConcurrentHashMap<String, LinkState>()
    private val clients = ConcurrentHashMap<String, RpcClient>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val lastSync = ConcurrentHashMap<String, Long>()
    private val syncLock = ReentrantLock()
    /** Files that paired devices are sending to this phone right now; they live here (not in a request handler) so one file's pieces meet. */
    private val uploads = UploadBook()
    private val lifecycle = Any()

    @Volatile private var appVisible = false
    @Volatile private var pairing: PairingSession? = null
    @Volatile private var common: CommonStorage? = null
    private var host: LanHost? = null

    @Volatile var lastSummary: SyncSummary? = null
        private set
    @Volatile var lastSyncAt: Long = prefs.getString(K_LAST_SYNC, null)?.toLongOrNull() ?: 0L
        private set

    // ---- Settings -----------------------------------------------------------------------------------------

    var deviceName: String
        get() = Pairing.cleanName(prefs.getString(K_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName)
        set(v) { prefs.putString(K_NAME, Pairing.cleanName(v)); common?.engine?.selfName = deviceName; changed() }

    /** "Make this device available": paired devices may browse and copy from this phone, and Common Storage can sync in the background. */
    var available: Boolean
        get() = prefs.getBoolean(K_AVAILABLE, false)
        set(v) { prefs.putBoolean(K_AVAILABLE, v); if (!v) host?.disconnectAll() else pendingShare = null; updateHosting(); changed() }

    var commonEnabled: Boolean
        get() = prefs.getBoolean(K_COMMON, false)
        set(v) {
            prefs.putBoolean(K_COMMON, v)
            if (!v) host?.disconnectAll()
            attachCommon(); updateHosting(); changed()
        }

    val commonStorage: CommonStorage? get() = common

    /** Drops the in-memory Common Storage (after its files were removed on purpose), so turning it on again starts from nothing and sends no deletions. */
    fun forgetCommon() { common?.let { registry.unregister(it.provider.id) }; common = null; changed() }

    // ---- Observers ----------------------------------------------------------------------------------------

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() { postToMain { listeners.forEach { it() } } }

    // ---- Start and registry -------------------------------------------------------------------------------

    /** Registers the paired devices and Common Storage as locations. Call once at start and after anything that changes either. */
    fun start() { attachCommon(); syncProviders() }

    private fun attachCommon() {
        if (commonEnabled) {
            val c = common ?: commonFactory(trust)?.also { common = it }
            if (c != null) { c.engine.selfName = deviceName; registry.register(c.provider) }
        } else {
            common?.let { registry.unregister(it.provider.id) }
        }
    }

    private fun syncProviders() {
        val devices = trust.all()
        val wanted = devices.map { RemoteDeviceProvider.idFor(it.deviceId) }.toSet()
        registry.all().filter { it.id.startsWith(RemoteDeviceProvider.PREFIX) && it.id !in wanted }.forEach { registry.unregister(it.id) }
        for (d in devices) {
            val existing = registry.get(RemoteDeviceProvider.idFor(d.deviceId)) as? RemoteDeviceProvider
            if (existing == null || existing.device.name != d.name) {
                val key = K_WRITE + d.deviceId
                // What that device said last about changes is remembered, so the right buttons show before its next listing.
                registry.register(RemoteDeviceProvider(d, ChangeState.of(prefs.getString(key, null)), { prefs.putString(key, it.code); changed() }) { clientFor(d.deviceId) })
            }
        }
    }

    // ---- Hosting ------------------------------------------------------------------------------------------

    /** Tells the hub whether any screen of the app is showing; hosting for Common Storage only runs then (unless the device is "available"). */
    fun setAppVisible(visible: Boolean) { appVisible = visible; updateHosting() }

    val isHosting: Boolean get() = host?.isRunning == true

    /**
     * Listening is wanted while this device is available, a pairing code is showing, or the app is open and has paired devices. The last
     * case is what lets a paired device find this one and ask to browse it, so it works in both directions without the owner first
     * hunting for a switch; until the owner says yes, the paired device is only told that this one is not sharing.
     */
    private fun wantsHost(): Boolean = available || pairing != null || (networkAllowed && keepsSyncing) || (appVisible && trust.all().isNotEmpty())

    /** Set by the app: false while the local-network permission is missing, so nothing listens that nobody could reach. Always true in tests. */
    @Volatile var networkAllowed: Boolean = true
        set(v) { field = v; updateHosting() }

    /** Common Storage is on and has at least one device to keep in step. */
    val hasSyncPeers: Boolean get() = commonEnabled && common != null && trust.all().any { it.commonStorage }

    /**
     * Set by the app from Settings (Sync): true keeps this device listening in the background, so a notice from another device is acted on
     * at once; false means nothing runs in the background and devices are synced when the person opens them.
     */
    @Volatile var syncAllTheTime: Boolean = true
        set(v) { if (field != v) { field = v; updateHosting(); changed() } }

    /** This device keeps Common Storage in step in the background: it has devices to sync with and the person chose "All the time". */
    val keepsSyncing: Boolean get() = syncAllTheTime && hasSyncPeers

    /** Called (on a worker thread) when a paired device says something changed there; must only queue work. Set by the app. */
    @Volatile var onNotice: ((deviceId: String, kind: String) -> Unit)? = null

    /** Whether the ongoing notification (the background service) should be running: this device is shared, or it keeps Common Storage in step. */
    val backgroundWanted: Boolean get() = available || keepsSyncing

    private fun updateHosting() = synchronized(lifecycle) {
        if (wantsHost()) { if (host?.isRunning != true) startHost() }
        else { stopHost() }
    }

    private fun startHost() {
        val h = LanHost(
            signer = signer, trust = trust, deviceName = { deviceName },
            handlers = { currentHandlers() }, currentOffer = { pairing?.offer },
            onPaired = { d -> postToMain { syncProviders(); changed() }; lastPaired = d },
            // A paired device may always open a session while this one listens; what it can do in it is decided request by request.
            sharing = { true }, clock = clock,
            onPeerEndpoint = { d, e -> directory.remember(d.deviceId, listOf(e)); Diag.log("pair", "${d.name} listens at $e") }
        )
        val saved = prefs.getString(K_PORT, null)?.toIntOrNull() ?: 0
        val port = try { h.start(saved) } catch (_: java.io.IOException) { h.start(0) }
        prefs.putString(K_PORT, port.toString())
        host = h
        Diag.log("host", "listening on port $port")
        directory.advertise(deviceId, port)
    }

    private fun stopHost() {
        host?.stop(); host = null
        uploads.abortAll()
        directory.stopAdvertising()
    }

    @Volatile var lastPaired: TrustedDevice? = null
        private set

    private fun currentHandlers(): List<RequestHandler> = buildList {
        add(NoticeHandler(trust) { id, kind -> onNotice?.invoke(id, kind) })
        val files = if (available) hostFiles() else null
        add(
            if (files != null) FileRequestHandler(files, mayChange = { peer -> trust.get(peer.deviceId)?.mayChange == true }, onChangeAsked = { peer -> changeAsked(peer.deviceId) }, uploads = uploads)
            else SharingOffHandler { peer -> shareAsked(peer.deviceId) }
        )
        if (commonEnabled) common?.let { add(it.handler) }
    }

    /**
     * What a paired device sees: with an SD card (or any second storage) a root that lists every storage, otherwise the phone's
     * storage directly. The storages are looked up again on every request, so an SD card that is inserted later appears at once.
     */
    private fun hostFiles(): HostFiles? {
        if (sharedVolumes().isNotEmpty()) return VolumesHostFiles {
            sharedVolumes().map { v -> HostMount(HostMount.keyFor(v.id), mountLabel(v), ProviderHostFiles(v, thumbs = thumbMaker, trash = hostTrash)) }
        }
        return sharedFiles()?.let { ProviderHostFiles(it, thumbs = thumbMaker, trash = hostTrash) }
    }

    private fun mountLabel(v: StorageProvider): String = if (v.kind == com.personalserver.app.storage.LocationKind.PHONE) "Internal storage" else v.label

    // ---- Being asked to share ------------------------------------------------------------------------------

    private val askedAt = ConcurrentHashMap<String, Long>()
    @Volatile private var pendingShare: TrustedDevice? = null
    @Volatile private var pendingShareAt = 0L

    /** The paired device that tried to browse this one while it is not sharing, until the owner answers (or [ShareRequestTiming.EXPIRES_MS] passes). */
    val pendingShareRequest: TrustedDevice? get() = pendingShare?.takeIf { !available && clock() - pendingShareAt < ShareRequestTiming.EXPIRES_MS }

    /** A paired device asked for file contents while this one is not sharing: remember it so the screen can ask the owner. Asked at most once per [ShareRequestTiming.ASK_AGAIN_MS]. */
    internal fun shareAsked(deviceId: String) {
        if (available) return
        val d = trust.get(deviceId) ?: return
        val now = clock()
        val last = askedAt[deviceId]
        if (last != null && now - last < ShareRequestTiming.ASK_AGAIN_MS) return
        askedAt[deviceId] = now
        pendingShare = d; pendingShareAt = now
        Diag.log("host", "${d.name} asked to browse this device")
        changed()
    }

    /** The owner said no (or closed the question): do not ask again for a while. Saying yes is [available] = true. */
    fun declineShareRequest() { pendingShare?.let { askedAt[it.deviceId] = clock() }; pendingShare = null; changed() }

    // ---- Being asked to allow changes ---------------------------------------------------------------------------

    private val changeAskedAt = ConcurrentHashMap<String, Long>()
    @Volatile private var pendingChange: TrustedDevice? = null
    @Volatile private var pendingChangeAt = 0L

    /** The paired device that tried to change files here without being allowed, until the owner answers (or [ShareRequestTiming.EXPIRES_MS] passes). */
    val pendingChangeRequest: TrustedDevice? get() = pendingChange?.takeIf { trust.get(it.deviceId)?.mayChange != true && clock() - pendingChangeAt < ShareRequestTiming.EXPIRES_MS }

    /** A paired device tried to change a file here without being allowed: remember it so the screen can ask the owner. Asked at most once per [ShareRequestTiming.ASK_AGAIN_MS]. */
    internal fun changeAsked(deviceId: String) {
        val d = trust.get(deviceId) ?: return
        if (d.mayChange) return
        val now = clock()
        val last = changeAskedAt[deviceId]
        if (last != null && now - last < ShareRequestTiming.ASK_AGAIN_MS) return
        changeAskedAt[deviceId] = now
        pendingChange = d; pendingChangeAt = now
        Diag.log("host", "${d.name} asked to change files on this device")
        changed()
    }

    /** The owner said no (or closed the question): do not ask again for a while. Saying yes is [setMayChange]. */
    fun declineChangeRequest() { pendingChange?.let { changeAskedAt[it.deviceId] = clock() }; pendingChange = null; changed() }

    /** Allows or stops [deviceId] changing files on this phone. Stopping takes effect at once: files it is still sending are cancelled. */
    fun setMayChange(deviceId: String, on: Boolean) {
        val d = trust.get(deviceId) ?: return
        trust.put(d.copy(mayChange = on))
        if (on) { if (pendingChange?.deviceId == deviceId) pendingChange = null } else uploads.abortFor(deviceId)
        changed()
    }

    // ---- Pairing ------------------------------------------------------------------------------------------

    /** Opens a one-time code on this phone and starts listening for the other phone. */
    fun beginPairing(): PairingSession = synchronized(lifecycle) {
        val offer = Pairing.newOffer(clock())
        val fingerprint = PairingLink.fingerprintOf(deviceId)
        pairing = PairingSession(PairingLink(deviceName, fingerprint, offer.code, offer.expiresAt, emptyList()), offer)   // an open offer makes hosting wanted
        if (host?.isRunning != true) startHost()
        val link = PairingLink(deviceName, fingerprint, offer.code, offer.expiresAt, directory.localEndpoints(host!!.port))
        PairingSession(link, offer).also { pairing = it }
    }

    fun endPairing() { synchronized(lifecycle) { pairing = null }; updateHosting() }

    val pairingOpen: PairingSession? get() = pairing?.takeIf { it.offer.isOpen(clock()) }

    /** Pairs with the phone that showed [link] (from its QR code or typed). Throws [ChannelException] with a message fit to show. */
    fun pair(link: PairingLink, joinCommonStorage: Boolean = true): TrustedDevice {
        val found = if (link.endpoints.isEmpty()) directory.findByFingerprint(link.fingerprint, 8_000) else emptyList()
        if (link.endpoints.isEmpty() && found.isEmpty()) throw ChannelException("Couldn't find that phone. Both phones need to be on the same Wi-Fi, with the code showing.")
        Diag.log("pair", "connecting: ${link.endpoints.size} address(es) in the code, ${found.size} found on the network")
        // Tell the other phone where this one listens, so it can find this one later without a network search. That needs a listener now.
        val myPort = try { synchronized(lifecycle) { if (host?.isRunning != true) startHost(); host?.port ?: 0 } } catch (e: Exception) { Diag.log("pair", "no listener for the other phone's address book: ${e.message}"); 0 }
        try {
            val device = try { LanClient.pair(link, link.endpoints + found, signer, deviceName, clock(), myPort).copy(commonStorage = joinCommonStorage) }
            catch (e: Exception) { Diag.log("pair", "failed: ${e.message}", e); throw e }
            if (device.deviceId == deviceId) throw ChannelException("That is this phone")
            trust.put(device)
            directory.remember(device.deviceId, (link.endpoints + found).distinct())
            syncProviders(); changed()
            return device
        } finally { updateHosting() }
    }

    // ---- Paired devices -----------------------------------------------------------------------------------

    fun devices(): List<TrustedDevice> = trust.all()

    fun linkState(deviceId: String): LinkState = states[deviceId] ?: LinkState.UNKNOWN

    fun rename(deviceId: String, name: String) {
        val d = trust.get(deviceId) ?: return
        trust.put(d.copy(name = Pairing.cleanName(name))); syncProviders(); changed()
    }

    fun setCommonStorage(deviceId: String, on: Boolean) {
        val d = trust.get(deviceId) ?: return
        trust.put(d.copy(commonStorage = on)); updateHosting(); changed()
    }

    /** Removes a device: it can no longer connect, its open sessions end, and it disappears from Home. Its files stay where they are. */
    fun remove(deviceId: String) {
        trust.remove(deviceId)
        uploads.abortFor(deviceId)
        host?.disconnect(deviceId)
        clients.remove(deviceId)?.close()
        states.remove(deviceId); lastSync.remove(deviceId); problems.remove(deviceId); askedAt.remove(deviceId); changeAskedAt.remove(deviceId)
        prefs.putString(K_WRITE + deviceId, null)
        directory.forget(deviceId)
        syncProviders(); updateHosting(); changed()
    }

    private fun lockOf(id: String) = locks.getOrPut(id) { Any() }

    private fun setState(id: String, s: LinkState) { if (states.put(id, s) != s) changed() }

    private val problems = ConcurrentHashMap<String, String>()

    /** Why the last attempt to reach [deviceId] failed (short, for the device list and the diagnostics report), or null when it worked or was not tried. */
    fun lastProblem(deviceId: String): String? = problems[deviceId]

    /** A working session to a paired device, connecting when there is none. Throws [StorageException] OFFLINE with a message fit to show. */
    fun clientFor(deviceId: String): RpcClient = synchronized(lockOf(deviceId)) {
        clients[deviceId]?.takeIf { it.isOpen }?.let { problems.remove(deviceId); setState(deviceId, LinkState.CONNECTED); return it }
        val dev = trust.get(deviceId) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "This device was removed")
        setState(deviceId, LinkState.CONNECTING)
        val endpoints = directory.lookup(deviceId)
        if (endpoints.isEmpty()) {
            Diag.log("device", "${dev.name}: not found on the network")
            problems[deviceId] = "Not found on this network"
            setState(deviceId, LinkState.UNREACHABLE)
            throw StorageException(StorageException.Kind.OFFLINE, "${dev.name} can't be found on this network right now. Open Personal Server on ${dev.name} (on the same Wi-Fi) and try again. To make it always reachable, turn on \"Make this device available\" there.")
        }
        try {
            val c = LanClient.connect(endpoints, signer, dev)
            clients[deviceId] = c
            problems.remove(deviceId)
            setState(deviceId, LinkState.CONNECTED)
            c
        } catch (e: Exception) {
            Diag.log("device", "${dev.name}: ${e.message}", e)
            problems[deviceId] = "Couldn't connect (${(e.message ?: e.javaClass.simpleName).lineSequence().first().take(80)})"
            setState(deviceId, LinkState.UNREACHABLE)
            throw StorageException(StorageException.Kind.OFFLINE, "Couldn't connect to ${dev.name}. It may be off, on another network, or Personal Server may be closed on it. Open Personal Server on ${dev.name} and try again.", e)
        }
    }

    /** Checks which paired devices can be reached, all at once, so one unreachable phone does not delay the others. Blocks for at most [timeoutMs]. */
    fun probeAll(timeoutMs: Long = 12_000) {
        val threads = trust.all().map { d ->
            Thread({ try { clientFor(d.deviceId) } catch (_: Exception) { } }, "uv-probe").apply { isDaemon = true; start() }
        }
        val end = System.currentTimeMillis() + timeoutMs
        threads.forEach { t -> val left = end - System.currentTimeMillis(); if (left > 0) t.join(left) }
    }

    // ---- Common Storage sync ------------------------------------------------------------------------------

    fun syncPeers(): List<TrustedDevice> = trust.all().filter { it.commonStorage }

    /**
     * Synchronises with every paired device that takes part, or only with those in [only] (a notice names the one device that changed).
     * Returns at once with [SyncSummary.skippedBecauseBusy] if a sync is already running.
     */
    fun syncNow(cancel: CancelToken = CancelToken(), progress: (String) -> Unit = {}, only: Set<String>? = null): SyncSummary {
        val c = common ?: return SyncSummary(emptyList())
        if (!syncLock.tryLock()) return SyncSummary(emptyList(), skippedBecauseBusy = true)
        try {
            val results = ArrayList<DeviceSyncResult>()
            for (d in syncPeers()) {
                if (cancel.cancelled) break
                if (only != null && d.deviceId !in only) continue
                progress(d.name)
                results += try {
                    val rpc = clientFor(d.deviceId)
                    val report = CommonSync(c.engine, rpc, d.deviceId).run(cancel)
                    lastSync[d.deviceId] = clock()
                    DeviceSyncResult(d.name, report, null)
                } catch (e: StorageException) { DeviceSyncResult(d.name, null, e.message ?: "Couldn't sync") }
                catch (e: Exception) { DeviceSyncResult(d.name, null, "Couldn't sync with ${d.name}") }
            }
            val summary = SyncSummary(results)
            lastSummary = summary
            if (summary.reached > 0) { lastSyncAt = clock(); prefs.putString(K_LAST_SYNC, lastSyncAt.toString()) }
            changed()
            return summary
        } finally { syncLock.unlock() }
    }

    fun lastSyncWith(deviceId: String): Long = lastSync[deviceId] ?: 0L

    /**
     * Tells every paired device that takes part in Common Storage that it changed here, all at once so an unreachable one does not delay the
     * rest. A device that is too old to understand the notice is returned in [Announced.notUnderstood]: the caller syncs with it directly.
     * One that is off or away is simply not told; it catches up when it is next on the network. Blocks for at most about [timeoutMs].
     */
    fun announceCommonChange(timeoutMs: Long = 10_000): Announced {
        val told = java.util.Collections.synchronizedList(ArrayList<String>())
        val old = java.util.Collections.synchronizedList(ArrayList<String>())
        val away = java.util.Collections.synchronizedList(ArrayList<String>())
        val threads = syncPeers().map { d ->
            Thread({
                try {
                    clientFor(d.deviceId).call(Notice.CHANGED, mapOf(Notice.FIELD_KIND to Notice.KIND_COMMON), timeoutMs = 6_000)
                    told += d.deviceId
                } catch (e: StorageException) {
                    if (e.kind == StorageException.Kind.UNSUPPORTED) old += d.deviceId else away += d.deviceId
                } catch (_: Exception) { away += d.deviceId }
            }, "uv-notice").apply { isDaemon = true; start() }
        }
        val end = System.currentTimeMillis() + timeoutMs
        threads.forEach { t -> val left = end - System.currentTimeMillis(); if (left > 0) t.join(left) }
        return Announced(told.toList(), old.toList(), away.toList())
    }

    /**
     * Tells the paired devices that are connected right now that files shared from this device changed, so a device that keeps an offline
     * copy checks it. It never connects to anyone for this; a device that is not connected checks when it next connects. Returns how many were told.
     */
    fun announceFilesChanged(): Int {
        var n = 0
        for (d in trust.all()) {
            val c = clients[d.deviceId]?.takeIf { it.isOpen } ?: continue
            try { c.call(Notice.CHANGED, mapOf(Notice.FIELD_KIND to Notice.KIND_FILES), timeoutMs = 5_000); n++ } catch (_: Exception) { }
        }
        return n
    }

    /** True while a session to [deviceId] is open (no connecting is tried). */
    fun isConnected(deviceId: String): Boolean = clients[deviceId]?.isOpen == true

    fun shutdown() { synchronized(lifecycle) { stopHost() }; clients.values.forEach { it.close() }; clients.clear() }

    private companion object {
        const val K_NAME = "hub.name"
        const val K_AVAILABLE = "hub.available"
        const val K_COMMON = "hub.common"
        const val K_PORT = "hub.port"
        const val K_LAST_SYNC = "hub.last_sync"
        /** What each other device last said about being changed from here ("hub.write.<deviceId>" = 1 / ask / no). */
        const val K_WRITE = "hub.write."
    }
}

/** How often the owner of a phone that is not sharing is asked to allow a paired device, and how long an unanswered question stays. */
object ShareRequestTiming {
    const val ASK_AGAIN_MS = 5 * 60_000L
    const val EXPIRES_MS = 10 * 60_000L
}
