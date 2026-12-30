package com.personalserver.app

import android.app.Activity
import android.content.ClipData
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
    private const val TAG = "PersonalServerOpen"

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
    fun uriFor(context: Context, file: File): Uri = try {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).also { MediaActions.remember(it, file) }
    } catch (e: IllegalArgumentException) {
        // A file in a folder that file_paths.xml does not list: share a copy from the cache instead of failing to open it.
        Log.w(TAG, "No address for a file outside the shared folders; sharing a copy")
        ShareCache.uriForLocalFile(context, file)
    }

    /** How many pictures or videos travel with the one tapped in the Gallery: the 60 before it and the 59 after it. */
    const val GALLERY_WINDOW = 120

    /**
     * Opens a picture or video tapped in the Gallery (or in the Images and Videos lists) in Personal Server's own viewer, straight away: no
     * "Open with" question, no look inside the file to find out what it is (the name says), and only [GALLERY_WINDOW] neighbours to step
     * through instead of three hundred. Anything else is opened the usual way.
     */
    fun openMedia(activity: Activity, files: List<File>, start: Int, onFailure: (String) -> Unit, onDone: (() -> Unit)? = null) {
        val chosen = files.getOrNull(start) ?: run { onDone?.invoke(); return }
        val type = FileClassifier.byName(chosen.name)
        if (type != FileType.IMAGE && type != FileType.VIDEO) { openLocal(activity, files, start, onFailure, false, onDone); return }
        Thread({
            try {
                val (group, at) = collectionFor(files, start, type, GALLERY_WINDOW)
                val intent = ViewerRouter.forwardCollectionIntent(activity, group.map { uriFor(activity, it) }, at, type, group[at].name)
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        try { activity.startActivity(intent) } catch (e: Exception) { Log.e(TAG, "Failed to start a viewer: ${Redact.error(e)}"); onFailure("Couldn't open this file") }
                    }
                    onDone?.invoke()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Gallery open failed: ${Redact.error(e)}")
                activity.runOnUiThread { onFailure("Couldn't open this file"); onDone?.invoke() }
            }
        }, "ps-open").start()
    }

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
        val (from, to) = CollectionPolicy.window(same.size, at, max)
        return same.subList(from, to) to (at - from)
    }

    /**
     * The Intent that lets Android's own "Open with" chooser decide: a plain VIEW of the file with its type, not addressed to any app and
     * not wrapped in a chooser of ours. Android then opens the app the person already made the default for that kind of file, and
     * otherwise shows its chooser (with "Just once" / "Always"), where Personal Server's viewers are one of the apps listed. The neighbours
     * of a picture or video travel in the ClipData, in order, so Personal Server's viewer can still swipe through them when it is picked.
     * [mime] is the type from the name (never what a sender claimed); [uris][start] is the file that was tapped.
     */
    fun systemChoiceIntent(uris: List<Uri>, start: Int, name: String, mime: String): Intent {
        val first = uris[start.coerceIn(0, uris.size - 1)]
        val clip = ClipData.newRawUri(name, uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(first, mime)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Opens [files][start] in its viewer, with its picture / video neighbours as a collection. Returns immediately; the probe runs on a
     * worker thread and the viewer is started on the main thread unless the activity has gone. [onFailure] gets a short message.
     *
     * With [systemChoice] the file is handed to Android's own "Open with" (see [systemChoiceIntent]) and Personal Server's viewer is only
     * used when nothing else can take the file, so a file never opens inside this app without the person having been able to pick.
     */
    fun openLocal(activity: Activity, files: List<File>, start: Int, onFailure: (String) -> Unit, systemChoice: Boolean = false, onDone: (() -> Unit)? = null) {
        Thread({
            try {
                val chosen = files[start]
                // An app package goes to the phone's installer (with the "install unknown apps" switch asked for when it is still off), never to a viewer.
                if (ApkInstaller.isApk(chosen.name)) { ApkInstaller.open(activity, chosen, onFailure); activity.runOnUiThread { onDone?.invoke() }; return@Thread }
                val first = route(activity, uriFor(activity, chosen), null)
                val (group, at) = collectionFor(files, start, first.type)
                val intent = if (group.size > 1) {
                    ViewerRouter.forwardCollectionIntent(activity, group.map { uriFor(activity, it) }, at, first.type)
                } else first.intent
                val system = if (systemChoice) systemChoiceIntent(group.map { uriFor(activity, it) }, at, first.name, FileTypeDetector.mimeForName(first.name)) else null
                Log.i(TAG, "Open name=${Redact.name(first.name)}, detected=${first.type}, probeMs=${first.probeMs}, group=${group.size}, systemChoice=$systemChoice")
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) startViewer(activity, system, intent, onFailure)
                    onDone?.invoke()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Open failed: ${Redact.error(e)}")
                activity.runOnUiThread { onFailure("Couldn't open this file"); onDone?.invoke() }
            }
        }, "uv-open").start()
    }

    /** Tries Android's choice first when there is one, and Personal Server's own viewer when Android has no app (or refuses). */
    private fun startViewer(activity: Activity, system: Intent?, builtIn: Intent, onFailure: (String) -> Unit) {
        if (system != null) {
            try { activity.startActivity(system); return } catch (e: Exception) { Log.w(TAG, "No app took the file, using the built-in viewer: ${Redact.error(e)}") }
        }
        try { activity.startActivity(builtIn) } catch (e: Exception) { Log.e(TAG, "Failed to start a viewer: ${Redact.error(e)}"); onFailure("Couldn't open this file") }
    }
}
