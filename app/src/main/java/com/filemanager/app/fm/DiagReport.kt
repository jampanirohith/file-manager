package com.filemanager.app.fm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.filemanager.app.hub.Diag
import com.google.android.gms.common.GoogleApiAvailability

/**
 * The text behind Settings → Diagnostics: the facts that decide whether Google Drive and paired devices can work on this phone
 * (Android version, network, Play services, the app's signing key, permission state, paired devices) followed by what the app
 * recorded when something failed. It contains no file names, no file contents, no passwords, and no email addresses.
 */
object DiagReport {

    fun build(context: Context, services: AppServices): String = buildString {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).let { it.versionName + " (" + it.longVersionCode + ")" } }.getOrDefault("?")
        val dm = context.resources.displayMetrics
        appendLine("File Manager $version")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Screen ${dm.widthPixels}x${dm.heightPixels} px = ${(dm.widthPixels / dm.density).toInt()}x${(dm.heightPixels / dm.density).toInt()} dp")
        appendLine("Theme: " + if (com.filemanager.app.UvTheme.looksStale(context)) "DOES NOT MATCH this version. Files of an older version (res/values-night) are overriding the colours. Delete the folder app/src/main/res/values-night and rebuild." else "matches this version")
        appendLine("Access to files: ${AccessProbe.mode(context)}")
        appendLine("Local network permission: " + if (!LocalNetwork.needed) "not needed on this Android" else if (LocalNetwork.granted(context)) "granted" else "NOT granted")
        appendLine("Network: " + networkText(context))
        appendLine("Wi-Fi addresses of this device: " + (services.directory?.localEndpoints(0)?.joinToString(", ") { it.host }?.ifEmpty { "none" } ?: "(not read yet)"))
        appendLine("Google Play services: " + playServices(context))
        appendLine()
        appendLine("Google Drive")
        appendLine("  package name: ${context.packageName}")
        val sha = SigningInfo.sha1(context)
        appendLine("  signing key SHA-1: " + if (sha.isEmpty()) "unknown" else sha.joinToString(" , "))
        appendLine("  accounts added: ${services.drive.emails().size}")
        appendLine()
        appendLine("Devices")
        val hub = services.hubOrNull
        if (hub == null) appendLine("  not started yet (open this page again in a moment)") else {
            appendLine("  available to others: ${hub.available}, listening: ${hub.isHosting}, Common Storage: ${if (hub.commonEnabled) "on" else "off"}")
            val devices = hub.devices()
            if (devices.isEmpty()) appendLine("  no paired devices")
            for (d in devices) appendLine("  ${d.name}: ${hub.linkState(d.deviceId)}" + (hub.lastProblem(d.deviceId)?.let { " ($it)" } ?: ""))
            hub.pendingShareRequest?.let { appendLine("  waiting for you to allow ${it.name} to browse this phone") }
        }
        appendLine()
        appendLine("What the app recorded (newest last)")
        val events = Diag.lines()
        if (events.isEmpty()) appendLine("  nothing yet: try Add storage, then open this page again")
        events.forEach { appendLine("  $it") }
    }.trimEnd()

    private fun networkText(context: Context): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (caps == null) "no active network" else buildList {
            add(when { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"; caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"; else -> "other" })
            add(if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "internet works" else "internet NOT confirmed")
            add(if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "not metered" else "metered")
        }.joinToString(", ")
    } catch (e: Exception) { "unknown (${e.javaClass.simpleName})" }

    private fun playServices(context: Context): String = try {
        when (val code = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)) {
            0 -> "available"
            1 -> "missing"
            2 -> "needs an update"
            3 -> "disabled"
            9 -> "not genuine"
            else -> "problem (code $code)"
        }
    } catch (e: Exception) { "unknown (${e.javaClass.simpleName})" }
}
