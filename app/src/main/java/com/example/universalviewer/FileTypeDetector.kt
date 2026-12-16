package com.example.universalviewer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.io.RandomAccess
import com.example.universalviewer.io.ZipSniffer
import com.example.universalviewer.io.readBytes
import com.example.universalviewer.office.OfficeFormats
import com.example.universalviewer.zip.ZipArchive

/**
 * Android side of file classification: reads the display name, MIME type and a small header probe
 * from a content URI and hands them to [FileClassifier], which holds the actual (unit-tested) rules.
 */
object FileTypeDetector {

    /** [hintMime] is the type the calling app put on the Intent; it is only consulted after the file name. */
    fun detect(context: Context, uri: Uri, hintMime: String? = null, probe: FileProbe = FileProbe(context, uri)): FileType {
        val name = getFileName(context, uri).orEmpty()
        val resolverMime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        return FileClassifier.classify(name, listOf(hintMime, resolverMime)) { probe.headAndNames() }
    }

    fun extensionOf(fileName: String): String = FileClassifier.extensionOf(fileName)

    /**
     * The extension an Office/OpenDocument file should be opened as. The package's own entries beat a missing, generic or wrong
     * name (see [OfficeFormats.resolve]); the name and MIME type decide only when the file is not a readable ZIP. Uses the same
     * [probe] as [detect], so a file is opened and scanned once for both questions. Call it off the main thread.
     */
    fun officeExtension(context: Context, uri: Uri, fileName: String, hintMime: String? = null, probe: FileProbe = FileProbe(context, uri)): String {
        val resolverMime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        val zip = probe.zip()
        // An ODF package that named itself by its `mimetype` entry settles text / spreadsheet / presentation even when the
        // file name and the providers' MIME types are generic.
        return OfficeFormats.resolve(fileName, listOf(hintMime, resolverMime, zip?.odfMime), zip?.effectiveNames())
    }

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

    /**
     * What a file reveals about itself without being parsed: the first 8 KB and, for ZIP-shaped files, the entry names.
     * One probe per file serves every question asked about it; each part is computed once, on first use, from at most one
     * pass over the provider. A seekable provider is answered from the ZIP central directory (names only, nothing inflated).
     * A provider that only offers a pipe is *streamed* through [ZipSniffer], bounded and without writing a copy to disk, so
     * Office files from cloud and messaging apps are recognised without being staged twice.
     */
    class FileProbe(private val context: Context, private val uri: Uri) {
        private var loaded = false
        private var head: ByteArray? = null
        private var zip: ZipSniffer.Result? = null

        /** How the provider was read, for diagnostics: "seekable", "stream" or "unreadable". */
        var sourceKind: String = "unreadable"
            private set

        @Synchronized private fun load() {
            if (loaded) return
            loaded = true
            val seekable = AndroidSources.openSeekable(context, uri)
            if (seekable != null) {
                sourceKind = "seekable"
                try {
                    val h = seekable.readBytes(0, 8192)
                    head = h
                    if (ZipSniffer.looksLikeZip(h)) zip = centralDirectory(seekable)
                } catch (_: Exception) {
                } finally { try { seekable.close() } catch (_: Exception) { } }
                return
            }
            try {
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    sourceKind = "stream"
                    val h = readUpTo(raw, 8192)
                    head = h
                    if (ZipSniffer.looksLikeZip(h)) {
                        // The bytes already read are put back in front: the provider is opened once.
                        zip = ZipSniffer.sniff(java.io.SequenceInputStream(java.io.ByteArrayInputStream(h), raw))
                    }
                }
            } catch (_: Exception) {
            }
        }

        private fun centralDirectory(source: RandomAccess): ZipSniffer.Result? = try {
            val archive = ZipArchive.open(source, maxEntries = OFFICE_PROBE_ENTRIES, truncate = true, maxDirectoryBytes = PROBE_MAX_DIRECTORY_BYTES)
            ZipSniffer.Result(archive.entries.map { it.name }, odfMime = null, reachedEnd = !archive.truncated)
        } catch (_: Exception) {
            null
        }

        fun head(): ByteArray? { load(); return head }
        fun zip(): ZipSniffer.Result? { load(); return zip }

        /** The pair [FileClassifier.classify] wants; null when the file could not be read at all. */
        fun headAndNames(): Pair<ByteArray, List<String>?>? {
            load()
            val h = head ?: return null
            return h to zip?.effectiveNames()
        }
    }

    private const val OFFICE_PROBE_ENTRIES = 5000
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
