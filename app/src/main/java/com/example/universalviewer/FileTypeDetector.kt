package com.example.universalviewer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.zip.ZipArchive
import java.io.BufferedInputStream

/**
 * Android side of file classification: reads the display name, MIME type and a small header probe
 * from a content URI and hands them to [FileClassifier], which holds the actual (unit-tested) rules.
 */
object FileTypeDetector {

    /** [hintMime] is the type the calling app put on the Intent; it is only consulted after the file name. */
    fun detect(context: Context, uri: Uri, hintMime: String? = null): FileType {
        val name = getFileName(context, uri).orEmpty()
        val resolverMime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        return FileClassifier.classify(name, listOf(hintMime, resolverMime)) { probe(context, uri) }
    }

    fun extensionOf(fileName: String): String = FileClassifier.extensionOf(fileName)

    fun mimeForName(fileName: String): String = FileClassifier.mimeForName(fileName) { extension ->
        try { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) } catch (_: Throwable) { null }
    }

    fun getFileName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") uri.path?.let { return java.io.File(it).name }
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index)?.let { return it }
                }
            }
        } catch (_: Exception) {
            // Some providers do not expose metadata queries. Fall back to the URI.
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    fun getSize(context: Context, uri: Uri): Long? {
        if (uri.scheme == "file") return uri.path?.let { java.io.File(it).length() }
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index)
                }
            }
        } catch (_: Exception) { }
        return null
    }

    /** First 8 KB plus, for ZIP signatures, the first entry names. Never decodes or executes content. */
    private fun probe(context: Context, uri: Uri): Pair<ByteArray, List<String>?>? {
        val head = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BufferedInputStream(input).use { readUpTo(it, 8192) }
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val isZip = head.size >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            (head[2] == 0x03.toByte() || head[2] == 0x05.toByte() || head[2] == 0x07.toByte())
        val names = if (isZip) zipEntryNames(context, uri, 200) else null
        return head to names
    }

    /**
     * First entry names from the ZIP central directory (names only; nothing is inflated, so a ZIP bomb cannot stall
     * classification). Needs a seekable provider and a small directory; otherwise returns null and the file is
     * treated as a generic archive.
     */
    private fun zipEntryNames(context: Context, uri: Uri, limit: Int): List<String>? = try {
        AndroidSources.open(context, uri, maxSpillBytes = 0L, spillTag = "probe").let { source ->
            try {
                ZipArchive.open(source, maxEntries = limit, truncate = true, maxDirectoryBytes = PROBE_MAX_DIRECTORY_BYTES)
                    .entries.map { it.name }
            } finally { source.close() }
        }
    } catch (_: Exception) {
        null
    }

    private const val PROBE_MAX_DIRECTORY_BYTES = 8L * 1024 * 1024

    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream(maxBytes)
        val buffer = ByteArray(4096)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
        return output.toByteArray()
    }
}
