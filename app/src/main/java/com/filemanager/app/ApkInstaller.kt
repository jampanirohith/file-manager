package com.filemanager.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.filemanager.app.fm.FmDialogs
import java.io.File

/**
 * Installing an app from an APK file.
 *
 * Android never lets an app install another app silently. What a file manager can do is hand the APK to the phone's own package
 * installer, and Android only accepts that from an app the person has switched on under "Install unknown apps" for this source. Two things
 * made APKs unopenable before: the manifest did not declare the permission (so File Manager was not even listed on that Settings page, and the
 * installer just said "blocked"), and a tapped APK was shown as an archive. Now a tapped APK shows what it is, checks that it can be
 * installed on this phone, asks for the Settings switch when it is still off (with a button straight to the right page) and then continues
 * on its own when the person comes back.
 *
 * The parts that decide things ([isApk], [changeFor], [incompatibility], [androidName], [installIntent], [settingsIntent]) are plain functions
 * with unit tests; the dialogs and the Settings round trip are on-device behaviour.
 */
object ApkInstaller {
    private const val TAG = "FileManagerApk"
    const val MIME = "application/vnd.android.package-archive"

    /** Packages that hold more than one APK. The system installer cannot take these, so they are not offered for install. */
    private val BUNDLES = setOf("apks", "xapk", "apkm")

    /** How long a request that is waiting for the Settings switch stays valid. */
    private const val PENDING_MS = 10L * 60 * 1000

    fun isApk(name: String): Boolean = name.substringAfterLast('.', "").equals("apk", ignoreCase = true)

    fun isBundle(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in BUNDLES

    /** What installing would do to what is on the phone now. */
    enum class Change { NEW, UPDATE, REINSTALL, DOWNGRADE }

    fun changeFor(installedCode: Long?, newCode: Long): Change = when {
        installedCode == null -> Change.NEW
        newCode > installedCode -> Change.UPDATE
        newCode == installedCode -> Change.REINSTALL
        else -> Change.DOWNGRADE
    }

    /** "Android 9" for API 28 and so on; unknown newer levels fall back to "a newer Android". */
    fun androidName(sdk: Int): String = when (sdk) {
        21, 22 -> "Android 5"
        23 -> "Android 6"
        24, 25 -> "Android 7"
        26, 27 -> "Android 8"
        28 -> "Android 9"
        29 -> "Android 10"
        30 -> "Android 11"
        31, 32 -> "Android 12"
        33 -> "Android 13"
        34 -> "Android 14"
        35 -> "Android 15"
        36 -> "Android 16"
        37 -> "Android 17"
        else -> if (sdk < 21) "an older Android" else "a newer Android"
    }

    /** A sentence when an app that needs [minSdk] cannot be installed on a phone that runs [deviceSdk], else null. */
    fun incompatibility(minSdk: Int, deviceSdk: Int): String? =
        if (minSdk > deviceSdk) "This app needs ${androidName(minSdk)} or newer. This phone runs ${androidName(deviceSdk)}, so Android won't install it." else null

    /** What was read from the package file, on a worker thread. */
    class Summary(
        val label: String, val packageName: String, val versionName: String?, val versionCode: Long, val minSdk: Int,
        val installedVersion: String?, val installedCode: Long?
    ) {
        val change: Change get() = changeFor(installedCode, versionCode)
    }

    /** Reads the package without installing it. Null when the file is not a readable APK (damaged, or a download that did not finish). */
    fun summarize(context: Context, file: File): Summary? {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(file.path, 0) ?: return null
        val app = info.applicationInfo
        val label = try {
            if (app != null) { app.sourceDir = file.path; app.publicSourceDir = file.path; app.loadLabel(pm).toString() } else info.packageName
        } catch (_: Exception) { info.packageName }
        val installed = try { pm.getPackageInfo(info.packageName, 0) } catch (_: PackageManager.NameNotFoundException) { null } catch (_: Exception) { null }
        return Summary(
            label = label.ifBlank { info.packageName },
            packageName = info.packageName,
            versionName = info.versionName,
            versionCode = info.longVersionCode,
            minSdk = app?.minSdkVersion ?: 1,
            installedVersion = installed?.versionName,
            installedCode = installed?.longVersionCode
        )
    }

    /** True when Android lets this app hand an APK to the installer now. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** The Settings page with the "Allow from this source" switch for this app. */
    fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** A plain VIEW of the package: Android picks its package installer (or asks, when the phone has more than one). */
    fun installIntent(uri: Uri, name: String = "app.apk"): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, MIME)
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // ---- the flow --------------------------------------------------------------------------------------------

    private class Pending(val uri: Uri, val name: String, val at: Long)

    @Volatile private var pending: Pending? = null

    /** Worker thread inside; the dialogs come up on the main thread. [onFailure] gets a short sentence. */
    fun open(activity: Activity, file: File, onFailure: (String) -> Unit) {
        Thread({
            try {
                val summary = summarize(activity, file)
                val uri = ViewerOpenCoordinator.uriFor(activity, file)
                activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) present(activity, uri, file.name, summary, true, onFailure) }
            } catch (e: Exception) {
                Log.e(TAG, "APK open failed: ${Redact.error(e)}")
                activity.runOnUiThread { onFailure("Couldn't open this file") }
            }
        }, "uv-apk").start()
    }

    /** For a package that only has an address (the viewer screen): no details are read, the permission and the hand-over are the same. */
    fun openUri(activity: Activity, uri: Uri, name: String, onFailure: (String) -> Unit) = present(activity, uri, name, null, false, onFailure)

    private fun present(activity: Activity, uri: Uri, name: String, summary: Summary?, details: Boolean, onFailure: (String) -> Unit) {
        if (details && summary == null) {
            FmDialogs.notice(
                activity, "This isn't a readable app",
                "\"$name\" may be damaged or not fully downloaded.",
                actionLabel = "Try anyway", onAction = { proceed(activity, uri, name, onFailure) }
            )
            return
        }
        if (summary != null) {
            val problem = incompatibility(summary.minSdk, Build.VERSION.SDK_INT)
            if (problem != null) { FmDialogs.notice(activity, summary.label, problem); return }
        }
        val allowed = canInstall(activity)
        val lines = ArrayList<String>()
        if (summary != null) {
            lines += listOfNotNull(summary.versionName?.let { "Version $it" }, summary.packageName).joinToString(" · ")
            lines += when (summary.change) {
                Change.NEW -> "Not installed on this phone yet."
                Change.UPDATE -> "Updates the installed version${summary.installedVersion?.let { " ($it)" }.orEmpty()}."
                Change.REINSTALL -> "The same version is already installed${summary.installedVersion?.let { " ($it)" }.orEmpty()}."
                Change.DOWNGRADE -> "A newer version is installed${summary.installedVersion?.let { " ($it)" }.orEmpty()}."
            }
        }
        lines += if (allowed) "Android will ask you to confirm."
        else "First allow File Manager to install apps: turn on \"Allow from this source\" on the next screen, then come back."
        FmDialogs.confirm(activity, summary?.label ?: name, lines.joinToString("\n\n"), if (allowed) "Install" else "Allow and install") { proceed(activity, uri, name, onFailure) }
    }

    private fun proceed(activity: Activity, uri: Uri, name: String, onFailure: (String) -> Unit) {
        if (canInstall(activity)) { launch(activity, uri, name, onFailure); return }
        pending = Pending(uri, name, System.currentTimeMillis())
        try { activity.startActivity(settingsIntent(activity)) }
        catch (_: ActivityNotFoundException) {
            pending = null
            try { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { onFailure("Open Settings, Apps, Special access, Install unknown apps and allow File Manager") }
        }
    }

    /** Call from onResume: when the person came back from the Settings switch, the install they started continues. */
    fun resumePending(activity: Activity, onFailure: (String) -> Unit) {
        val waiting = pending ?: return
        pending = null
        if (System.currentTimeMillis() - waiting.at > PENDING_MS) return
        if (canInstall(activity)) launch(activity, waiting.uri, waiting.name, onFailure)
        else onFailure("Installing apps is still switched off for File Manager")
    }

    private fun launch(activity: Activity, uri: Uri, name: String, onFailure: (String) -> Unit) {
        try {
            activity.startActivity(installIntent(uri, name))
        } catch (_: ActivityNotFoundException) {
            onFailure("This phone has no app installer")
        } catch (e: Exception) {
            Log.e(TAG, "Installer start failed: ${Redact.error(e)}")
            onFailure("Couldn't start the installer")
        }
    }
}
