package com.personalserver.app

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.personalserver.app.office.OfficeEngine

/**
 * One place that maps a detected [FileType] to a viewer and builds the forwarding Intent.
 *
 * Every viewer activity declares documentLaunchMode="intoExisting", so an Intent whose data URI
 * is already open comes back to that window and a different URI opens its own task. For that to work the
 * forwarded Intent must be identical for the same file: same action, same data and a deterministic MIME
 * type (never whatever the calling app happened to send).
 */
object ViewerRouter {

    /** Intent extra: the extension an Office/OpenDocument file should be opened as (see [FileTypeDetector.officeExtension]). */
    const val EXTRA_OFFICE_EXTENSION = "com.personalserver.app.extra.OFFICE_EXTENSION"

    /** The extension a viewer should treat the file as: the router's content-based answer, else the file name's own. */
    fun effectiveExtension(intent: Intent, fileName: String): String =
        intent.getStringExtra(EXTRA_OFFICE_EXTENSION)?.takeIf { it.isNotBlank() } ?: FileTypeDetector.extensionOf(fileName)

    /** [officeExtension] is the content-resolved extension for [FileType.OFFICE] files; without it the file name decides. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun targetFor(context: Context, type: FileType, fileName: String? = null, officeExtension: String? = null): Class<out Activity> = when (type) {
        FileType.IMAGE -> ImageViewerActivity::class.java
        FileType.VIDEO -> VideoViewerActivity::class.java
        FileType.AUDIO -> MediaViewerActivity::class.java
        FileType.PDF -> PdfViewerActivity::class.java
        FileType.HTML -> HtmlViewerActivity::class.java
        FileType.MARKDOWN, FileType.JSON, FileType.CSV, FileType.CODE, FileType.TEXT -> TextViewerActivity::class.java
        FileType.ZIP -> ZipViewerActivity::class.java
        FileType.SEVEN_Z -> SevenZViewerActivity::class.java
        FileType.COMIC -> CbzViewerActivity::class.java
        FileType.OFFICE -> {
            val extension = officeExtension ?: fileName?.let { FileTypeDetector.extensionOf(it) }.orEmpty()
            if (OfficeEngine.supports(extension)) OfficeViewerActivity::class.java else DocumentViewerActivity::class.java
        }
        FileType.MODEL_3D -> ModelViewerActivity::class.java
        FileType.PACKAGE, FileType.ARCHIVE_OTHER -> DocumentViewerActivity::class.java
        FileType.UNKNOWN -> HexViewerActivity::class.java
    }

    fun forwardIntent(context: Context, uri: Uri, name: String, type: FileType, officeExtension: String? = null): Intent =
        Intent(context, targetFor(context, type, name, officeExtension)).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, FileTypeDetector.mimeForName(name))
            // ClipData helps providers/OEM file managers propagate the read grant to the next activity.
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (type == FileType.OFFICE && officeExtension != null) putExtra(EXTRA_OFFICE_EXTENSION, officeExtension)
        }

    /**
     * One Intent for a whole collection (see [CollectionPolicy]): the data is the file to show first, and the ClipData carries every
     * file in order so the viewer can step through them. The read grant covers every clip item.
     */
    fun forwardCollectionIntent(context: Context, uris: List<Uri>, start: Int, type: FileType, knownName: String? = null): Intent {
        val first = uris[start.coerceIn(0, uris.size - 1)]
        // A caller that already knows the name saves a query to the provider.
        val name = knownName ?: FileTypeDetector.getFileName(context, first) ?: "file"
        val clip = ClipData.newRawUri(name, uris[0])
        for (i in 1 until uris.size) @Suppress("DEPRECATION") clip.addItem(ClipData.Item(uris[i]))
        return Intent(context, targetFor(context, type, name)).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(first, FileTypeDetector.mimeForName(name))
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Takes a persistable grant only when the source offered one; many providers don't, which is fine. */
    fun tryPersist(context: Context, source: Intent, uri: Uri) {
        if (source.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /**
     * The ordered items a viewer may step through (a multi-file share opened as one collection) and the position of the
     * opened one. A lone file yields a one-item list, so viewers never invent neighbours they were not given.
     */
    fun collectionOf(intent: Intent): Pair<List<Uri>, Int> {
        val current = intent.data
        val ordered = LinkedHashSet<Uri>()
        intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { ordered.add(it) } }
        if (ordered.isEmpty() && current != null) ordered.add(current)
        val items = ordered.toList()
        val index = current?.let { items.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        return items to index
    }

    /** Every URI an incoming VIEW / SEND / SEND_MULTIPLE Intent carries, in order, without duplicates. */
    fun allUris(intent: Intent): List<Uri> {
        val found = LinkedHashSet<Uri>()
        intent.data?.let { found.add(it) }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) }
        }
        val stream = try { intent.extras?.get(Intent.EXTRA_STREAM) } catch (_: Exception) { null }
        when (stream) {
            is Uri -> found.add(stream)
            is ArrayList<*> -> stream.forEach { if (it is Uri) found.add(it) }
            is String -> runCatching { Uri.parse(stream) }.getOrNull()
                ?.takeIf { it.scheme == "content" || it.scheme == "file" }?.let { found.add(it) }
        }
        return found.toList()
    }
}
