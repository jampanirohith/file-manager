package com.example.universalviewer

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Shared text / links -> a temporary .txt in Downloads (plan section 4).
 *
 * Only files listed here are ever removed automatically, and only after the retention period.
 * Files the user saved on purpose (Save to Downloads) are never listed, and "Keep permanently"
 * simply forgets the record. Expiry runs when the app is next opened, so it is best-effort.
 */
object SharedTextStore {
    private const val PREFS = "universal_viewer_temp_shares"
    private const val KEY_RECORDS = "records"
    private const val KEY_RETENTION_DAYS = "retention_days"

    data class Saved(val uri: Uri, val displayName: String, val savedToDownloads: Boolean)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun retentionDays(context: Context): Int =
        prefs(context).getInt(KEY_RETENTION_DAYS, TempShareRecords.DEFAULT_RETENTION_DAYS).coerceIn(1, 365)

    /** Blocking. Call from a background thread. */
    fun save(context: Context, text: String, subject: String?): Saved {
        val name = ShareNaming.sharedTextFileName(subject, text, System.currentTimeMillis())
        val bytes = text.toByteArray(Charsets.UTF_8)
        return try {
            val written = DownloadsWriter.write(context, name) { it.write(bytes) }
            addRecord(context, written.uri.toString())
            Saved(written.uri, written.displayName, true)
        } catch (denied: SecurityException) {
            privateFallback(context, name, bytes)
        } catch (failure: java.io.IOException) {
            privateFallback(context, name, bytes)
        }
    }

    /** No Downloads access (Android 9 without permission, or a write failure): keep a private cache copy. */
    private fun privateFallback(context: Context, name: String, bytes: ByteArray): Saved {
        val file = File(context.cacheDir, "uv_${System.currentTimeMillis()}_${ShareNaming.sanitizeFileName(name, 80)}")
        file.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Saved(uri, name, false)
    }

    private fun addRecord(context: Context, uri: String) {
        val lines = prefs(context).getStringSet(KEY_RECORDS, emptySet()).orEmpty().toMutableSet()
        lines.add(TempShareRecords.encode(TempShareRecords.Record(System.currentTimeMillis(), uri)))
        prefs(context).edit().putStringSet(KEY_RECORDS, lines).apply()
    }

    fun isTemporary(context: Context, uri: Uri): Boolean {
        val target = uri.toString()
        return prefs(context).getStringSet(KEY_RECORDS, emptySet()).orEmpty()
            .any { TempShareRecords.decode(it)?.uri == target }
    }

    /** "Keep permanently": the Downloads file stays, the app forgets it was temporary. */
    fun keepPermanently(context: Context, uri: Uri) {
        val target = uri.toString()
        val lines = prefs(context).getStringSet(KEY_RECORDS, emptySet()).orEmpty()
        val kept = lines.filterNot { TempShareRecords.decode(it)?.uri == target }.toSet()
        prefs(context).edit().putStringSet(KEY_RECORDS, kept).apply()
    }

    /**
     * Blocking. Removes only expired, app-created temporary files. A record is forgotten only once its file is really gone;
     * one that could not be removed (provider busy, permission lost for now) is kept and retried at the next start, up to a limit.
     */
    fun cleanupExpired(context: Context) {
        val lines = prefs(context).getStringSet(KEY_RECORDS, emptySet()).orEmpty()
        if (lines.isEmpty()) return
        val now = System.currentTimeMillis()
        val days = retentionDays(context)
        val expired = TempShareRecords.expired(lines, now, days)
        if (expired.isEmpty()) return
        val gone = HashSet<String>()
        for (record in expired) if (removeFile(context, record.uri)) gone.add(record.uri)
        prefs(context).edit().putStringSet(KEY_RECORDS, TempShareRecords.survivors(lines, gone, now, days)).apply()
    }

    /** True when the file behind [raw] no longer exists (deleted now, or already missing); false when it may still be there. */
    private fun removeFile(context: Context, raw: String): Boolean = try {
        val uri = Uri.parse(raw)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && raw.startsWith("content://media/") -> {
                context.contentResolver.delete(uri, null, null) // 0 rows: the file is already gone
                true
            }
            raw.startsWith("content://${context.packageName}.fileprovider/downloads/") -> {
                val file = legacyDownloadFile(uri)
                file == null || !file.exists() || file.delete() || !file.exists()
            }
            else -> true // not something this app can remove: nothing to retry
        }
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    private fun legacyDownloadFile(uri: Uri): File? {
        val relative = uri.pathSegments.drop(1).joinToString("/")
        if (relative.isBlank() || relative.split('/').any { it == ".." }) return null
        return File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), relative)
    }
}
