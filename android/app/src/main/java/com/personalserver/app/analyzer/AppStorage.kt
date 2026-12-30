package com.personalserver.app.analyzer

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import java.io.File

/** One installed app and what it takes. A size of -1 means Android was not asked (or would not say). */
class AppEntry(
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
    val appBytes: Long,
    val dataBytes: Long
) {
    /** The app and its data (its cache is part of the data). */
    val totalBytes: Long get() = if (appBytes < 0 && dataBytes < 0) -1 else maxOf(appBytes, 0) + maxOf(dataBytes, 0)
    val hasSizes: Boolean get() = appBytes >= 0 || dataBytes >= 0
}

enum class AppSort(val label: String) { SIZE("Size"), NAME("Name") }

/** Which apps are shown, in what order. Pure; unit tested. */
object AppFilter {
    fun apply(all: List<AppEntry>, showSystem: Boolean, query: String, sort: AppSort): List<AppEntry> {
        val q = query.trim().lowercase()
        val shown = all.filter { (showSystem || !it.isSystem) && (q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)) }
        return when (sort) {
            AppSort.SIZE -> shown.sortedWith(compareByDescending<AppEntry> { it.totalBytes }.thenBy { it.label.lowercase() })
            AppSort.NAME -> shown.sortedBy { it.label.lowercase() }
        }
    }

    /** The sum over [apps] of what is known, or -1 when nothing is. */
    fun total(apps: List<AppEntry>, pick: (AppEntry) -> Long): Long {
        val known = apps.map(pick).filter { it >= 0 }
        return if (known.isEmpty()) -1 else known.sum()
    }
}

/**
 * Installed apps and their sizes.
 *  - The list needs "see all apps" (the QUERY_ALL_PACKAGES permission) on Android 11 and newer; without it only the apps this app is allowed to
 *    know about appear.
 *  - Sizes of other apps need "Usage access", which the person switches on in Android's own Settings page. Without it the list still
 *    shows every app, with the size of the app file only.
 */
object AppStorage {

    @Suppress("DEPRECATION")
    fun hasUsageAccess(context: Context): Boolean = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    fun usageAccessIntent(context: Context): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).setData(Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Android's own page for one app: Storage there has Clear cache and Clear data. */
    fun appInfoIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))

    fun loadAll(context: Context, usage: Boolean = hasUsageAccess(context)): List<AppEntry> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val infos = try { pm.getInstalledApplications(PackageManager.GET_META_DATA) } catch (_: Exception) { emptyList() }
        val stats = if (usage) context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager else null
        val user = Process.myUserHandle()
        return infos.map { info ->
            val label = try { info.loadLabel(pm).toString() } catch (_: Exception) { info.packageName }
            val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            var app = -1L; var data = -1L
            if (stats != null) {
                try {
                    val s = stats.queryStatsForPackage(StorageManager.UUID_DEFAULT, info.packageName, user)
                    app = s.appBytes; data = s.dataBytes
                } catch (_: Exception) { /* a package that was just removed, or one Android will not report */ }
            }
            if (app < 0) app = try { File(info.sourceDir).length() } catch (_: Exception) { -1L }
            AppEntry(label, info.packageName, system, app, data)
        }
    }
}
