package com.personalserver.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.io.File

/**
 * Installing an app from an APK file: a tap on an APK goes straight to the phone's own package installer, with no question from File
 * Manager in between and no list of apps to choose from.
 *
 * Android never lets an app install another app silently; the installer shows its own confirmation. Two things are needed for it to start at all:
 * the installer has to be addressed directly (a plain "view this file" is also answered by every file manager, Personal Server itself included,
 * which is what put the "choose an app" list in front of the installer), and Android has to have the switch "Allow from this source" turned on
 * for Personal Server. When that switch is still off its Settings page opens once, and the install continues on its own when the person comes back.
 *
 * Personal Server never shows the inside of an APK itself: an APK that another app hands to Personal Server is passed on to the installer
 * (see MainActivity).
 *
 * [isApk], [installerFor] (the choice among the activities that answer) and [installIntent] are plain functions with unit tests; the Settings
 * round trip is on-device behaviour.
 */
object ApkInstaller {
    private const val TAG = "PersonalServerApk"
    const val MIME = "application/vnd.android.package-archive"

    /** How long a request that is waiting for the Settings switch stays valid. */
    private const val PENDING_MS = 10L * 60 * 1000

    fun isApk(name: String): Boolean = name.substringAfterLast('.', "").equals("apk", ignoreCase = true)

    /** True for a file Android's installer takes: it is named .apk, or the sender said it is an Android package. */
    fun isPackage(name: String?, mime: String?): Boolean = (name != null && isApk(name)) || mime.equals(MIME, ignoreCase = true)

    /** True when Android lets this app hand an APK to the installer now. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** The Settings page with the "Allow from this source" switch for this app. */
    fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The request to install the package at [uri], not yet addressed to any app. */
    fun installIntent(uri: Uri, name: String = "app.apk", action: String = Intent.ACTION_VIEW): Intent = Intent(action).apply {
        setDataAndType(uri, MIME)
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** What an app that answers an install request looks like to [installerFor]. */
    class Candidate(val packageName: String, val className: String, val isSystem: Boolean)

    /**
     * The package installer among [found], or null when none looks like one. Personal Server itself is never chosen (it answers "view any file"
     * too), nor is any other file manager or viewer: an installer is an app whose name says so, and one that came with the phone comes first
     * (Google, Samsung, Xiaomi, Oppo and Realme each ship their own, under different names).
     */
    fun installerFor(found: List<Candidate>, ownPackage: String): Candidate? {
        val others = found.filter { it.packageName != ownPackage }
        fun named(c: Candidate) = (c.packageName + "/" + c.className).lowercase().let { "installer" in it || "packageinstall" in it }
        return others.firstOrNull { it.isSystem && named(it) } ?: others.firstOrNull { named(it) }
    }

    /** The installer and the request it answers (the dedicated install action first, then a plain view of the file). */
    private class Target(val component: ComponentName, val action: String)

    /** Asks Android which apps answer an install request for [uri] and picks the installer. */
    @Suppress("DEPRECATION")
    private fun resolveInstaller(context: Context, uri: Uri, name: String): Target? {
        val pm = context.packageManager
        for (action in listOf(Intent.ACTION_INSTALL_PACKAGE, Intent.ACTION_VIEW)) {
            val found = queryActivities(pm, installIntent(uri, name, action)).map {
                Candidate(it.activityInfo.packageName, it.activityInfo.name, it.activityInfo.applicationInfo?.let { a -> (a.flags and ApplicationInfo.FLAG_SYSTEM) != 0 } == true)
            }
            installerFor(found, context.packageName)?.let { return Target(ComponentName(it.packageName, it.className), action) }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        else pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)

    // ---- the flow --------------------------------------------------------------------------------------------

    private class Pending(val uri: Uri, val name: String, val at: Long)

    @Volatile private var pending: Pending? = null

    /** Installs [file]. Safe to call from any thread: the address is made here, the installer is started on the main thread. [onFailure] gets a short sentence. */
    fun open(activity: Activity, file: File, onFailure: (String) -> Unit) {
        val uri = try { ViewerOpenCoordinator.uriFor(activity, file) } catch (e: Exception) {
            Log.e(TAG, "APK address failed: ${Redact.error(e)}")
            activity.runOnUiThread { onFailure("Couldn't open this file") }
            return
        }
        activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) openUri(activity, uri, file.name, onFailure) }
    }

    /** The package installer for [uri], straight away; when Android's "Allow from this source" switch is off, its page opens first and the install continues afterwards. */
    fun openUri(activity: Activity, uri: Uri, name: String, onFailure: (String) -> Unit) {
        if (canInstall(activity)) { launch(activity, uri, name, onFailure); return }
        pending = Pending(uri, name, System.currentTimeMillis())
        try { activity.startActivity(settingsIntent(activity)) }
        catch (_: ActivityNotFoundException) {
            pending = null
            try { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { onFailure("Open Settings, Apps, Special access, Install unknown apps and allow Personal Server") }
        }
    }

    /** True while an install is waiting for the person to come back from the Settings switch. */
    fun isWaiting(): Boolean = pending != null

    /** Call from onResume: when the person came back from the Settings switch, the install they started continues. */
    fun resumePending(activity: Activity, onFailure: (String) -> Unit) {
        val waiting = pending ?: return
        pending = null
        if (System.currentTimeMillis() - waiting.at > PENDING_MS) return
        if (canInstall(activity)) launch(activity, waiting.uri, waiting.name, onFailure)
        else onFailure("Installing apps is still switched off for Personal Server")
    }

    private fun launch(activity: Activity, uri: Uri, name: String, onFailure: (String) -> Unit) {
        val target = try { resolveInstaller(activity, uri, name) } catch (e: Exception) { Log.w(TAG, "Looking for the installer failed: ${Redact.error(e)}"); null }
        try {
            // Addressed to the installer itself. Only when none can be found does Android decide (and then it may ask which app to use).
            activity.startActivity((if (target != null) installIntent(uri, name, target.action).also { it.component = target.component } else installIntent(uri, name)))
        } catch (_: ActivityNotFoundException) {
            onFailure("This phone has no app installer")
        } catch (e: Exception) {
            Log.e(TAG, "Installer start failed: ${Redact.error(e)}")
            onFailure("Couldn't start the installer")
        }
    }
}
