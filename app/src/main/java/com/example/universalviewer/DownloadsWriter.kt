package com.example.universalviewer

import android.content.ContentValues
import android.content.Context
import androidx.annotation.RequiresApi
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Writes a new file into the public Downloads folder without broad storage permissions:
 * MediaStore on Android 10+, a plain file on Android 9 (where the caller must hold WRITE_EXTERNAL_STORAGE).
 * An existing file is never overwritten; a numbered name is chosen instead.
 */
object DownloadsWriter {

    data class Result(val uri: Uri, val displayName: String, val legacyFile: File?)

    /** Blocking. Call from a background thread. [copy] writes the bytes. */
    fun write(context: Context, desiredName: String, copy: (OutputStream) -> Unit): Result {
        val safeName = ShareNaming.sanitizeFileName(desiredName, 180)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) writeMediaStore(context, safeName, copy)
        else writeLegacy(context, safeName, copy)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeMediaStore(context: Context, safeName: String, copy: (OutputStream) -> Unit): Result {
        val resolver = context.contentResolver
        val displayName = ShareNaming.uniqueName(safeName, existingNames(context)::contains)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, FileTypeDetector.mimeForName(displayName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android could not create a file in Downloads")
        try {
            val output = resolver.openOutputStream(destination, "w") ?: throw IOException("Could not write the Downloads file")
            output.use { copy(it) }
            resolver.update(destination, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            runCatching { resolver.delete(destination, null, null) }
            throw error
        }
        // MediaStore may have adjusted the name (it never overwrites either).
        return Result(destination, displayName, null)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun existingNames(context: Context): Set<String> {
        val names = HashSet<String>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(Environment.DIRECTORY_DOWNLOADS.trimEnd('/') + "/"),
                null
            )?.use { cursor ->
                val column = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (column >= 0) while (cursor.moveToNext()) cursor.getString(column)?.let(names::add)
            }
        }
        return names
    }

    @Suppress("DEPRECATION")
    private fun writeLegacy(context: Context, safeName: String, copy: (OutputStream) -> Unit): Result {
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("Couldn't create the Downloads folder")
        val taken = directory.list()?.toSet().orEmpty()
        val name = ShareNaming.uniqueName(safeName, taken::contains)
        val target = File(directory, name)
        try {
            target.outputStream().use { copy(it) }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        return Result(uri, name, target)
    }
}
