package com.personalserver.app.fm

import android.app.Activity
import android.widget.Toast
import com.personalserver.app.ViewerUi
import com.personalserver.app.device.TrustedDevice

/** What can be done with a paired device or a Google account, from Home or Settings. */
object DeviceDialogs {

    fun manage(activity: Activity, services: AppServices, device: TrustedDevice, onChanged: () -> Unit) {
        val hub = services.hubOrNull ?: return
        val current = hub.devices().firstOrNull { it.deviceId == device.deviceId } ?: return
        val options = listOf(
            ViewerUi.ChoiceOption("Rename"),
            ViewerUi.ChoiceOption(if (current.commonStorage) "Stop sharing Common Storage" else "Share Common Storage", detail = if (current.commonStorage) "Shared" else "Not shared"),
            ViewerUi.ChoiceOption(
                if (current.mayChange) "Stop allowing changes" else "Allow changes",
                detail = if (current.mayChange) "Can change files" else "View and copy only"
            ),
            ViewerUi.ChoiceOption("Remove this device")
        )
        ViewerUi.showChoiceDialog(activity, current.name, options, -1) { i ->
            when (i) {
                0 -> FmDialogs.prompt(activity, "Rename", current.name, "Name", "Rename", false, { if (it.isBlank()) "Enter a name" else null }) { name ->
                    services.inBackground { hub.rename(current.deviceId, name); services.main.post(onChanged) }
                }
                1 -> services.inBackground {
                    hub.setCommonStorage(current.deviceId, !current.commonStorage)
                    if (!current.commonStorage) services.main.post { CommonSetup.turnOn(activity, services) { onChanged() } } else services.main.post(onChanged)
                }
                2 -> if (current.mayChange) services.inBackground { hub.setMayChange(current.deviceId, false); services.main.post(onChanged) } else FmDialogs.confirm(
                    activity, "Allow ${current.name} to change files?",
                    "It will be able to add, rename, move and delete files on this phone. Deleted files go to Recently deleted first.", "Allow"
                ) { services.inBackground { hub.setMayChange(current.deviceId, true); services.main.post(onChanged) } }
                3 -> FmDialogs.confirm(activity, "Remove ${current.name}?", "It will no longer be able to connect to this phone.", "Remove") {
                    services.inBackground { hub.remove(current.deviceId); services.main.post(onChanged) }
                }
            }
        }
    }

    fun manageDrive(activity: Activity, services: AppServices, email: String, onChanged: () -> Unit) {
        val offline = services.drive.offlineBytes(email)
        val detail = if (offline > 0) "Offline copies (${com.personalserver.app.storage.PathUtil.formatSize(offline)}) are deleted from this phone. Nothing is deleted from Google Drive." else "Nothing is deleted from Google Drive."
        FmDialogs.confirm(activity, "Remove $email?", detail, "Remove") {
            services.inBackground {
                services.drive.remove(email)
                val id = com.personalserver.app.drive.DriveProvider.idFor(email)
                services.listings.forget(id); services.offline.forgetStorage(id)
                services.main.post { Toast.makeText(activity, "Removed", Toast.LENGTH_SHORT).show(); onChanged() } }
        }
    }
}
