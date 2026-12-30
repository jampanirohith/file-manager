package com.personalserver.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import com.personalserver.app.device.TrustedDevice
import com.personalserver.app.hub.HostService

/**
 * Asked once, right after pairing, on both phones: may the new device browse this phone? Pairing alone only proves who the other phone
 * is; without this answer a paired phone is connected but sees nothing, which looked like a broken feature.
 */
object SharingSetup {

    fun ask(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit = {}) {
        services.inBackground {
            val already = services.ensureHub().available
            services.main.post {
                if (activity.isFinishing) return@post
                if (already) onDone() else dialog(activity, services, device, onDone)
            }
        }
    }

    private fun dialog(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Let ${device.name} browse this phone?")
            .setMessage(
                "${device.name} will be able to open and copy your files on the same Wi-Fi. It can't change or delete anything unless you allow that for this device."
            )
            .setNegativeButton("Not now") { _, _ -> onDone() }
            .setPositiveButton("Allow") { _, _ -> turnOn(activity, services, onDone) }
            .setOnCancelListener { onDone() }
            .show().also { FmDialogs.tint(it) }
    }

    /**
     * Another paired device just tried to browse this one while it is not sharing. Asks the owner, once, in the same words as after
     * pairing. "Allow" turns "Make this device available" on, which also makes the other device's open session work at once.
     */
    fun askToBrowse(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit = {}): AlertDialog =
        AlertDialog.Builder(activity)
            .setTitle("Allow ${device.name} to browse this phone?")
            .setMessage(
                "${device.name} wants to open and copy your files on the same Wi-Fi. It can't change or delete anything unless you allow that for this device."
            )
            .setNegativeButton("Not now") { _, _ -> services.inBackground { services.ensureHub().declineShareRequest() }; onDone() }
            .setPositiveButton("Allow") { _, _ -> turnOn(activity, services, onDone) }
            .setOnCancelListener { services.inBackground { services.ensureHub().declineShareRequest() }; onDone() }
            .show().also { FmDialogs.tint(it) }

    /**
     * A paired device just tried to change a file here (rename, delete, new folder, send a file) without being allowed. Asks the owner:
     * "Allow" lets that one device change files on this phone until it is switched off in Settings, Devices. Deleted files go to Recently deleted.
     */
    fun askToChange(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit = {}): AlertDialog =
        AlertDialog.Builder(activity)
            .setTitle("Allow ${device.name} to change files here?")
            .setMessage(
                "${device.name} wants to add, rename, move or delete files on this phone. Deleted files go to Recently deleted first. You can stop this in Settings, Devices."
            )
            .setNegativeButton("Not now") { _, _ -> services.inBackground { services.ensureHub().declineChangeRequest() }; onDone() }
            .setPositiveButton("Allow") { _, _ -> services.inBackground { services.ensureHub().setMayChange(device.deviceId, true) }; onDone() }
            .setOnCancelListener { services.inBackground { services.ensureHub().declineChangeRequest() }; onDone() }
            .show().also { FmDialogs.tint(it) }

    /** Turns "Make this device available" on, starts the listener and asks for the notification permission where Android wants one. */
    fun turnOn(activity: Activity, services: AppServices, after: () -> Unit = {}) {
        services.inBackground {
            services.ensureHub().available = true
            services.main.post {
                if (activity.isFinishing) return@post
                HostService.sync(activity, true)
                if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 8)
                }
                after()
            }
        }
    }
}
