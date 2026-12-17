package com.filemanager.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/**
 * The one place that turns "open this file" into the right viewer, for both ways in: another app's Open with / Share (MainActivity)
 * and the file manager's own lists. It reuses [FileTypeDetector] (name, MIME type and a header probe decide) and [ViewerRouter]
 * (which viewer, and the Intent shape that keeps one window per file), so a file opens the same way wherever it was tapped.
 */
object ViewerOpenCoordinator {
    private const val TAG = "FileManagerOpen"

    /** What was decided for one file. [sourceKind] and [probeMs] only feed the log. */
    class Routed(val intent: Intent, val type: FileType, val name: String, val sourceKind: String, val probeMs: Long)

    /** Worker thread (it may open the provider). Decides the viewer for [uri]; [hintMime] is what the sender claimed, if anything. */
    fun route(context: Context, uri: Uri, hintMime: String?): Routed {
        val name = FileTypeDetector.getFileName(context, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        // One probe per file: the provider is opened and the package scanned at most once, for both questions below.
        val probe = FileTypeDetector.FileProbe(context, uri)
        val started = SystemClock.elapsedRealtime()
        val type = FileTypeDetector.detect(context, uri, hintMime, probe)
        // An Office file is opened as what its package says it is, whatever the provider called it ("Invoice", "report.bin", "memo.doc").
        val officeExtension = if (type == FileType.OFFICE) FileTypeDetector.officeExtension(context, uri, name, hintMime, probe) else null
        val intent = ViewerRouter.forwardIntent(context, uri, name, type, officeExtension)
        return Routed(intent, type, name, probe.sourceKind.toString(), SystemClock.elapsedRealtime() - started)
    }

    /** A content URI other apps and our viewers can read for a file on this phone. */
    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /**
     * The [files] a viewer may step through when [start] is opened: for a picture or a video, the neighbours of the same kind in listing
     * order, at most [CollectionPolicy.MAX_ITEMS] around the opened one. Anything else opens alone. Pure; unit tested.
     */
    fun collectionFor(files: List<File>, start: Int, type: FileType, max: Int = CollectionPolicy.MAX_ITEMS): Pair<List<File>, Int> {
        if (start !in files.indices) return emptyList<File>() to 0
        if (type != FileType.IMAGE && type != FileType.VIDEO) return listOf(files[start]) to 0
        val same = files.filter { FileClassifier.byName(it.name) == type }
        val at = same.indexOf(files[start])
        if (at < 0) return listOf(files[start]) to 0
        if (same.size <= max) return same to at
        val from = (at - max / 2).coerceIn(0, same.size - max)
        return same.subList(from, from + max) to (at - from)
    }

    /**
     * Opens [files][start] in its viewer, with its picture / video neighbours as a collection. Returns immediately; the probe runs on a
     * worker thread and the viewer is started on the main thread unless the activity has gone. [onFailure] gets a short message.
     */
    fun openLocal(activity: Activity, files: List<File>, start: Int, onFailure: (String) -> Unit) {
        Thread({
            try {
                val chosen = files[start]
                val first = route(activity, uriFor(activity, chosen), null)
                val (group, at) = collectionFor(files, start, first.type)
                val intent = if (group.size > 1) {
                    ViewerRouter.forwardCollectionIntent(activity, group.map { uriFor(activity, it) }, at, first.type)
                } else first.intent
                Log.i(TAG, "File manager open name=${Redact.name(first.name)}, detected=${first.type}, probeMs=${first.probeMs}, group=${group.size}")
                activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) startViewer(activity, intent, onFailure) }
            } catch (e: Exception) {
                Log.e(TAG, "File manager open failed: ${Redact.error(e)}")
                activity.runOnUiThread { onFailure("Couldn't open this file") }
            }
        }, "uv-open").start()
    }

    private fun startViewer(activity: Activity, intent: Intent, onFailure: (String) -> Unit) {
        try { activity.startActivity(intent) } catch (e: Exception) { Log.e(TAG, "Failed to start a viewer: ${Redact.error(e)}"); onFailure("Couldn't open this file") }
    }
}
