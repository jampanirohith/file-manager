package com.personalserver.app.fm

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.personalserver.app.ViewerUi

/**
 * Android 17 asks for a permission before an app that targets it may talk to other devices on the local network, including listening
 * for them. Older versions have no such permission, so [granted] is always true there.
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    val needed: Boolean get() = Build.VERSION.SDK_INT >= 37

    fun granted(context: Context): Boolean = !needed || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Explains why, then asks. [request] must launch the system permission request; [onGranted] runs at once when it is not needed. */
    fun ensure(activity: Activity, request: () -> Unit, onGranted: () -> Unit) {
        if (granted(activity)) { onGranted(); return }
        ViewerUi.showChoiceDialog(
            activity, "Allow connecting to devices on your Wi-Fi",
            listOf(
                ViewerUi.ChoiceOption("Allow", detail = "Needed to find and talk to your own phones on the same Wi-Fi. Nothing leaves your network."),
                ViewerUi.ChoiceOption("Not now")
            ), -1
        ) { if (it == 0) request() }
    }
}
