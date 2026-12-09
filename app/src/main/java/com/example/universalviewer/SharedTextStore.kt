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

    /** Blocking. Removes only expired, app-created temporary files. */
    fun cleanupExpired(context: Context) {
        val lines = prefs(context).getStringSet(KEY_RECORDS, emptySet()).orEmpty()
        if (lines.isEmpty()) return
        val expired = TempShareRecords.expired(lines, System.currentTimeMillis(), retentionDays(context))
        if (expired.isEmpty()) return
        for (record in expired) {
            runCatching {
                val uri = Uri.parse(record.uri)
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && record.uri.startsWith("content://media/") ->
                        context.contentResolver.delete(uri, null, null)
                    record.uri.startsWith("content://${context.packageName}.fileprovider/downloads/") ->
                        legacyDownloadFile(uri)?.delete() // Android 9 path
                }
            }
        }
        val expiredLines = expired.map { TempShareRecords.encode(it) }.toSet()
        prefs(context).edit().putStringSet(KEY_RECORDS, lines.filterNot { it in expiredLines }.toSet()).apply()
    }

    @Suppress("DEPRECATION")
    private fun legacyDownloadFile(uri: Uri): File? {
        val relative = uri.pathSegments.drop(1).joinToString("/")
        if (relative.isBlank() || relative.split('/').any { it == ".." }) return null
        return File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), relative)
    }
}
