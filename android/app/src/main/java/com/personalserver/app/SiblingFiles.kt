package com.personalserver.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Finds the pictures that sit in the same folder as the one that was opened, so a lone photo can be swiped through with
 * its neighbours like in a gallery app.
 *
 * Android gives a viewer only the single file it was handed. Reading the rest of the folder needs the user's
 * "All files access" (Android 11+) or storage permission (Android 9-10); [hasAccess] reports it and [settingsIntent] opens the page where
 * the user grants it. Nothing is listed, and nothing is read, without that grant.
 */
object SiblingFiles {

    private const val DEFAULT_ROOT = "/storage/emulated/0"
    private const val MAX_ITEMS = 4000

    class Result(val uris: List<Uri>, val position: Int, val folderLabel: String)

    // ---- access -------------------------------------------------------------------------------------------

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** True where the grant is a Settings page (Android 11+) rather than a runtime permission dialog. */
    fun needsSettingsPage(): Boolean = Build.VERSION.SDK_INT >= 30

    fun settingsIntent(context: Context): Intent {
        val specific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
        return if (specific.resolveActivity(context.packageManager) != null) specific else Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    }

    // ---- path resolution ----------------------------------------------------------------------------------

    /**
     * Document ids from the system file providers → a file path. "primary:DCIM/a.jpg", "1A2B-3C4D:Pictures/a.jpg" and
     * "raw:/storage/emulated/0/Download/a.jpg" are understood; anything else (opaque numeric ids) returns null.
     */
    fun documentIdToPath(docId: String, primaryRoot: String = DEFAULT_ROOT): String? {
        if (docId.startsWith("raw:")) return docId.removePrefix("raw:").takeIf { it.startsWith("/") }
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val rel = docId.substring(colon + 1)
        if (rel.contains("..")) return null
        return when (volume) {
            "primary", "home" -> if (volume == "home") "$primaryRoot/Documents/$rel" else "$primaryRoot/$rel"
            "image", "video", "audio", "document", "msf", "msd" -> null    // media ids are handled through MediaStore
            else -> "/storage/$volume/$rel"
        }
    }

    fun resolvePath(context: Context, uri: Uri): File? {
        val candidate: String? = when (uri.scheme) {
            "file" -> uri.path
            "content" -> fromContent(context, uri)
            else -> null
        }
        return candidate?.let { File(it) }?.takeIf { it.isFile }
    }

    private fun fromContent(context: Context, uri: Uri): String? {
        val authority = uri.authority ?: return null
        // A picture of another phone or of Drive has no folder on this phone; resolving it would fetch the whole file only to find that out.
        if (com.personalserver.app.fm.RemoteContentProvider.isRemote(uri)) return null
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                val id = DocumentsContract.getDocumentId(uri)
                documentIdToPath(id)?.let { return it }
                if (authority == "com.android.providers.media.documents") {
                    val type = id.substringBefore(':'); val num = id.substringAfter(':').toLongOrNull() ?: return null
                    val base = when (type) { "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI; "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI; else -> MediaStore.Files.getContentUri("external") }
                    dataColumn(context, ContentUris.withAppendedId(base, num))?.let { return it }
                }
                if (authority == "com.android.providers.downloads.documents") {
                    val num = id.toLongOrNull()
                    if (num != null) {
                        if (Build.VERSION.SDK_INT >= 29) dataColumn(context, ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, num))?.let { return it }
                        dataColumn(context, ContentUris.withAppendedId(Uri.parse("content://downloads/public_downloads"), num))?.let { return it }
                    }
                }
            }
            if (authority == MediaStore.AUTHORITY) dataColumn(context, uri)?.let { return it }
            // Last resort for file-backed providers: ask the kernel which file the descriptor is.
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val real = File("/proc/self/fd/${pfd.fd}").canonicalPath
                if (real.startsWith("/storage/") || real.startsWith("/sdcard/") || real.startsWith("/mnt/")) return real
            }
        } catch (_: Exception) { }
        return null
    }

    @Suppress("DEPRECATION")
    private fun dataColumn(context: Context, uri: Uri): String? =
        try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        } catch (_: Exception) { null }

    // ---- listing ------------------------------------------------------------------------------------------

    /** The pictures of the opened file's folder, in natural name order, with the opened one marked. Needs [hasAccess]. */
    fun imagesAround(context: Context, opened: Uri, openedName: String): Result? {
        if (!hasAccess(context)) return null
        val file = resolvePath(context, opened) ?: return null
        val dir = file.parentFile ?: return null
        val names = dir.list()?.filter { !it.startsWith(".") && File(dir, it).isFile } ?: return null
        val arranged = CollectionPolicy.arrangeFolder(names, file.name) { FileClassifier.byName(it) == FileType.IMAGE }
        if (arranged.order.size < 2 || arranged.currentPosition < 0) return null
        val chosen = arranged.order.take(MAX_ITEMS).map { names[it] }
        val indexed = mediaStoreUris(context, dir)
        val uris = chosen.map { n -> indexed[File(dir, n).path] ?: Uri.fromFile(File(dir, n)) }
        // Keep the exact URI that was opened for the current picture so its grant and state stay valid.
        val position = chosen.indexOf(file.name).takeIf { it >= 0 } ?: arranged.currentPosition
        val list = uris.toMutableList().also { if (position in it.indices) it[position] = opened }
        return Result(list, position.coerceIn(0, list.size - 1), dir.name)
    }

    /** MediaStore content URIs for pictures in [dir] (so Share / Open with get real grants). Unindexed files are simply absent. */
    @Suppress("DEPRECATION")
    private fun mediaStoreUris(context: Context, dir: File): Map<String, Uri> {
        val out = HashMap<String, Uri>()
        try {
            val prefix = dir.path.trimEnd('/') + "/"
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.MediaColumns.DATA),
                "${MediaStore.MediaColumns.DATA} LIKE ? ESCAPE '\\' AND ${MediaStore.MediaColumns.DATA} NOT LIKE ? ESCAPE '\\'",
                arrayOf(escapeLike(prefix) + "%", escapeLike(prefix) + "%/%"), null
            )?.use { c ->
                while (c.moveToNext() && out.size < MAX_ITEMS * 2) {
                    val path = c.getString(1) ?: continue
                    out[path] = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun escapeLike(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
