package com.filemanager.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import com.filemanager.app.device.TrustedDevice
import com.filemanager.app.storage.AccessMode
import com.filemanager.app.storage.AccessPolicy

/** The few conversations about Common Storage that more than one screen needs. */
object CommonSetup {

    /** Asked once, right after pairing: share Common Storage with the new device? The answer is applied to that device only. */
    fun askToShare(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit = {}) {
        AlertDialog.Builder(activity)
            .setTitle("Share Common Storage with ${device.name}?")
            .setMessage(
                "Files kept in Common Storage on one phone are copied to the other and stay available offline on both. " +
                    "Deleted files wait 30 days in Recently deleted. You can change this any time in Settings."
            )
            .setNegativeButton("Not now") { _, _ ->
                services.inBackground { services.ensureHub().setCommonStorage(device.deviceId, false) }
                onDone()
            }
            .setPositiveButton("Share") { _, _ ->
                services.inBackground { services.ensureHub().setCommonStorage(device.deviceId, true) }
                turnOn(activity, services, onDone)
            }
            .setOnCancelListener { onDone() }
            .show().also { FmDialogs.tint(it) }
    }

    /** Turns Common Storage on for this device; asks for all-files access if it is still missing, because the replica lives in a hidden folder of shared storage. */
    fun turnOn(activity: Activity, services: AppServices, after: () -> Unit = {}) {
        services.inBackground {
            services.ensureHub().commonEnabled = true
            services.main.post {
                if (activity.isFinishing) return@post
                if (AccessProbe.mode(activity) != AccessMode.FULL) needAccess(activity)
                after()
            }
        }
    }

    fun needAccess(activity: Activity) {
        val sdk = Build.VERSION.SDK_INT
        AlertDialog.Builder(activity)
            .setTitle("Common Storage needs access to all files")
            .setMessage("Its copy is kept in a hidden folder on this phone's storage, so it survives clearing the app's data and is there offline. Allow access to all files to start it.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Open settings") { _, _ ->
                if (AccessPolicy.needsAllFilesPage(sdk)) AccessFlow.openAllFilesPage(activity)
                else activity.requestPermissions(AccessPolicy.legacyFullPermissions(sdk).toTypedArray(), 7)
            }
            .show().also { FmDialogs.tint(it) }
    }
}
