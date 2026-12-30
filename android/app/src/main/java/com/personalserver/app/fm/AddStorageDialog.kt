package com.personalserver.app.fm

import android.app.Activity
import com.personalserver.app.R
import com.personalserver.app.ViewerUi

/** The one place to add a storage space: a Google Drive account or another phone or tablet. Opened from the "Add storage" button on Home. */
object AddStorageDialog {

    fun show(activity: Activity, services: AppServices, actions: ExtraCards.Actions) {
        val hasDrive = services.drive.emails().isNotEmpty()
        val options = listOf(
            ViewerUi.ChoiceOption(if (hasDrive) "Add another Google account" else "Google Drive", R.drawable.ic_cloud, if (hasDrive) "Each account is shown with its own address" else "Browse, upload and save Drive files offline"),
            ViewerUi.ChoiceOption("Another phone or tablet", R.drawable.ic_devices, "Pair with a QR code on the same Wi-Fi")
        )
        ViewerUi.showChoiceDialog(activity, "Add storage", options, -1) { i ->
            when (i) {
                0 -> actions.addDrive()
                1 -> actions.addDevice()
            }
        }
    }
}
