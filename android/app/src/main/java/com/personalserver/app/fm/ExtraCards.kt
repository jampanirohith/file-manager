package com.personalserver.app.fm

import android.app.Activity
import android.text.format.DateUtils
import com.personalserver.app.R
import com.personalserver.app.ViewerUi
import com.personalserver.app.device.LinkState
import com.personalserver.app.hub.DeviceHub
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.StorageInfo

/**
 * The Home cards that go under "Other storage and devices": Common Storage, a card for each Google account and one for each paired
 * device. Adding any of them is the single "Add storage" button on Home, not a card here. What is slow
 * to find out (a Drive quota, whether a phone is reachable, the size of Common Storage) is fetched in the background by [refresh]
 * and kept here; [cards] only reads it, so Home never waits for the network.
 */
class ExtraCards(
    private val activity: Activity,
    private val services: AppServices,
    private val actions: Actions,
    private val onChange: () -> Unit
) {
    interface Actions {
        fun addDevice()
        fun addDrive()
        fun openLocation(storageId: String)
        fun setupCommon()
        fun lockVault()
        fun syncNow()
    }

    // Google account sizes start from the last ones seen, so a card shows its numbers the moment Home opens and corrects them later.
    private val drive = HashMap<String, StorageInfo?>().apply { for (e in services.drive.emails()) services.spaceCache.get(com.personalserver.app.drive.DriveProvider.idFor(e))?.let { put(e, it) } }
    @Volatile private var commonBytes = -1L
    @Volatile private var commonAt = 0L
    @Volatile private var driveAt = 0L
    @Volatile private var lastProbe = 0L
    @Volatile private var syncing = false
    private var attached: DeviceHub? = null
    private val listener: () -> Unit = { onChange() }

    /** Drive quotas are fetched on their own thread: a slow or failing Google account must not hold up the paired devices, nor the other way round. */
    private val driveIo = java.util.concurrent.Executors.newSingleThreadExecutor(SafeThreads.factory("uv-drive-about"))

    /**
     * Checking which devices answer can take twelve seconds when one is off, and adding up Common Storage reads every file it holds. Both
     * run here, on their own thread: on the shared background thread they held up everything queued behind them (opening the hub, the
     * listener, the sharing notification).
     */
    private val probeIo = java.util.concurrent.Executors.newSingleThreadExecutor(SafeThreads.factory("uv-device-probe"))

    fun refresh(force: Boolean = false) {
        val now = System.currentTimeMillis()
        // A Google account's quota changes slowly: asked again after five minutes, or when asked for explicitly or never answered yet.
        val unanswered = services.drive.emails().any { e -> synchronized(drive) { !drive.containsKey(e) } }
        if (force || unanswered || now - driveAt > DRIVE_FRESH_MS) {
            driveAt = now
            try { driveIo.execute {
                for (e in services.drive.emails()) {
                    val d = services.drive.provider(e) ?: continue
                    val info = try {
                        d.about().let { StorageInfo(it.limit, if (it.limit >= 0) (it.limit - it.usage).coerceAtLeast(0) else -1L) }
                    } catch (x: Exception) { Diag.log("drive", "could not read the storage size of an account: ${x.message ?: x.javaClass.simpleName}", x); null }
                    // A failed read keeps the last size that was known instead of replacing it with nothing.
                    synchronized(drive) { if (info != null || !drive.containsKey(e)) drive[e] = info }
                    if (info != null && info.total > 0) services.spaceCache.put(com.personalserver.app.drive.DriveProvider.idFor(e), info)
                }
                services.main.post { if (!activity.isFinishing) onChange() }
            } } catch (_: java.util.concurrent.RejectedExecutionException) { /* the screen is gone */ }
        }
        services.inBackground {
            val hub = services.ensureHub()
            if (attached == null) { hub.addListener(listener); attached = hub }
        }
        try { probeIo.execute {
            val hub = services.ensureHub()
            val at = System.currentTimeMillis()
            if (force || at - commonAt > COMMON_FRESH_MS) {
                commonAt = at
                commonBytes = hub.commonStorage?.engine?.snapshot()?.filter { !it.deleted && !it.isDir }?.sumOf { it.size } ?: -1L
            }
            if (LocalNetwork.granted(activity) && (force || at - lastProbe > 15_000) && hub.devices().isNotEmpty()) {
                lastProbe = at
                hub.probeAll()
            }
            services.main.post { if (!activity.isFinishing) onChange() }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { /* the screen is gone */ }
    }

    fun detach() { attached?.removeListener(listener); attached = null; driveIo.shutdown(); probeIo.shutdown() }

    private companion object {
        const val DRIVE_FRESH_MS = 5 * 60_000L
        const val COMMON_FRESH_MS = 30_000L
    }

    fun setSyncing(on: Boolean) { syncing = on }

    /** Called on the main thread each time Home renders. */
    fun cards(): List<HomeCardModel> {
        val hub = services.hubOrNull
        val out = ArrayList<HomeCardModel>()

        // The private vault: always offered, so it can be set up from here. Locked, it shows only that; the number of files is not revealed.
        run {
            val vault = services.vault
            val label = "Private vault"
            val open = { actions.openLocation(com.personalserver.app.vault.VaultProvider.ID) }
            out += when {
                !vault.exists() -> HomeCardModel(com.personalserver.app.vault.VaultProvider.ID, label, R.drawable.ic_lock, "Set up", status = "Not set up", onClick = open)
                vault.isUnlocked -> HomeCardModel(
                    com.personalserver.app.vault.VaultProvider.ID, label, R.drawable.ic_unlock, "Open", status = "Unlocked", onClick = open,
                    onLongClick = { actions.lockVault() }
                )
                else -> HomeCardModel(com.personalserver.app.vault.VaultProvider.ID, label, R.drawable.ic_lock, "Locked", status = "Tap to unlock", onClick = open)
            }
        }

        // Common Storage
        out += when {
            hub == null || !hub.commonEnabled -> HomeCardModel("common", "Common Storage", R.drawable.ic_common, "Off", status = "Tap to set up", onClick = { actions.setupCommon() })
            hub.commonStorage == null -> HomeCardModel("common", "Common Storage", R.drawable.ic_common, "Needs access", status = "Allow all files access", onClick = { CommonSetup.needAccess(activity) })
            else -> {
                val peers = hub.syncPeers().size
                val status = when {
                    syncing -> "Syncing…"
                    peers == 0 -> "Add a device to sync"
                    hub.lastSyncAt > 0 -> "Synced " + if (SyncText.isJustNow(hub.lastSyncAt, System.currentTimeMillis())) "just now" else DateUtils.getRelativeTimeSpanString(hub.lastSyncAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    else -> "Waiting for a device"
                }
                HomeCardModel(
                    "common", "Common Storage", R.drawable.ic_common, if (commonBytes >= 0) PathUtil.formatCapacity(commonBytes) else "…",
                    status = status, onClick = { actions.openLocation("common") },
                    onLongClick = { PinActions.storageOptions(activity, "common", "Common Storage", { actions.openLocation("common") }, listOf(ViewerUi.OptionRow("Sync now", "Copy changes between your devices", R.drawable.ic_reload) { actions.syncNow() })) }
                )
            }
        }

        // Google Drive: one card per account, named by its address, so several accounts can be told apart at a glance.
        for (e in services.drive.emails()) {
            val id = com.personalserver.app.drive.DriveProvider.idFor(e)
            val info = synchronized(drive) { drive[e] }
            val known = synchronized(drive) { drive.containsKey(e) }
            val manage = {
                PinActions.storageOptions(activity, id, e, { actions.openLocation(id) },
                    listOf(ViewerUi.OptionRow("Manage account", "Offline copies, sign out", R.drawable.ic_settings) { DeviceDialogs.manageDrive(activity, services, e) { refresh(true) } }))
            }
            out += if (info != null && info.total > 0) HomeCardModel(
                id, e, R.drawable.ic_cloud, PathUtil.formatCapacity(info.used), "| " + PathUtil.formatCapacity(info.total), info.usedFraction,
                status = "Google Drive", onClick = { actions.openLocation(id) }, onLongClick = manage
            ) else HomeCardModel(
                id, e, R.drawable.ic_cloud, if (info == null && known) "Open" else "…", status = "Google Drive",
                onClick = { actions.openLocation(id) }, onLongClick = manage
            )
        }

        // Paired devices
        for (d in hub?.devices().orEmpty()) {
            val state = hub!!.linkState(d.deviceId)
            val (primary, status) = when (state) {
                LinkState.CONNECTED -> "Connected" to "Tap to browse"
                LinkState.UNREACHABLE -> "Not reachable" to (if (hub.lastProblem(d.deviceId)?.startsWith("Not found") == true) "Open Personal Server on it" else "Needs the same Wi-Fi")
                LinkState.CONNECTING -> "Connecting…" to null
                LinkState.UNKNOWN -> "Paired" to "Tap to browse"
            }
            out += HomeCardModel(
                "dev:${d.deviceId}", d.name, R.drawable.ic_phone, primary, status = status,
                onClick = { actions.openLocation("dev:${d.deviceId}") },
                onLongClick = {
                    PinActions.storageOptions(activity, "dev:${d.deviceId}", d.name, { actions.openLocation("dev:${d.deviceId}") },
                        listOf(ViewerUi.OptionRow("Manage device", "Rename, sharing, remove", R.drawable.ic_settings) { DeviceDialogs.manage(activity, services, d) { refresh(true); onChange() } }))
                }
            )
        }

        return out
    }
}
