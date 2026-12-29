package com.filemanager.app.fm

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
import com.filemanager.app.commonstorage.CommonEngine
import com.filemanager.app.commonstorage.CommonStorageProvider
import com.filemanager.app.commonstorage.CsHandler
import com.filemanager.app.commonstorage.FileMetaStore
import com.filemanager.app.device.Crypto
import com.filemanager.app.device.StringTrustStore
import com.filemanager.app.device.TrustStore
import com.filemanager.app.hub.CommonStorage
import com.filemanager.app.hub.DeviceHub
import com.filemanager.app.hub.DriveAccounts
import com.filemanager.app.hub.Diag
import com.filemanager.app.hub.KeystoreSigner
import com.filemanager.app.hub.NsdDirectory
import com.filemanager.app.hub.SyncScheduler
import com.filemanager.app.storage.AccessMode
import com.filemanager.app.storage.FmSettings
import com.filemanager.app.storage.KeyValueStore
import com.filemanager.app.storage.ListingCache
import com.filemanager.app.storage.LocalStorageProvider
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.StorageRegistry
import com.filemanager.app.storage.TransferManager
import com.filemanager.app.storage.TrashStore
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
    val settings = FmSettings(PrefsStore(app.getSharedPreferences("file_manager", Context.MODE_PRIVATE)))
    val registry = StorageRegistry()
    /** The private vault: its encrypted files live in filesDir/vault; the copies decrypted for a viewer in cacheDir/vault-open (wiped when it locks). */
    val vault = com.filemanager.app.vault.VaultSession(com.filemanager.app.vault.VaultStore(File(app.filesDir, "vault")), File(app.cacheDir, "vault-open"))
    private val vaultProvider = com.filemanager.app.vault.VaultProvider(vault)
    /** Saved audio and video playlists. */
    val playlists = com.filemanager.app.playlist.PlaylistStore(File(app.filesDir, "playlists.bin"))
    val vaultAutoLock = com.filemanager.app.vault.VaultAutoLock({ vault.lock() }, { settings.vaultLockAfter.ms }, schedule = { ms, action ->
        val run = Runnable { action() }
        main.postDelayed(run, ms)
        ({ main.removeCallbacks(run) })
    })

    /** Shows the vault among the storages (once it exists). */
    fun registerVault() { if (vault.exists()) registry.register(vaultProvider) }

    /** Removes the vault from the storages and forgets it: its keys, names and files are deleted. */
    fun deleteVault() {
        vault.lock(force = true)
        registry.unregister(com.filemanager.app.vault.VaultProvider.ID)
        vault.store.destroy()
        com.filemanager.app.vault.VaultDeviceKey.delete()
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
    /** Tells a copy that lost its connection when the network is back (see [com.filemanager.app.storage.ResumableInput]). */
    val network = ConnectivityWait(app)
    /** A copy or move into or out of the private vault keeps the vault's key until it is over, so locking the vault never cuts a transfer short. */
    val transfers = TransferManager(
        Executors.newSingleThreadExecutor(SafeThreads.factory("uv-transfers")), network,
        guard = { provider -> if (provider.kind == LocationKind.VAULT) vault.hold() else null }
    ) { run -> main.post(run) }
    val thumbs = ThumbLoader(app) { registry.get(it) }
    /** Folder listings of paired devices and Drive as they were last seen, so those folders can still be browsed when the location is out of reach. */
    /** Hands videos and songs of other phones and of Drive to the players as local addresses (see StreamOpen). */
    val streams = com.filemanager.app.io.StreamServer(log = { Diag.log("stream", it) })
    val listings = ListingCache(File(app.filesDir, "listings"))
    /** What the person chose to keep on this phone from other devices and Google Drive ("Save offline"). Never trimmed by the app. */
    val offline = com.filemanager.app.storage.OfflineStore(File(app.filesDir, "offline"))
    val categories = CategoryRepository(app, registry)
    /** The files of each category as they were last read, kept in memory and on disk (see [CategoryIndex]). */
    val categoryIndex = com.filemanager.app.storage.CategoryIndex(File(app.filesDir, "index")) { id ->
        (registry.get(id) as? LocalStorageProvider)?.let { p ->
            com.filemanager.app.storage.CategoryIndex.Owner(p.rootId, p.label, p.getItem(p.rootId)?.capabilities ?: com.filemanager.app.storage.Capabilities.READ_ONLY)
        }
    }
    @Volatile var volumes: List<VolumeInfo> = emptyList()
        private set

    // ---- Storage volumes and their sizes ------------------------------------------------------------------
    // Sizes are read all at once with a time limit (a stuck SD card must not hold up the phone's own storage), the last known size of each is
    // kept on disk so Home has numbers the moment it opens, and the volumes are re-read when Android says one was mounted or removed, not on
    // every resume.
    private val spacePool = Executors.newCachedThreadPool(SafeThreads.factory("uv-space"))
    val spaceCache = com.filemanager.app.storage.SpaceCache(PrefsStore(app.getSharedPreferences("space", Context.MODE_PRIVATE)))
    val space = SpaceReader(spaceCache, spacePool, { v -> VolumeCatalog.capacity(app, v) })
    @Volatile private var volumesStamp = 0L
    @Volatile private var volumesDirty = true
    private var volumesSignature = ""
    private val volumeListeners = CopyOnWriteArrayList<() -> Unit>()
    /** When the media index last changed (a picture was taken, a file was added or deleted): Home's counts older than this are out of date. */
    @Volatile var mediaChangedAt = 0L
        private set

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
                override fun onChange(selfChange: Boolean) { mediaChangedAt = System.currentTimeMillis() }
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
    private val syncTimer = ScheduledThreadPoolExecutor(1, SafeThreads.factory("uv-sync-timer"))
    @Volatile private var syncQueued = false
    @Volatile private var hubInstance: DeviceHub? = null
    // Common Storage syncs all the time: every 45 seconds while it is on and has a device to sync with, and (see syncSoon) shortly after any change.
    init { syncTimer.scheduleWithFixedDelay({ autoSync() }, 30, 45, TimeUnit.SECONDS) }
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
                hostTrash = com.filemanager.app.device.HostTrash { _, item ->
                    val bin = trashFor(item.itemId)
                    if (bin == null) false else { bin.trash(java.io.File(item.itemId)); true }
                }
            )
            hub.addListener {
                // A device that just connected: save its top folders now, not at the next resume.
                warmPool.execute { try { warmDevices() } catch (e: Exception) { Diag.log("warm", "saving a device's folders failed", e) } }
                try { SyncScheduler.update(app, hub) } catch (e: Exception) { Diag.log("hub", "background sync could not be scheduled", e) }
                // Pairing, turning Common Storage on or off or sharing on or off changes what must keep running: discovery, and the service with its notification.
                applyVisibility()
                if (synchronized(hubLock) { visibleScreens > 0 }) try { com.filemanager.app.hub.HostService.sync(app, hub.backgroundWanted) } catch (e: Exception) { Diag.log("hub", "the background service could not be started", e) }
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
            File(com.filemanager.app.storage.LocalStorageProvider.internalDir(phone.dir), "CommonStorage"), TrashStore(phone.dir), selfId, Build.MODEL,
            FileMetaStore(File(app.filesDir, "commonstorage/meta.tsv").apply { parentFile?.mkdirs() })
        )
        val provider = CommonStorageProvider(engine, { trust.all().filter { it.commonStorage }.map { it.deviceId }.toSet() }, onChanged = { syncSoon() })
        return CommonStorage(engine, provider, CsHandler(engine, trust) { hubInstance?.commonEnabled == true })
    }

    /** Deletes this phone's copy of Common Storage and everything the engine remembers about it, without telling other devices anything. */
    fun removeCommonCopy() {
        val hub = ensureHub()
        hub.commonEnabled = false
        hub.forgetCommon()
        volumes.firstOrNull { it.primary }?.let {
            File(com.filemanager.app.storage.LocalStorageProvider.internalDir(it.dir), "CommonStorage").deleteRecursively()
            File(File(it.dir, com.filemanager.app.storage.LocalStorageProvider.LEGACY_INTERNAL_DIR), "CommonStorage").deleteRecursively()
        }
        File(app.filesDir, "commonstorage").deleteRecursively()
    }

    private fun autoSync() {
        try {
            val hub = hubInstance ?: return
            if (!hub.keepsSyncing || !LocalNetwork.granted(app)) return
            hub.syncNow()
        } catch (e: Exception) { Diag.log("sync", "an automatic sync failed", e) }
    }

    /** Syncs shortly after a change made in the app, once, however many changes come in a burst. */
    fun syncSoon() {
        if (syncQueued) return
        syncQueued = true
        syncTimer.schedule({
            syncQueued = false
            try { hubInstance?.takeIf { it.commonEnabled && LocalNetwork.granted(app) }?.syncNow() } catch (_: Exception) { }
        }, 5, TimeUnit.SECONDS)
    }

    private var visibleScreens = 0
    private var discoveryHeld = false
    private val bg = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-hub-bg"))

    /** Called as the screens start and stop: discovery and hosting for Common Storage only run while one is showing. */
    fun screenVisible(visible: Boolean) {
        synchronized(hubLock) { visibleScreens = (visibleScreens + if (visible) 1 else -1).coerceAtLeast(0) }
        applyVisibility()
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
                warmDevices()
            } catch (e: Exception) { Diag.log("warm", "getting ready in advance failed", e) }
        }
    }

    /** Re-reads one category from the media index and keeps it. Returns the saved list and whether it differs from what was kept before. */
    fun refreshCategory(c: com.filemanager.app.storage.Category, verify: Boolean = false): Pair<com.filemanager.app.storage.IndexSnapshot, Boolean> {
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
    fun categoryNeedsCheck(s: com.filemanager.app.storage.IndexSnapshot, now: Long = System.currentTimeMillis()): Boolean =
        s.builtAt <= mediaChangedAt || now - s.builtAt > CATEGORY_FRESH_MS

    private fun warmCategories(mode: AccessMode) {
        val density = app.resources.displayMetrics.density
        val groups = ArrayList<Pair<List<com.filemanager.app.storage.StorageItem>, Int>>()
        for (c in com.filemanager.app.storage.HomeCategories.ALL) {
            if (!com.filemanager.app.storage.AccessPolicy.canList(c, mode) || com.filemanager.app.storage.Categories.selection(c) == null) continue
            val snap = try { refreshCategory(c).first } catch (e: Exception) { Diag.log("warm", "${c.id} could not be read", e); continue }
            // The Gallery opens on its newest pictures and videos and, on its Albums tab, on the cover of each album: have those ready.
            if (c == com.filemanager.app.storage.Category.GALLERY) {
                groups += snap.items.take(160) to (128 * density).toInt()
                groups += com.filemanager.app.storage.Albums.group(snap.items).take(48).map { it.cover } to (160 * density).toInt()
            }
            // Music opens on its folders and a folder on its songs: the covers of the first songs of the first folders are made now, at the size the
            // song rows ask for, so they are on screen the moment a folder opens.
            if (c == com.filemanager.app.storage.Category.AUDIO) {
                val songs = snap.items
                val first = ArrayList<com.filemanager.app.storage.StorageItem>()
                for (folder in com.filemanager.app.storage.Albums.folders(songs).take(20)) first += com.filemanager.app.storage.Albums.inFolder(songs, folder.folder).take(8)
                if (first.isNotEmpty()) groups += first to (88 * density).toInt()
            }
        }
        if (groups.isNotEmpty()) thumbs.warmAll(groups, 420)
    }

    /** Saves the top folders of every connected paired device, so they show at once next time and still show when the device is away. */
    private fun warmDevices() {
        val hub = hubInstance ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (devicesWarmedAt != 0L && now - devicesWarmedAt < DEVICE_WARM_EVERY_MS) return
        for (provider in registry.all().filter { it.kind == LocationKind.DEVICE }) {
            if (hub.linkState(provider.id.removePrefix(com.filemanager.app.device.RemoteDeviceProvider.PREFIX)) != com.filemanager.app.device.LinkState.CONNECTED) continue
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
        /** How long the list of mounted storages is trusted without a broadcast from Android saying it changed. */
        const val VOLUMES_TTL_MS = 60_000L
        /** How often the lists and thumbnails are got ready in advance while the app stays open. */
        const val WARM_EVERY_MS = 5 * 60_000L
        /** A saved list younger than this, with no change reported since, is trusted without reading the media index again. */
        const val CATEGORY_FRESH_MS = 2 * 60_000L
        const val DEVICE_WARM_EVERY_MS = 3 * 60_000L
        @Volatile private var instance: AppServices? = null
        fun get(context: Context): AppServices {
            instance?.let { return it }
            synchronized(this) {
                return instance ?: AppServices(context.applicationContext as Application).also { it.refreshLocations(); instance = it }
            }
        }
    }
}
