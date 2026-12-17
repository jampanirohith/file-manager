package com.filemanager.app.fm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import android.widget.Toast
import com.filemanager.app.storage.AndroidFolderRule

/** Hands a folder this app is not allowed to read to the phone's own Files app, which Android lets in. */
object SystemFolders {

    private const val AUTHORITY = "com.android.externalstorage.documents"

    /** True when the system Files app was started. It may open the folder itself or the storage root, depending on the phone. */
    fun openInSystemFiles(activity: Activity, path: String): Boolean {
        val id = AndroidFolderRule.documentId(path) ?: return false
        val uri = DocumentsContract.buildDocumentUri(AUTHORITY, id)
        return try {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR))
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "No Files app on this phone can open it. Open your Files app and go to Android, then data.", Toast.LENGTH_LONG).show(); false
        } catch (_: SecurityException) {
            Toast.makeText(activity, "Your Files app refused. Open it yourself and go to Android, then data.", Toast.LENGTH_LONG).show(); false
        }
    }

    fun explain(activity: Activity, path: String) {
        FmDialogs.notice(
            activity, "Why Android/data is empty here",
            "Since Android 11 the system blocks the Android/data and Android/obb folders for every app that is not the phone's own Files app, " +
                "even one with \"All files access\". It is a rule of Android, not a missing setting, so no permission this app could ask for opens them.\n\n" +
                "What works:\n" +
                "• The phone's own Files app (the button here asks it to open the folder; some phones open the storage root instead).\n" +
                "• A computer: with USB set to File transfer, many phones still list these folders over the cable.\n" +
                "• Shizuku or root: apps that use them can read these folders. File Manager does not include either, and no setting here turns them on.",
            "Open in system Files", onAction = { openInSystemFiles(activity, path) }
        )
    }
}
