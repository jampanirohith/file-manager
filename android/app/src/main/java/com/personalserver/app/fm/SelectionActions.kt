package com.personalserver.app.fm

import android.app.Activity
import android.widget.Toast
import com.personalserver.app.MenuAction
import com.personalserver.app.MenuGroup
import com.personalserver.app.R
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.TransferKind
import com.personalserver.app.storage.TransferRequest

/** The extra rows of the selection bar's More menu that belong to Common Storage and Google Drive. */
object SelectionActions {

    fun build(activity: Activity, services: AppServices, items: List<StorageItem>, done: () -> Unit, chainIds: List<String> = emptyList(), vaultGate: VaultGate? = null): List<MenuAction> {
        if (items.isEmpty()) return emptyList()
        val provider = services.registry.get(items.first().storageId) ?: return emptyList()
        val rows = ArrayList<MenuAction>()

        // Add to Common Storage: a copy goes into the shared folder; the original stays where it is.
        if (provider.kind != LocationKind.COMMON && items.none { it.isHidden && it.isDirectory && com.personalserver.app.storage.LocalStorageProvider.isInternalName(it.name) }) {
            val hub = services.hubOrNull
            val common = hub?.commonStorage
            rows += MenuAction("add_common", "Add to Common Storage", R.drawable.ic_common, MenuGroup.FILE) {
                if (hub == null || !hub.commonEnabled) {
                    FmDialogs.confirm(activity, "Set up Common Storage?", "Turn it on, then choose Add to Common Storage again.", "Turn on") {
                        CommonSetup.turnOn(activity, services)
                    }
                } else if (common == null) CommonSetup.needAccess(activity)
                else {
                    val id = services.transfers.submit(TransferRequest(TransferKind.COPY, provider, items, common.provider, common.provider.rootId))
                    TransferService.start(activity)
                    Toast.makeText(activity, "Copying to Common Storage…", Toast.LENGTH_SHORT).show()
                    done()
                }
            }
        }

        // Move to the private vault: encrypted copies go in and the originals are removed once each one is safely stored.
        if (vaultGate != null && provider.kind != LocationKind.VAULT) {
            rows += MenuAction("to_vault", "Move to private vault", R.drawable.ic_lock, MenuGroup.FILE) {
                vaultGate.open {
                    val vault = services.registry.get(com.personalserver.app.vault.VaultProvider.ID)
                    if (vault == null) Toast.makeText(activity, "The private vault isn't available", Toast.LENGTH_SHORT).show()
                    else {
                        services.transfers.submit(TransferRequest(TransferKind.MOVE, provider, items, vault, vault.rootId))
                        TransferService.start(activity)
                        Toast.makeText(activity, "Moving to the private vault…", Toast.LENGTH_SHORT).show()
                        done()
                        // The vault locks again at once; the move keeps the key until the last file is stored.
                        services.vault.lock(); vaultGate.applySecureFlag()
                    }
                }
            }
        }

        rows += playlistRows(activity, services, provider, items, done)

        rows += offlineRows(activity, services, items, done, chainIds)
        // Home screen and widget last: they put a shortcut to the item, they do not do anything to it.
        rows += PinActions.menuRows(activity, services, items, done)
        return rows
    }

    /**
     * Playlists, for music and videos on this phone: play what is selected (files, or the music or videos inside folders) straight away,
     * add it to a saved playlist, or make a playlist that follows a selected folder. Nothing is shown for a selection with no music or video.
     */
    private fun playlistRows(activity: Activity, services: AppServices, provider: com.personalserver.app.storage.StorageProvider, items: List<StorageItem>, done: () -> Unit): List<MenuAction> {
        if (provider.kind == LocationKind.VAULT) return emptyList()
        val files = items.mapNotNull { provider.localFile(it.itemId) }
        if (files.isEmpty() || files.size != items.size) return emptyList()
        // A cheap check first: a selected file by its name, a selected folder is looked into only when the row is used.
        val hasMedia = files.any { it.isDirectory || com.personalserver.app.playlist.PlaylistLogic.kindOf(it.name) != null }
        if (!hasMedia) return emptyList()
        val out = ArrayList<MenuAction>()
        fun withKind(then: (com.personalserver.app.playlist.MediaKind, List<java.io.File>) -> Unit) {
            Thread({
                val kinds = com.personalserver.app.playlist.PlaylistLogic.kindsIn(files)
                activity.runOnUiThread {
                    if (activity.isFinishing) return@runOnUiThread
                    com.personalserver.app.playlist.PlaylistDialogs.chooseKind(activity, kinds) { kind ->
                        Thread({
                            val found = com.personalserver.app.playlist.PlaylistLogic.expand(files, kind)
                            activity.runOnUiThread { if (!activity.isFinishing) { if (found.isEmpty()) Toast.makeText(activity, "Nothing to play", Toast.LENGTH_SHORT).show() else then(kind, found) } }
                        }, "uv-playlist-expand").start()
                    }
                }
            }, "uv-playlist-kinds").start()
        }
        out += MenuAction("play_list", "Play as playlist", R.drawable.ic_play, MenuGroup.FILE) {
            withKind { kind, found ->
                val playlist = com.personalserver.app.playlist.Playlist("", "Selection", kind, com.personalserver.app.playlist.PlaylistLogic.entriesOf(found))
                com.personalserver.app.playlist.PlaylistPlayer.play(activity, playlist) { Toast.makeText(activity, it, Toast.LENGTH_SHORT).show() }
                done()
            }
        }
        out += MenuAction("add_playlist", "Add to playlist…", R.drawable.ic_queue_add, MenuGroup.FILE) {
            withKind { kind, found ->
                com.personalserver.app.playlist.PlaylistDialogs.addTo(activity, found, kind, if (items.size == 1) items[0].name.substringBeforeLast('.') else "Playlist") { message -> Toast.makeText(activity, message, Toast.LENGTH_SHORT).show(); done() }
            }
        }
        val folder = files.singleOrNull()?.takeIf { it.isDirectory }
        if (folder != null) out += MenuAction("follow_folder", "Playlist that follows this folder", R.drawable.ic_folder_open, MenuGroup.FILE) {
            withKind { kind, _ -> com.personalserver.app.playlist.PlaylistDialogs.followFolder(activity, folder, kind) { message -> Toast.makeText(activity, message, Toast.LENGTH_SHORT).show(); done() } }
        }
        return out
    }

    /**
     * "Save offline" for files and folders of another device or of Google Drive: a copy is kept on this phone, folders with everything
     * inside them, so it opens and can be browsed with no connection to that device and no internet. The copy is made by the transfer
     * queue, so it shows progress, can be cancelled and goes on while the app is in the background. Saving again updates what changed.
     * [chainIds] are the folders from the root down to the one that holds [items] (so a file inside a saved folder is known to be saved).
     */
    fun offlineRows(activity: Activity, services: AppServices, items: List<StorageItem>, done: () -> Unit, chainIds: List<String> = emptyList()): List<MenuAction> {
        if (items.isEmpty()) return emptyList()
        val provider = services.registry.get(items.first().storageId) ?: return emptyList()
        if (provider.kind != LocationKind.DEVICE && provider.kind != LocationKind.DRIVE) return emptyList()
        if (items.any { it.storageId != provider.id }) return emptyList()
        // Google Drive's own documents (Docs, Sheets) are saved in the format they are opened in; nothing to hide here.
        val store = services.offline
        val allSaved = store.allSaved(provider.id, chainIds, items)
        val rows = ArrayList<MenuAction>()
        val subject = if (items.size == 1) "\"${items[0].name}\"" else "${items.size} items"
        fun run(kind: TransferKind, toast: String) {
            services.transfers.submit(TransferRequest(kind, provider, items, offline = store))
            if (kind == TransferKind.OFFLINE_SAVE) TransferService.start(activity)
            Toast.makeText(activity, toast, Toast.LENGTH_SHORT).show()
            done()
        }
        if (allSaved) {
            rows += MenuAction("offline_update", "Update offline copy", R.drawable.ic_offline_pin, MenuGroup.FILE) {
                run(TransferKind.OFFLINE_SAVE, "Updating $subject…")
            }
            rows += MenuAction("offline_remove", "Remove offline copy", R.drawable.ic_delete, MenuGroup.FILE) {
                FmDialogs.confirm(activity, "Remove the offline copy?", "$subject will no longer open without a connection to ${provider.label}. The original is not touched.", "Remove") {
                    run(TransferKind.OFFLINE_REMOVE, "Removing the offline copy…")
                }
            }
        } else {
            rows += MenuAction("offline_save", "Save offline", R.drawable.ic_offline_pin, MenuGroup.FILE) {
                run(TransferKind.OFFLINE_SAVE, "Saving $subject offline…")
            }
        }
        return rows
    }
}
