package com.filemanager.app.fm

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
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
    val transfers = TransferManager(Executors.newSingleThreadExecutor(SafeThreads.factory("uv-transfers"))) { run -> main.post(run) }
    val thumbs = ThumbLoader(app) { registry.get(it) }
    /** Folder listings of paired devices and Drive as they were last seen, so those folders can still be browsed when the location is out of reach. */
    /** Hands videos and songs of other phones and of Drive to the players as local addresses (see StreamOpen). */
    val streams = com.filemanager.app.io.StreamServer(log = { Diag.log("stream", it) })
    val listings = ListingCache(File(app.filesDir, "listings"))
    val categories = CategoryRepository(app, registry)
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
            if (gone.isNotEmpty()) inBackground { gone.forEach { listings.forget(it) } }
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
    val drive = DriveAccounts(app, registry, hubPrefs) { settings.syncOnMobileData }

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
                thumbMaker = ThumbEncoder()
            )
            hub.addListener {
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
            File(phone.dir, ".UniversalFiles/CommonStorage"), TrashStore(phone.dir), selfId, Build.MODEL,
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
        volumes.firstOrNull { it.primary }?.let { File(it.dir, ".UniversalFiles/CommonStorage").deleteRecursively() }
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

    /** The recycle bin of the volume that holds [path], or null when the path is on none of them. */
    fun trashFor(path: String): TrashStore? {
        val owner = registry.localOwnerOf(path) ?: return null
        return TrashStore(java.io.File(owner.rootId))
    }

    fun allTrash(): List<Pair<VolumeInfo, TrashStore>> = volumes.map { it to TrashStore(it.dir) }

    companion object {
        /** How long the list of mounted storages is trusted without a broadcast from Android saying it changed. */
        const val VOLUMES_TTL_MS = 60_000L
        @Volatile private var instance: AppServices? = null
        fun get(context: Context): AppServices {
            instance?.let { return it }
            synchronized(this) {
                return instance ?: AppServices(context.applicationContext as Application).also { it.refreshLocations(); instance = it }
            }
        }
    }
}
