package com.filemanager.app.fm

import android.app.Activity
import android.widget.Toast
import com.filemanager.app.MenuAction
import com.filemanager.app.MenuGroup
import com.filemanager.app.R
import com.filemanager.app.drive.DriveProvider
import com.filemanager.app.storage.CancelToken
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.OfflineState
import com.filemanager.app.storage.StorageException
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.TransferKind
import com.filemanager.app.storage.TransferRequest

/** The extra rows of the selection bar's More menu that belong to Common Storage and Google Drive. */
object SelectionActions {

    fun build(activity: Activity, services: AppServices, items: List<StorageItem>, done: () -> Unit): List<MenuAction> {
        if (items.isEmpty()) return emptyList()
        val provider = services.registry.get(items.first().storageId) ?: return emptyList()
        val rows = ArrayList<MenuAction>()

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

        // Keep offline / remove the offline copy: Google Drive files only.
        if (provider.kind == LocationKind.DRIVE && provider is DriveProvider) {
            val files = items.filter { !it.isDirectory }
            if (files.isNotEmpty()) {
                val allKept = files.all { it.offlineState == OfflineState.PINNED }
                if (allKept) rows += MenuAction("unpin", "Remove offline copy", R.drawable.ic_offline_pin, MenuGroup.FILE) {
                    services.inBackground { files.forEach { provider.unpin(it.itemId) }; services.main.post { Toast.makeText(activity, "Removed from this phone", Toast.LENGTH_SHORT).show(); done() } }
                } else rows += MenuAction("pin", "Keep offline", R.drawable.ic_offline_pin, MenuGroup.FILE, subtitle = "Opens without internet") {
                    Toast.makeText(activity, "Downloading…", Toast.LENGTH_SHORT).show()
                    services.inBackground {
                        var failed: String? = null
                        for (f in files) {
                            if (f.offlineState == OfflineState.PINNED) continue
                            try { provider.pin(f.itemId, CancelToken()) } catch (e: StorageException) { failed = e.message; break }
                        }
                        services.main.post { Toast.makeText(activity, failed ?: "Available offline", Toast.LENGTH_SHORT).show(); done() }
                    }
                }
            }
        }
        return rows
    }
}
