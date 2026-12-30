package com.personalserver.app.fm

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import com.personalserver.app.commonstorage.CommonEngine
import com.personalserver.app.commonstorage.CommonStorageProvider
import com.personalserver.app.commonstorage.CsHandler
import com.personalserver.app.commonstorage.FileMetaStore
import com.personalserver.app.device.Crypto
import com.personalserver.app.device.RemoteDeviceProvider
import com.personalserver.app.device.StringTrustStore
import com.personalserver.app.device.TrustStore
import com.personalserver.app.hub.CommonStorage
import com.personalserver.app.hub.DeviceHub
import com.personalserver.app.hub.DriveAccounts
import com.personalserver.app.hub.Diag
import com.personalserver.app.hub.KeystoreSigner
import com.personalserver.app.hub.NsdDirectory
import com.personalserver.app.hub.SyncMode
import com.personalserver.app.hub.SyncScheduler
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.storage.FmSettings
import com.personalserver.app.storage.KeyValueStore
import com.personalserver.app.storage.ListingCache
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageRegistry
import com.personalserver.app.storage.TransferManager
import com.personalserver.app.storage.TrashStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** SharedPreferences behind the small [KeyValueStore] interface the settings are written against. */
class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String, default: String?): String? = prefs.getString(key, default)
    override fun putString(key: String, value: String?) { prefs.edit().putString(key, value).apply() }
    override fun getBoolean(key: String, default: Boolean) = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
}

/**
 * The few long-lived objects the file manager screens share: settings, the list of locations, the transfer queue, thumbnails and the
 * recycle bins. One instance per process, created on first use.
 */
class AppServices private constructor(val app: Application) {
    val main = Handler(Looper.getMainLooper())
    val settings = FmSettings(PrefsStore(app.getSharedPreferences("personal_server", Context.MODE_PRIVATE)))
    val registry = StorageRegistry()
    /** The private vault: its encrypted files live in filesDir/vault; the copies decrypted for a viewer in cacheDir/vault-open (wiped when it locks). */
    val vault = com.personalserver.app.vault.VaultSession(com.personalserver.app.vault.VaultStore(File(app.filesDir, "vault")), File(app.cacheDir, "vault-open"))
    private val vaultProvider = com.personalserver.app.vault.VaultProvider(vault)
    /** Saved audio and video playlists. */
    val playlists = com.personalserver.app.playlist.PlaylistStore(File(app.filesDir, "playlists.bin"))
    val vaultAutoLock = com.personalserver.app.vault.VaultAutoLock({ vault.lock() }, { settings.vaultLockAfter.ms }, schedule = { ms, action ->
        val run = Runnable { action() }
        main.postDelayed(run, ms)
        ({ main.removeCallbacks(run) })
    })

    /** Shows the vault among the storages (once it exists). */
    fun registerVault() { if (vault.exists()) registry.register(vaultProvider) }

    /** Removes the vault from the storages and forgets it: its keys, names and files are deleted. */
    fun deleteVault() {
        vault.lock(force = true)
        registry.unregister(com.personalserver.app.vault.VaultProvider.ID)
        vault.store.destroy()
        com.personalserver.app.vault.VaultDeviceKey.delete()
    }

    init {
        // Decrypted copies never outlive the vault being open: a new process starts locked, so whatever an earlier run left is removed.
        try { File(app.cacheDir, "vault-open").deleteRecursively() } catch (_: Exception) { }
        registerVault()
        // Screens are counted together (the list and the viewers it opens are one visit), so the vault locks when the app is left, not between screens.
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) { vaultAutoLock.screenStarted() }
            override fun onActivityStopped(activity: android.app.Activity) { vaultAutoLock.screenStopped() }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }
    /** Tells a copy that lost its connection when the network is back (see [com.personalserver.app.storage.ResumableInput]). */
    val network = ConnectivityWait(app)
    /** A copy or move into or out of the private vault keeps the vault's key until it is over, so locking the vault never cuts a transfer short. */
    val transfers = TransferManager(
        Executors.newSingleThreadExecutor(SafeThreads.factory("uv-transfers")), network,
        guard = { provider -> if (provider.kind == LocationKind.VAULT) vault.hold() else null }
    ) { run -> main.post(run) }
    val thumbs = ThumbLoader(app) { registry.get(it) }
    /** Folder listings of paired devices and Drive as they were last seen, so those folders can still be browsed when the location is out of reach. */
    /** Hands videos and songs of other phones and of Drive to the players as local addresses (see StreamOpen). */
    val streams = com.personalserver.app.io.StreamServer(log = { Diag.log("stream", it) })
    val listings = ListingCache(File(app.filesDir, "listings"))
    /** What the person chose to keep on this phone from other devices and Google Drive ("Save offline"). Never trimmed by the app. */
    val offline = com.personalserver.app.storage.OfflineStore(File(app.filesDir, "offline"))
    val categories = CategoryRepository(app, registry)
    /** The files of each category as they were last read, kept in memory and on disk (see [CategoryIndex]). */
    val categoryIndex = com.personalserver.app.storage.CategoryIndex(File(app.filesDir, "index")) { id ->
        (registry.get(id) as? LocalStorageProvider)?.let { p ->
            com.personalserver.app.storage.CategoryIndex.Owner(p.rootId, p.label, p.getItem(p.rootId)?.capabilities ?: com.personalserver.app.storage.Capabilities.READ_ONLY)
        }
    }
    @Volatile var volumes: List<VolumeInfo> = emptyList()
        private set

    // ---- Storage volumes and their sizes ------------------------------------------------------------------
    // Sizes are read all at once with a time limit (a stuck SD card must not hold up the phone's own storage), the last known size of each is
    // kept on disk so Home has numbers the moment it opens, and the volumes are re-read when Android says one was mounted or removed, not on
    // every resume.
    private val spacePool = Executors.newCachedThreadPool(SafeThreads.factory("uv-space"))
    val spaceCache = com.personalserver.app.storage.SpaceCache(PrefsStore(app.getSharedPreferences("space", Context.MODE_PRIVATE)))
    val space = SpaceReader(spaceCache, spacePool, { v -> VolumeCatalog.capacity(app, v) })
    @Volatile private var volumesStamp = 0L
    @Volatile private var volumesDirty = true
    private var volumesSignature = ""
    private val volumeListeners = CopyOnWriteArrayList<() -> Unit>()
    /** When the media index last changed (a picture was taken, a file was added or deleted): Home's counts older than this are out of date. */
    @Volatile var mediaChangedAt = 0L
        private set
    private val mediaListeners = CopyOnWriteArrayList<() -> Unit>()
    private val mediaNotice = Runnable { mediaListeners.forEach { try { it() } catch (e: Exception) { Diag.log("media", "a screen could not refresh after a change", e) } } }

    /** Called on the main thread, shortly after the media index changed (a picture was taken, a file was added, moved or deleted, here or by another app). */
    fun addMediaListener(l: () -> Unit) { mediaListeners += l }
    fun removeMediaListener(l: () -> Unit) { mediaListeners -= l }

    /** Records that files changed and lets the open screens know once the burst of changes settles. Safe from any thread. */
    fun noteMediaChanged() {
        mediaChangedAt = System.currentTimeMillis()
        main.removeCallbacks(mediaNotice); main.postDelayed(mediaNotice, MEDIA_SETTLE_MS)
        announceFilesSoon()
    }

    /** Tells the open screens that something they show may have changed (an offline copy was updated, a device's files changed), without touching the media index. */
    fun noteDataChanged() { main.removeCallbacks(mediaNotice); main.postDelayed(mediaNotice, MEDIA_SETTLE_MS) }

    /** Called on the main thread when the set of mounted storages changed (an SD card or USB drive came or went). */
    fun addVolumeListener(l: () -> Unit) { volumeListeners += l }
    fun removeVolumeListener(l: () -> Unit) { volumeListeners -= l }

    private val volumeChanged = Runnable { spacePool.execute { try { if (refreshLocations(true)) main.post { volumeListeners.forEach { it() } } } catch (e: Exception) { Diag.log("storage", "re-reading the storages failed", e) } } }

    init {
        val mount = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // A card is reported mounted a moment before its files can be read, and removal comes as a burst of broadcasts: wait for them to settle.
                volumesDirty = true
                main.removeCallbacks(volumeChanged); main.postDelayed(volumeChanged, 700)
            }
        }
        try {
            val filter = IntentFilter().apply {
                listOf(Intent.ACTION_MEDIA_MOUNTED, Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_EJECT, Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL).forEach { addAction(it) }
                addDataScheme("file")
            }
            // Exported on purpose: the broadcast comes from the system, and before Android 13 a receiver marked not-exported only hears this app's own broadcasts.
            // A broadcast sent by another app can do no more than make the storage list be read again (nothing is read from the intent).
            androidx.core.content.ContextCompat.registerReceiver(app, mount, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) { Diag.log("storage", "could not listen for SD cards coming and going", e) }
        try {
            app.contentResolver.registerContentObserver(android.provider.MediaStore.Files.getContentUri("external"), true, object : android.database.ContentObserver(main) {
                override fun onChange(selfChange: Boolean) { noteMediaChanged() }
            })
        } catch (e: Exception) { Diag.log("storage", "could not watch the media index", e) }
    }

    // A device or a Google account that is removed takes its saved folder views with it.
    private var knownRemote: Set<String> = emptySet()
    init {
        registry.onChanged {
            val now = registry.all().filter { it.kind == LocationKind.DEVICE || it.kind == LocationKind.DRIVE }.map { it.id }.toSet()
            val gone = knownRemote - now
            knownRemote = now
            if (gone.isNotEmpty()) inBackground { gone.forEach { listings.forget(it); offline.forgetStorage(it) } }
        }
    }

    // ---- Paired devices, Common Storage and Google Drive ----------------------------------------------------

    private val hubPrefs = PrefsStore(app.getSharedPreferences("hub", Context.MODE_PRIVATE))
    private val hubLock = Any()
    // One thread runs the syncs (a sync can take a while and must not overlap another), another sends the small "changed" notices.
    private val syncExec = ScheduledThreadPoolExecutor(1, SafeThreads.factory("uv-sync"))
    private val noticeExec = ScheduledThreadPoolExecutor(1, SafeThreads.factory("uv-notice"))
    @Volatile private var hubInstance: DeviceHub? = null
    @Volatile var directory: NsdDirectory? = null
        private set
    val drive = DriveAccounts(app, registry, hubPrefs, network) { settings.syncOnMobileData }

    // Google accounts come back as soon as the app starts. They used to be restored only after the device hub (and its Keystore key)
    // was ready, so a problem there silently took Google Drive down with it.
    init { try { drive.restore() } catch (e: Exception) { Diag.log("drive", "could not restore the saved Google accounts", e) } }

    /** The hub if it has been created already (never blocks; for screens that only want to show what is known). */
    val hubOrNull: DeviceHub? get() = hubInstance

    /** The device hub, created on first use. This opens the Keystore, so call it off the main thread the first time. */
    fun ensureHub(): DeviceHub {
        hubInstance?.let { return it }
        synchronized(hubLock) {
            hubInstance?.let { return it }
            val signer = try { KeystoreSigner.load(app) } catch (e: Exception) { Diag.log("hub", "the identity key could not be opened", e); throw e }
            val id = Crypto.deviceId(signer.publicKey)
            val nsd = NsdDirectory(app, hubPrefs, id)
            directory = nsd
            val trust = StringTrustStore({ hubPrefs.getString("hub.trust", null) }, { hubPrefs.putString("hub.trust", it) })
            val hub = DeviceHub(
                signer, trust, hubPrefs, nsd, registry, { registry.get(VolumeCatalog.PHONE_ID) }, { t -> buildCommon(t, id) },
                defaultDeviceName(), postToMain = { r -> main.post(r) },
                // Internal storage and every SD card or USB drive, so a paired phone can browse all of them; and the small previews it asks for.
                sharedVolumes = { registry.all().filter { it.kind == LocationKind.PHONE || it.kind == LocationKind.REMOVABLE }.sortedBy { if (it.kind == LocationKind.PHONE) 0 else 1 } },
                thumbMaker = ThumbEncoder(),
                // A file that a paired device removes goes to this phone's Recently deleted, so the owner can still bring it back.
                hostTrash = com.personalserver.app.device.HostTrash { _, item ->
                    val bin = trashFor(item.itemId)
                    if (bin == null) false else { bin.trash(java.io.File(item.itemId)); true }
                }
            )
            hub.syncAllTheTime = settings.syncMode == SyncMode.ALWAYS
            hub.onNotice = { deviceId, kind -> noticeArrived(deviceId, kind) }
            nsd.onPeerAppeared = { deviceId ->
                // A paired device showed up on the network: sync with it if that was not done lately (a notice it could not send while away is made up for here).
                if (hub.keepsSyncing || isShowing()) catchUp(deviceId)
            }
            var connectedBefore = emptySet<String>()
            hub.addListener {
                // A device that just connected: save its top folders now and bring its offline copies up to date, not at the next resume.
                val connected = hub.devices().map { it.deviceId }.filter { hub.linkState(it) == com.personalserver.app.device.LinkState.CONNECTED }.toSet()
                val newlyConnected = connected - connectedBefore
                connectedBefore = connected
                if (settings.syncMode == SyncMode.ALWAYS || isShowing()) {
                    warmPool.execute { try { warmDevices() } catch (e: Exception) { Diag.log("warm", "saving a device's folders failed", e) } }
                    newlyConnected.forEach { refreshOffline(RemoteDeviceProvider.idFor(it), minGapMs = 60_000L) }
                }
                try { SyncScheduler.update(app, hub) } catch (e: Exception) { Diag.log("hub", "background sync could not be scheduled", e) }
                // Pairing, turning Common Storage on or off or sharing on or off changes what must keep running: discovery, and the service with its notification.
                applyVisibility()
                if (synchronized(hubLock) { visibleScreens > 0 }) try { com.personalserver.app.hub.HostService.sync(app, hub.backgroundWanted) } catch (e: Exception) { Diag.log("hub", "the background service could not be started", e) }
            }
            try { hub.start() } catch (e: Exception) { Diag.log("hub", "starting the device list failed", e) }
            hubInstance = hub
            Diag.log("hub", "ready: key in ${if ((signer as? KeystoreSigner)?.hardwareBacked == true) "Android Keystore" else "app storage"}, ${hub.devices().size} paired device(s)")
            return hub
        }
    }

    private fun defaultDeviceName(): String =
        (try { android.provider.Settings.Global.getString(app.contentResolver, "device_name") } catch (_: Exception) { null })?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** Common Storage lives in a hidden folder of this phone's shared storage, so it survives clearing the app's data. It needs all-files access. */
    private fun buildCommon(trust: TrustStore, selfId: String): CommonStorage? {
        val phone = volumes.firstOrNull { it.primary } ?: return null
        if (AccessProbe.mode(app) != AccessMode.FULL) return null
        val engine = CommonEngine(
            File(com.personalserver.app.storage.LocalStorageProvider.internalDir(phone.dir), "CommonStorage"), TrashStore(phone.dir), selfId, Build.MODEL,
            FileMetaStore(File(app.filesDir, "commonstorage/meta.tsv").apply { parentFile?.mkdirs() })
        )
        val provider = CommonStorageProvider(engine, { trust.all().filter { it.commonStorage }.map { it.deviceId }.toSet() }, onChanged = { noteCommonChanged() })
        return CommonStorage(engine, provider, CsHandler(engine, trust) { hubInstance?.commonEnabled == true })
    }

    /** Deletes this phone's copy of Common Storage and everything the engine remembers about it, without telling other devices anything. */
    fun removeCommonCopy() {
        val hub = ensureHub()
        hub.commonEnabled = false
        hub.forgetCommon()
        volumes.firstOrNull { it.primary }?.let {
            File(com.personalserver.app.storage.LocalStorageProvider.internalDir(it.dir), "CommonStorage").deleteRecursively()
            com.personalserver.app.storage.LocalStorageProvider.LEGACY_INTERNAL_DIRS.forEach { legacy -> File(File(it.dir, legacy), "CommonStorage").deleteRecursively() }
        }
        File(app.filesDir, "commonstorage").deleteRecursively()
    }

    // ---- Keeping devices in step ----------------------------------------------------------------------------
    //
    // Nothing here checks on a timer. The device where Common Storage changed sends the others a small notice (see Notice), and only
    // they sync, with that device alone. A device that was away catches up when it shows up on the network or when the app is opened.
    // Sync mode "Only when I open a device" (Settings) turns the background part off: nothing listens, and a device is synced when opened.

    private val syncPending = LinkedHashSet<String>()
    private var syncAll = false
    @Volatile private var syncQueued = false
    @Volatile private var syncAttempts = 0
    @Volatile private var announceQueued = false
    @Volatile private var filesAnnounceQueued = false
    @Volatile private var lastCatchUpAt = 0L

    val syncMode: SyncMode get() = settings.syncMode

    /** Applies the sync mode chosen in Settings: starts or stops what runs in the background to match. */
    fun setSyncMode(mode: SyncMode) {
        settings.syncMode = mode
        inBackground {
            val hub = ensureHub()
            hub.syncAllTheTime = mode == SyncMode.ALWAYS
            try { SyncScheduler.update(app, hub) } catch (e: Exception) { Diag.log("hub", "background sync could not be scheduled", e) }
            applyVisibility()
            main.post { try { com.personalserver.app.hub.HostService.sync(app, hub.backgroundWanted) } catch (e: Exception) { Diag.log("hub", "the background service could not be updated", e) } }
        }
    }

    /** Common Storage changed on this device (a change made in the app): tell the other devices, once, a moment after the burst of changes ends. */
    fun noteCommonChanged() {
        if (announceQueued) return
        announceQueued = true
        noticeExec.schedule({ announceQueued = false; announceCommon() }, 3, TimeUnit.SECONDS)
    }

    private fun announceCommon() {
        try {
            val hub = hubInstance ?: return
            if (!hub.commonEnabled || !LocalNetwork.granted(app) || hub.syncPeers().isEmpty()) return
            val told = hub.announceCommonChange()
            // A device with an older version cannot be told; it is synced directly, which also sends it this device's changes.
            if (told.notUnderstood.isNotEmpty()) requestSync(told.notUnderstood.toSet(), 500)
        } catch (e: Exception) { Diag.log("sync", "telling the other devices failed", e) }
    }

    /** Files this device shares changed: tell the connected devices, so one that keeps an offline copy checks it. Quiet unless this device shares its files. */
    private fun announceFilesSoon() {
        if (filesAnnounceQueued) return
        val hub = hubInstance ?: return
        if (!hub.available) return
        filesAnnounceQueued = true
        noticeExec.schedule({
            filesAnnounceQueued = false
            try { hubInstance?.takeIf { it.available }?.announceFilesChanged() } catch (e: Exception) { Diag.log("sync", "telling the other devices about changed files failed", e) }
        }, 8, TimeUnit.SECONDS)
    }

    /** A paired device said that something changed there. Queues the work and returns at once. */
    private fun noticeArrived(deviceId: String, kind: String) {
        val hub = hubInstance ?: return
        when (kind) {
            com.personalserver.app.hub.Notice.KIND_COMMON -> {
                if (!hub.commonEnabled) return
                // In "only when I open a device" mode a notice is acted on while the app is open (it cannot reach a closed app anyway).
                if (settings.syncMode == SyncMode.ON_OPEN && !isShowing()) return
                requestSync(setOf(deviceId), 1_200)
            }
            com.personalserver.app.hub.Notice.KIND_FILES -> {
                if (settings.syncMode == SyncMode.ON_OPEN && !isShowing()) return
                refreshOffline(RemoteDeviceProvider.idFor(deviceId), minGapMs = 10_000L)
            }
        }
    }

    private fun isShowing(): Boolean = synchronized(hubLock) { visibleScreens > 0 }

    /**
     * Syncs Common Storage with [peers] (null: every device that takes part) a moment from now, once however many requests come in a
     * burst. If a sync is already running the request waits for it, a few times, then gives up (the next notice or opening starts it again).
     */
    fun requestSync(peers: Set<String>?, delayMs: Long = 1_500) {
        synchronized(syncPending) { if (peers == null) syncAll = true else syncPending += peers }
        scheduleDrain(delayMs)
    }

    private fun scheduleDrain(delayMs: Long) {
        synchronized(syncPending) { if (syncQueued) return; syncQueued = true }
        syncExec.schedule({ drainSync() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun drainSync() {
        val all: Boolean; val ids: Set<String>
        synchronized(syncPending) { all = syncAll; ids = syncPending.toSet(); syncAll = false; syncPending.clear(); syncQueued = false }
        if (!all && ids.isEmpty()) return
        try {
            val hub = hubInstance ?: return
            if (!hub.commonEnabled || !LocalNetwork.granted(app)) return
            val summary = hub.syncNow(only = if (all) null else ids)
            if (summary.skippedBecauseBusy && ++syncAttempts <= 5) { requestSyncAgain(all, ids); return }
            syncAttempts = 0
            // Open screens show what the sync brought (a new file in Common Storage appears without pulling to refresh); an idle round changes nothing.
            if (summary.results.any { it.report?.didAnything == true }) noteDataChanged()
        } catch (e: Exception) { Diag.log("sync", "a sync failed", e) }
    }

    private fun requestSyncAgain(all: Boolean, ids: Set<String>) {
        synchronized(syncPending) { if (all) syncAll = true else syncPending += ids }
        scheduleDrain(4_000)
    }

    /** A device was found on the network (or the app was opened): sync with it now if it was not synced lately. */
    private fun catchUp(deviceId: String?) {
        val hub = hubInstance ?: return
        if (!hub.commonEnabled || !hub.hasSyncPeers) return
        val now = System.currentTimeMillis()
        val due = hub.syncPeers().filter { (deviceId == null || it.deviceId == deviceId) && now - hub.lastSyncWith(it.deviceId) > CATCH_UP_GAP_MS }.map { it.deviceId }
        if (due.isNotEmpty()) requestSync(due.toSet(), 2_000)
    }

    /**
     * The person opened a place. Common Storage is synced with the devices that take part; a device's saved folders and the offline copies
     * of its files are refreshed. In "all the time" mode most of this has been done already (the gaps below make a repeat free).
     */
    fun locationOpened(provider: StorageProvider) {
        when (provider.kind) {
            LocationKind.COMMON -> requestSync(null, 300)
            LocationKind.DEVICE -> {
                warmPool.execute { try { warmDevices(onlyId = provider.id) } catch (e: Exception) { Diag.log("warm", "saving a device's folders failed", e) } }
                refreshOffline(provider.id, minGapMs = 20_000L)
            }
            LocationKind.DRIVE -> refreshOffline(provider.id, minGapMs = 60_000L)
            else -> Unit
        }
    }

    // ---- Offline copies stay current ---------------------------------------------------------------------------

    val offlineRefresher = com.personalserver.app.storage.OfflineRefresher(
        store = offline,
        providerFor = { id -> registry.get(id) },
        reachable = { p -> offlineSourceReachable(p) },
        network = network,
        onUpdated = { noteDataChanged() }
    )
    private val offlineExec = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-offline", Thread.MIN_PRIORITY))

    private fun offlineSourceReachable(p: StorageProvider): Boolean = when (p.kind) {
        LocationKind.DEVICE -> hubInstance?.isConnected(p.id.removePrefix(RemoteDeviceProvider.PREFIX)) == true
        LocationKind.DRIVE -> network.isOnline() && (settings.syncOnMobileData || !network.isMetered())
        else -> false
    }

    /**
     * Brings the offline copies of [storageId] (all places when null) up to date: a changed file is fetched again, new files of a saved
     * folder are added. Quiet, one run at a time, and never more often than [minGapMs] per saved item. Does nothing in
     * "only when I open a device" mode unless a screen is showing.
     */
    fun refreshOffline(storageId: String?, minGapMs: Long = 60_000L) {
        if (offline.marks().isEmpty()) return
        if (settings.syncMode == SyncMode.ON_OPEN && !isShowing()) return
        offlineExec.execute { try { offlineRefresher.refresh(storageId, minGapMs) } catch (e: Exception) { Diag.log("offline", "updating the offline copies failed", e) } }
    }

    private var visibleScreens = 0
    private var discoveryHeld = false
    private val bg = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-hub-bg"))

    /** Called as the screens start and stop: discovery and hosting for Common Storage only run while one is showing. */
    fun screenVisible(visible: Boolean) {
        val first = synchronized(hubLock) { val before = visibleScreens; visibleScreens = (visibleScreens + if (visible) 1 else -1).coerceAtLeast(0); visible && before == 0 }
        applyVisibility()
        // The app was just opened (or came back): catch up with what changed while it was away. Not in "only when I open a device" mode, where opening a device does that.
        if (first && settings.syncMode == SyncMode.ALWAYS) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastCatchUpAt > CATCH_UP_GAP_MS) { lastCatchUpAt = now; inBackground { catchUp(null); refreshOffline(null, minGapMs = 5 * 60_000L) } }
        }
    }

    /** Re-evaluates discovery and hosting, for example after the local-network permission was granted. */
    fun applyVisibility() {
        val showing = synchronized(hubLock) { visibleScreens > 0 }
        inBackground {
            val hub = ensureHub()
            val allowed = LocalNetwork.granted(app)
            // Discovery runs while a screen shows, and all the time while Common Storage keeps this device in step with another one.
            val discover = allowed && (showing || hub.keepsSyncing)
            if (discover && !discoveryHeld) { directory?.acquire(); discoveryHeld = true }
            if (!discover && discoveryHeld) { directory?.release(); discoveryHeld = false }
            hub.networkAllowed = allowed
            hub.setAppVisible(showing && allowed)
        }
    }

    /** Runs [block] on the background thread the hub uses (the first call opens the Keystore). */
    fun inBackground(block: () -> Unit) { bg.execute { try { block() } catch (e: Exception) { Diag.log("background", "a task failed", e) } } }

    /**
     * Re-reads the mounted volumes and refreshes the local locations in the registry. Cheap to call often: unless Android reported a change
     * ([volumesDirty]) or [force] is set it does nothing within [VOLUMES_TTL_MS], and a list that came out the same leaves the registry alone.
     * Returns true when the set of storages changed. Safe from any thread; the screens call it off the main thread.
     */
    @Synchronized fun refreshLocations(force: Boolean = false): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && !volumesDirty && volumes.isNotEmpty() && now - volumesStamp < VOLUMES_TTL_MS) return false
        val found = VolumeCatalog.detect(app)
        volumesStamp = now; volumesDirty = false
        val signature = found.joinToString("|") { "${it.id}:${it.dir.path}:${it.label}" }
        if (signature == volumesSignature && volumes.isNotEmpty()) return false
        volumesSignature = signature
        volumes = found
        val providers = found.map { v ->
            LocalStorageProvider(
                id = v.id, label = v.label, kind = if (v.primary) LocationKind.PHONE else LocationKind.REMOVABLE, root = v.dir,
                spaceOf = { VolumeCatalog.capacity(app, v) }
            )
        }
        registry.replacePrefix(VolumeCatalog.PHONE_ID, providers.filter { it.id == VolumeCatalog.PHONE_ID })
        registry.replacePrefix("vol:", providers.filter { it.id != VolumeCatalog.PHONE_ID })
        spaceCache.retain(found.map { it.id }.toSet())
        return true
    }

    /** [refreshLocations] off the main thread; the volume listeners are told on the main thread if the storages changed. */
    fun refreshLocationsAsync(force: Boolean = false) {
        spacePool.execute { try { if (refreshLocations(force)) main.post { volumeListeners.forEach { it() } } } catch (e: Exception) { Diag.log("storage", "re-reading the storages failed", e) } }
    }

    // ---- Getting ready in advance ---------------------------------------------------------------------------
    // A moment after the app opens, while the person is still looking at Home, the lists of pictures, videos, music and documents are read
    // and saved, the first screenfuls of their thumbnails are made, and the folders of connected devices are saved. Photos, an album or a
    // folder of another phone then opens from what is already here. One low-priority thread; nothing here is needed for the app to work.
    private val warmPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-warm", Thread.MIN_PRIORITY))
    @Volatile private var warmedAt = 0L
    @Volatile private var devicesWarmedAt = 0L

    private val warmTask = Runnable { warmUp() }

    /** [warmUp] a moment from now, so Home is on screen and drawn first. Calling it again before it runs just restarts the wait. */
    fun warmUpSoon() { main.removeCallbacks(warmTask); main.postDelayed(warmTask, 1200) }

    /** Reads, saves and pre-draws what the next screens will need. Does nothing again within [WARM_EVERY_MS] unless [force]. */
    fun warmUp(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && warmedAt != 0L && now - warmedAt < WARM_EVERY_MS) return
        warmedAt = now
        warmPool.execute {
            try {
                val mode = AccessProbe.mode(app)
                if (mode != AccessMode.NONE) warmCategories(mode)
                if (settings.syncMode == SyncMode.ALWAYS) warmDevices()
            } catch (e: Exception) { Diag.log("warm", "getting ready in advance failed", e) }
        }
    }

    /** Re-reads one category from the media index and keeps it. Returns the saved list and whether it differs from what was kept before. */
    fun refreshCategory(c: com.personalserver.app.storage.Category, verify: Boolean = false): Pair<com.personalserver.app.storage.IndexSnapshot, Boolean> {
        synchronized(categoryLocks.getOrPut(c.id) { Any() }) {
            // Two screens asking at the same moment (the warm-up and a screen opened a second after the app) read the media list once.
            categoryIndex.inMemory(c.id)?.let { recent ->
                if (!verify && android.os.SystemClock.elapsedRealtime() - (categoryReadAt[c.id] ?: 0L) < 3_000L) return recent to false
            }
            val items = categories.listRaw(c, verify = verify)
            val changed = categoryIndex.update(c.id, items)
            categoryReadAt[c.id] = android.os.SystemClock.elapsedRealtime()
            return categoryIndex.peek(c.id)!! to changed
        }
    }

    private val categoryLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val categoryReadAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** True when a saved list should be read again: Android reported a change in the media index since it was made, or it is a few minutes old. */
    fun categoryNeedsCheck(s: com.personalserver.app.storage.IndexSnapshot, now: Long = System.currentTimeMillis()): Boolean =
        s.builtAt <= mediaChangedAt || now - s.builtAt > CATEGORY_FRESH_MS

    private fun warmCategories(mode: AccessMode) {
        val density = app.resources.displayMetrics.density
        val groups = ArrayList<Pair<List<com.personalserver.app.storage.StorageItem>, Int>>()
        for (c in com.personalserver.app.storage.HomeCategories.ALL) {
            if (!com.personalserver.app.storage.AccessPolicy.canList(c, mode) || com.personalserver.app.storage.Categories.selection(c) == null) continue
            val snap = try { refreshCategory(c).first } catch (e: Exception) { Diag.log("warm", "${c.id} could not be read", e); continue }
            // The Gallery opens on its newest pictures and videos and, on its Albums tab, on the cover of each album: have those ready.
            if (c == com.personalserver.app.storage.Category.GALLERY) {
                groups += snap.items.take(160) to (128 * density).toInt()
                groups += com.personalserver.app.storage.Albums.group(snap.items).take(48).map { it.cover } to (160 * density).toInt()
            }
            // Music opens on its folders and a folder on its songs: the covers of the first songs of the first folders are made now, at the size the
            // song rows ask for, so they are on screen the moment a folder opens.
            if (c == com.personalserver.app.storage.Category.AUDIO) {
                val songs = snap.items
                val first = ArrayList<com.personalserver.app.storage.StorageItem>()
                for (folder in com.personalserver.app.storage.Albums.folders(songs).take(20)) first += com.personalserver.app.storage.Albums.inFolder(songs, folder.folder).take(8)
                if (first.isNotEmpty()) groups += first to (88 * density).toInt()
            }
        }
        if (groups.isNotEmpty()) thumbs.warmAll(groups, 420)
    }

    /** Saves the top folders of every connected paired device, so they show at once next time and still show when the device is away. */
    private fun warmDevices(onlyId: String? = null) {
        val hub = hubInstance ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (onlyId == null && devicesWarmedAt != 0L && now - devicesWarmedAt < DEVICE_WARM_EVERY_MS) return
        for (provider in registry.all().filter { it.kind == LocationKind.DEVICE && (onlyId == null || it.id == onlyId) }) {
            if (hub.linkState(provider.id.removePrefix(com.personalserver.app.device.RemoteDeviceProvider.PREFIX)) != com.personalserver.app.device.LinkState.CONNECTED) continue
            devicesWarmedAt = now     // only a device that was really reachable counts; one that connects later is still warmed
            try {
                val top = provider.listChildren("")
                listings.put(provider.id, "", provider.pathChain(""), top)
                for (storage in top.filter { it.isDirectory && !it.isHidden }.take(4)) {
                    val kids = provider.listChildren(storage.itemId)
                    listings.put(provider.id, storage.itemId, provider.pathChain(storage.itemId), kids)
                }
            } catch (e: Exception) { Diag.log("warm", "${provider.label}: its folders could not be saved in advance", e) }
        }
    }

    /** The recycle bin of the volume that holds [path], or null when the path is on none of them. */
    fun trashFor(path: String): TrashStore? {
        val owner = registry.localOwnerOf(path) ?: return null
        return TrashStore(java.io.File(owner.rootId))
    }

    fun allTrash(): List<Pair<VolumeInfo, TrashStore>> = volumes.map { it to TrashStore(it.dir) }

    companion object {
        /** How long a burst of media changes (a scan reports hundreds) is waited out before the screens are told. */
        const val MEDIA_SETTLE_MS = 800L
        /** How long the list of mounted storages is trusted without a broadcast from Android saying it changed. */
        const val VOLUMES_TTL_MS = 60_000L
        /** How often the lists and thumbnails are got ready in advance while the app stays open. */
        const val WARM_EVERY_MS = 5 * 60_000L
        /** A saved list younger than this, with no change reported since, is trusted without reading the media index again. */
        const val CATEGORY_FRESH_MS = 2 * 60_000L
        const val DEVICE_WARM_EVERY_MS = 3 * 60_000L
        /** A device that was synced less than this long ago is not synced again just because it showed up or the app was opened. */
        const val CATCH_UP_GAP_MS = 30_000L
        @Volatile private var instance: AppServices? = null
        fun get(context: Context): AppServices {
            instance?.let { return it }
            synchronized(this) {
                return instance ?: AppServices(context.applicationContext as Application).also { it.refreshLocations(); instance = it }
            }
        }
    }
}
