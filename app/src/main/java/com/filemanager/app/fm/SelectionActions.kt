package com.filemanager.app.fm

import android.app.Activity
import android.widget.Toast
import com.filemanager.app.MenuAction
import com.filemanager.app.MenuGroup
import com.filemanager.app.R
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.TransferKind
import com.filemanager.app.storage.TransferRequest

/** The extra rows of the selection bar's More menu that belong to Common Storage and Google Drive. */
object SelectionActions {

    fun build(activity: Activity, services: AppServices, items: List<StorageItem>, done: () -> Unit, chainIds: List<String> = emptyList()): List<MenuAction> {
        if (items.isEmpty()) return emptyList()
        val provider = services.registry.get(items.first().storageId) ?: return emptyList()
        val rows = ArrayList<MenuAction>()
        rows += PinActions.menuRows(activity, services, items, done)

        // Add to Common Storage: a copy goes into the shared folder; the original stays where it is.
        if (provider.kind != LocationKind.COMMON && items.none { it.isHidden && it.isDirectory && it.name == ".UniversalFiles" }) {
            val hub = services.hubOrNull
            val common = hub?.commonStorage
            rows += MenuAction("add_common", "Add to Common Storage", R.drawable.ic_common, MenuGroup.FILE, subtitle = "Keeps a copy on all your devices") {
                if (hub == null || !hub.commonEnabled) {
                    FmDialogs.confirm(activity, "Set up Common Storage?", "One shared folder that is copied between your own phones and stays available offline on each. Turn it on, then choose Add to Common Storage again.", "Turn on") {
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

        rows += offlineRows(activity, services, items, done, chainIds)
        return rows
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
            rows += MenuAction("offline_update", "Update offline copy", R.drawable.ic_offline_pin, MenuGroup.FILE, subtitle = "Fetches what changed on ${provider.label}") {
                run(TransferKind.OFFLINE_SAVE, "Updating $subject…")
            }
            rows += MenuAction("offline_remove", "Remove offline copy", R.drawable.ic_delete, MenuGroup.FILE, subtitle = "Frees the space on this phone") {
                FmDialogs.confirm(activity, "Remove the offline copy?", "$subject will no longer open without a connection to ${provider.label}. The original is not touched.", "Remove") {
                    run(TransferKind.OFFLINE_REMOVE, "Removing the offline copy…")
                }
            }
        } else {
            rows += MenuAction("offline_save", "Save offline", R.drawable.ic_offline_pin, MenuGroup.FILE,
                subtitle = if (items.any { it.isDirectory }) "Keeps the folder and its files on this phone" else "Opens without a connection") {
                run(TransferKind.OFFLINE_SAVE, "Saving $subject offline…")
            }
        }
        return rows
    }
}
