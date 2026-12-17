package com.filemanager.app.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.filemanager.app.storage.AccessMode
import com.filemanager.app.storage.AccessPolicy

/**
 * The permission conversation, in one place. Android 11 and newer give "All files access" only on a Settings page, so the app first
 * says plainly what it is for and what it is not used for, then opens that page; photos, videos and music can be allowed with the
 * ordinary runtime permission instead. Nothing is requested before the user has read the explanation.
 */
object AccessFlow {

    /** Shows the explanation and runs one of the callbacks. [requestRuntime] asks for [permissions] with the activity's own launcher. */
    fun explain(activity: Activity, mode: AccessMode, requestRuntime: (Array<String>) -> Unit, onDecided: () -> Unit = {}) {
        val sdk = Build.VERSION.SDK_INT
        if (!AccessPolicy.needsAllFilesPage(sdk)) {
            // Android 9 and 10: the ordinary permission is the whole story.
            val perms = AccessPolicy.legacyFullPermissions(sdk).ifEmpty { AccessPolicy.limitedPermissions(sdk) }
            requestRuntime(perms.toTypedArray())
            onDecided()
            return
        }
        val message = buildString {
            append("To show, open, copy, move, rename and delete the files in your folders, File Manager needs \"All files access\". ")
            append("It is used only for the things you do in this app, and your files are never uploaded anywhere unless you add a cloud account or a paired phone yourself.\n\n")
            append("Without it you can still see your photos, videos and audio, and open files that other apps send here.")
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle("Allow access to all files")
            .setMessage(message)
            .setNegativeButton("Not now") { _, _ -> onDecided() }
            .setPositiveButton("Open settings") { _, _ -> openAllFilesPage(activity); onDecided() }
        if (mode == AccessMode.NONE) {
            builder.setNeutralButton("Photos, videos & audio only") { _, _ ->
                requestRuntime(AccessPolicy.limitedPermissions(sdk).toTypedArray()); onDecided()
            }
        }
        FmDialogs.tint(builder.show())
    }

    fun openAllFilesPage(activity: Activity) {
        val uri = Uri.parse("package:${activity.packageName}")
        val specific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri)
        try { activity.startActivity(specific) } catch (_: Exception) {
            try { activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
            }
        }
    }

    /** One line for Settings: what the app can see right now. */
    fun describe(mode: AccessMode): String = when (mode) {
        AccessMode.FULL -> "All files"
        AccessMode.LIMITED_MEDIA -> "Photos, videos and audio only"
        AccessMode.NONE -> "Not allowed yet"
    }
}
