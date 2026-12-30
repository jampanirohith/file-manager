package com.personalserver.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import com.personalserver.app.device.TrustedDevice
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.storage.AccessPolicy

/** The few conversations about Common Storage that more than one screen needs. */
object CommonSetup {

    /** Asked once, right after pairing: share Common Storage with the new device? The answer is applied to that device only. */
    fun askToShare(activity: Activity, services: AppServices, device: TrustedDevice, onDone: () -> Unit = {}) {
        AlertDialog.Builder(activity)
            .setTitle("Share Common Storage with ${device.name}?")
            .setMessage(
                "Files in Common Storage are kept in sync on both devices and stay available offline."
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
            .setMessage("Allow access to all files to keep Common Storage on this phone.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Open settings") { _, _ ->
                if (AccessPolicy.needsAllFilesPage(sdk)) AccessFlow.openAllFilesPage(activity)
                else activity.requestPermissions(AccessPolicy.legacyFullPermissions(sdk).toTypedArray(), 7)
            }
            .show().also { FmDialogs.tint(it) }
    }
}
