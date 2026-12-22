package com.filemanager.app.fm

import android.app.Activity
import android.widget.Toast
import com.filemanager.app.ViewerUi
import com.filemanager.app.device.TrustedDevice

/** What can be done with a paired device or a Google account, from Home or Settings. */
object DeviceDialogs {

    fun manage(activity: Activity, services: AppServices, device: TrustedDevice, onChanged: () -> Unit) {
        val hub = services.hubOrNull ?: return
        val current = hub.devices().firstOrNull { it.deviceId == device.deviceId } ?: return
        val options = listOf(
            ViewerUi.ChoiceOption("Rename"),
            ViewerUi.ChoiceOption(if (current.commonStorage) "Stop sharing Common Storage" else "Share Common Storage", detail = if (current.commonStorage) "Now shared with this device" else "Not shared with this device"),
            ViewerUi.ChoiceOption(
                if (current.mayChange) "Stop allowing changes" else "Allow changes",
                detail = if (current.mayChange) "It can add, rename, move and delete files on this phone" else "It can only look at and copy files from this phone"
            ),
            ViewerUi.ChoiceOption("Remove this device", detail = "It can no longer connect. Files already copied stay where they are.")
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
                    "It will be able to add, rename, move and delete files on this phone, from its own File Manager. What it deletes goes to Recently deleted here first. You can switch this off again here at any time.", "Allow"
                ) { services.inBackground { hub.setMayChange(current.deviceId, true); services.main.post(onChanged) } }
                3 -> FmDialogs.confirm(activity, "Remove ${current.name}?", "It will no longer be able to connect to this phone, and this phone forgets it. Remove this phone on the other one too.", "Remove") {
                    services.inBackground { hub.remove(current.deviceId); services.main.post(onChanged) }
                }
            }
        }
    }

    fun manageDrive(activity: Activity, services: AppServices, email: String, onChanged: () -> Unit) {
        val offline = services.drive.offlineBytes(email)
        val detail = if (offline > 0) "Offline copies (${com.filemanager.app.storage.PathUtil.formatSize(offline)}) are deleted from this phone. Nothing is deleted from Google Drive." else "Nothing is deleted from Google Drive."
        FmDialogs.confirm(activity, "Remove $email?", detail, "Remove") {
            services.inBackground {
                services.drive.remove(email)
                val id = com.filemanager.app.drive.DriveProvider.idFor(email)
                services.listings.forget(id); services.offline.forgetStorage(id)
                services.main.post { Toast.makeText(activity, "Removed", Toast.LENGTH_SHORT).show(); onChanged() } }
        }
    }
}
