package com.personalserver.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.Window
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.DecimalFormat

object ViewerUtils {

    /** Resolve common file-delivery patterns used by Android file managers and document providers. */
    fun incomingUri(intent: Intent): Uri? {
        intent.data?.let { return it }
        val clip = intent.clipData
        if (clip != null) {
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let { return it }
            }
        }
        val streamValue = try { intent.extras?.get(Intent.EXTRA_STREAM) } catch (_: Exception) { null }
        if (streamValue is Uri) return streamValue
        if (streamValue is ArrayList<*>) {
            for (item in streamValue) {
                if (item is Uri) return item
            }
        }
        if (streamValue is String) {
            val parsed = runCatching { Uri.parse(streamValue) }.getOrNull()
            if (parsed?.scheme == "content" || parsed?.scheme == "file") return parsed
        }
        return null
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    // Palette accessors. Values come from the one appearance (Obsidian Glass).
    val BACKGROUND: Int get() = UvTheme.palette.background
    val SURFACE: Int get() = UvTheme.palette.surface
    val SURFACE_RAISED: Int get() = UvTheme.palette.surfaceRaised
    val FOREGROUND: Int get() = UvTheme.palette.foreground
    val SECONDARY: Int get() = UvTheme.palette.secondary
    val TERTIARY: Int get() = UvTheme.palette.tertiary
    val ACCENT: Int get() = UvTheme.palette.accent
    val ON_ACCENT: Int get() = UvTheme.palette.onAccent
    val ACCENT_ALT: Int get() = UvTheme.palette.accentAlt
    val LINK: Int get() = UvTheme.palette.link
    val HAIRLINE: Int get() = UvTheme.palette.hairline
    val GLASS_STROKE: Int get() = UvTheme.palette.glassStroke

    fun viewerBackground(isDark: Boolean): Int = BACKGROUND
    fun viewerForeground(isDark: Boolean): Int = FOREGROUND
    fun secondaryForeground(isDark: Boolean): Int = SECONDARY

    /** The app has one appearance and it is dark; kept so call sites read naturally. */
    /** Whether [context] is drawn in the dark appearance (Settings, Appearance). */
    fun isDarkTheme(context: Context): Boolean = UvPalette.isDark(context)

    /** Short label for the top bar subtitle, e.g. "PDF". */
    fun kindLabel(fileName: String): String {
        val extension = FileTypeDetector.extensionOf(fileName)
        return if (extension.isBlank()) "File" else extension.uppercase()
    }

    /** "PDF · 2.4 MB". Falls back to the label alone when the provider does not report a size. */
    fun subtitleFor(context: Context, uri: Uri, fileName: String): String {
        val label = kindLabel(fileName)
        val size = try { FileTypeDetector.getSize(context, uri) } catch (_: Exception) { null }
        return if (size == null || size < 0) label else "$label · ${formatSize(size)}"
    }

    fun saveToDownloads(activity: Activity, uri: Uri, fileName: String) {
        val save = Intent(activity, SaveToDownloadsActivity::class.java).apply {
            data = uri
            putExtra(SaveToDownloadsActivity.EXTRA_FILE_NAME, fileName)
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(save)
        } catch (error: Exception) {
            Toast.makeText(activity, "Couldn't start Save to Downloads: ${error.message ?: "unknown error"}", Toast.LENGTH_LONG).show()
        }
    }

    fun enterImmersive(window: Window, view: View) {
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    fun exitImmersive(window: Window, view: View) {
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
        controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }

    private val shareExecutor by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "uv-share-prep").apply { isDaemon = true } }
    }
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * Calls [onReady] on the main thread with a URI other apps can read. content:// URIs pass straight through. Other apps cannot
     * read file:// URIs, so those are copied behind our FileProvider ([ShareCache]) on a worker thread, never on the UI thread.
     */
    private fun withGrantableUri(context: Context, uri: Uri, onReady: (Uri) -> Unit) {
        val path = uri.path
        if (uri.scheme != "file" || path == null) { onReady(uri); return }
        val app = context.applicationContext
        shareExecutor.execute {
            val shared = try { ShareCache.uriForLocalFile(app, File(path)) } catch (_: Exception) { null }
            mainHandler.post {
                val activity = context as? Activity
                if (activity != null && (activity.isFinishing || activity.isDestroyed)) return@post
                if (shared == null) Toast.makeText(context, "Couldn't prepare the file for sharing", Toast.LENGTH_LONG).show() else onReady(shared)
            }
        }
    }

    fun share(context: Context, uriIn: Uri, fileName: String?) {
        withGrantableUri(context, uriIn) { uri ->
            val send = Intent(Intent.ACTION_SEND).apply {
                type = FileTypeDetector.mimeForName(fileName ?: "")
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(fileName ?: "Shared file", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                context.startActivity(Intent.createChooser(send, "Share file"))
            } catch (_: Exception) {
                Toast.makeText(context, "No app can share this file", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openWithAnotherApp(context: Context, uriIn: Uri, mimeType: String?) {
        withGrantableUri(context, uriIn) { uri ->
            val open = Intent(Intent.ACTION_VIEW).apply {
                // Keep the content URI and MIME type together; separate setters clear each other.
                setDataAndType(uri, mimeType ?: "*/*")
                clipData = ClipData.newRawUri("File", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (Build.VERSION.SDK_INT >= 24) {
                    putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(
                        android.content.ComponentName(context, MainActivity::class.java)
                    ))
                }
            }
            try {
                context.startActivity(Intent.createChooser(open, "Open with"))
            } catch (_: Exception) {
                Toast.makeText(context, "No compatible app found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun showFileInfo(context: Context, uri: Uri, extra: String? = null) {
        val name = FileTypeDetector.getFileName(context, uri) ?: "Unknown file"
        val type = FileTypeDetector.mimeForName(name)
        val size = FileTypeDetector.getSize(context, uri)
        val lines = buildString {
            append("Name\n$name\n\n")
            append("Type\n$type\n\n")
            append("Size\n${formatSize(size)}\n\n")
            append("URI\n$uri")
            if (!extra.isNullOrBlank()) append("\n\n$extra")
        }
        AlertDialog.Builder(context)
            .setTitle("File information")
            .setMessage(lines)
            .setPositiveButton("OK", null)
            .show()
    }

    fun formatSize(size: Long?): String {
        if (size == null || size < 0) return "Unknown"
        if (size < 1024) return "$size B"
        val kb = size / 1024.0
        if (kb < 1024) return "${DecimalFormat("0.##").format(kb)} KB"
        val mb = kb / 1024.0
        if (mb < 1024) return "${DecimalFormat("0.##").format(mb)} MB"
        val gb = mb / 1024.0
        return "${DecimalFormat("0.##").format(gb)} GB"
    }

    fun shareCacheFile(context: Context, file: File, originalName: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        share(context, uri, originalName)
    }
}
