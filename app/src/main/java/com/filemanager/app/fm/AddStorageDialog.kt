package com.filemanager.app.fm

import android.app.Activity
import com.filemanager.app.R
import com.filemanager.app.ViewerUi

/** The one place to add a storage space: a Google Drive account or another phone or tablet. Opened from the "Add storage" button on Home. */
object AddStorageDialog {

    fun show(activity: Activity, services: AppServices, actions: ExtraCards.Actions) {
        val hasDrive = services.drive.emails().isNotEmpty()
        val options = listOf(
            ViewerUi.ChoiceOption(if (hasDrive) "Another Google account" else "Google Drive", R.drawable.ic_cloud, "Browse, upload and keep Drive files offline"),
            ViewerUi.ChoiceOption("Another phone or tablet", R.drawable.ic_devices, "Pair with a QR code on the same Wi-Fi"),
            ViewerUi.ChoiceOption("Drive sign-in help", R.drawable.ic_info, "The package name and key Google needs to allow Drive")
        )
        ViewerUi.showChoiceDialog(activity, "Add storage", options, -1) { i ->
            when (i) {
                0 -> actions.addDrive()
                1 -> actions.addDevice()
                else -> DriveHelp.show(activity)
            }
        }
    }
}
