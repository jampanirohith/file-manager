package com.personalserver.app.fm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import android.widget.Toast
import com.personalserver.app.storage.AndroidFolderRule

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
            Toast.makeText(activity, "No Files app can open it", Toast.LENGTH_LONG).show(); false
        } catch (_: SecurityException) {
            Toast.makeText(activity, "Your Files app refused", Toast.LENGTH_LONG).show(); false
        }
    }

    fun explain(activity: Activity, path: String) {
        FmDialogs.notice(
            activity, "Why this folder is blocked",
            "Since Android 11, Android blocks the Android/data and Android/obb folders for every app except the phone's own Files app, even with All files access. Open them with that app, or from a computer over USB.",
            "Open in system Files", onAction = { openInSystemFiles(activity, path) }
        )
    }
}
