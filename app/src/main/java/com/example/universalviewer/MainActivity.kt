package com.example.universalviewer

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The only externally advertised activity. It receives Open-with (VIEW) and Share (SEND, SEND_MULTIPLE)
 * Intents, forwards each file to its viewer and finishes, so it never stays on screen and never
 * disturbs the calling app's task. There is intentionally no MAIN/LAUNCHER filter.
 */
class MainActivity : Activity() {

    companion object {
        private const val TAG = "UniversalViewerOpen"
        private const val MAX_FILES_PER_SHARE = 10
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Best-effort expiry of temporary share files; never touches files the user saved.
        Thread({ runCatching { SharedTextStore.cleanupExpired(applicationContext) }; TempFileManager.cleanup(applicationContext) }, "uv-cleanup").start()
        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent) {
        Log.i(TAG, "Incoming action=${incoming.action}, type=${incoming.type}, data=${incoming.data}, flags=0x${incoming.flags.toString(16)}, clipItems=${incoming.clipData?.itemCount ?: 0}, extras=${incoming.extras?.keySet()?.joinToString()}")

        val uris = ViewerRouter.allUris(incoming)
        if (uris.isEmpty()) {
            val sharedText = sharedTextOf(incoming)
            if (sharedText != null) {
                saveSharedTextAndOpen(incoming, sharedText)
                return
            }
            val details = buildString {
                appendLine("Action: ${incoming.action}")
                appendLine("MIME type: ${incoming.type}")
                appendLine("Data URI: ${incoming.data}")
                appendLine("ClipData items: ${incoming.clipData?.itemCount ?: 0}")
                appendLine("Extras: ${incoming.extras?.keySet()?.joinToString().orEmpty()}")
                append("Flags: 0x${incoming.flags.toString(16)}")
            }
            Log.e(TAG, "No URI or text could be extracted from incoming intent. $details")
            showProblem("Android launched File Viewer but did not supply a file or any text.", details)
            return
        }

        // Several pictures (or several videos) shared together are one collection to step through, not a pile of windows.
        if (uris.size > 1 && openAsCollection(incoming, uris)) return

        val handled = uris.take(MAX_FILES_PER_SHARE)
        var opened = 0
        var firstFailure: Pair<Uri, Exception>? = null
        for (uri in handled) {
            try {
                routeOne(incoming, uri)
                opened++
            } catch (e: Exception) {
                Log.e(TAG, "Failed to route incoming file URI=$uri", e)
                if (firstFailure == null) firstFailure = uri to e
            }
        }
        if (uris.size > MAX_FILES_PER_SHARE) {
            Toast.makeText(this, "Opened the first $MAX_FILES_PER_SHARE of ${uris.size} files", Toast.LENGTH_LONG).show()
        } else if (opened > 1) {
            Toast.makeText(this, "Opened $opened files, each in its own window", Toast.LENGTH_SHORT).show()
        }
        val failure = firstFailure
        if (opened == 0 && failure != null) {
            val (uri, error) = failure
            showProblem(
                "File Viewer received the file but could not start its viewer.",
                "URI: $uri\nError: ${error.javaClass.name}\n${error.message ?: "No error message"}"
            )
        } else {
            finish()
        }
    }

    private fun openAsCollection(incoming: Intent, uris: List<Uri>): Boolean {
        val limited = uris.take(CollectionPolicy.MAX_ITEMS)
        // Names alone decide here (no content probing per file); anything unrecognised keeps the one-window-per-file behaviour.
        val types = limited.map { u -> FileTypeDetector.getFileName(this, u)?.let { FileClassifier.byName(it) } }
        val kind = CollectionPolicy.collectionKind(types) ?: return false
        val type = if (kind == CollectionPolicy.Kind.IMAGE) FileType.IMAGE else FileType.VIDEO
        return try {
            limited.forEach { ViewerRouter.tryPersist(this, incoming, it) }
            val start = incoming.data?.let { limited.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            startActivity(ViewerRouter.forwardCollectionIntent(this, limited, start, type))
            if (uris.size > limited.size) {
                Toast.makeText(this, "Opened the first ${limited.size} of ${uris.size} files", Toast.LENGTH_LONG).show()
            }
            finish()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open collection", e)
            false // fall back to one window per file
        }
    }

    private fun routeOne(incoming: Intent, uri: Uri) {
        ViewerRouter.tryPersist(this, incoming, uri)
        val name = FileTypeDetector.getFileName(this, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val type = FileTypeDetector.detect(this, uri, incoming.type)
        Log.i(TAG, "Routing name=$name, detected=$type, uri=$uri")
        startActivity(ViewerRouter.forwardIntent(this, uri, name, type))
    }

    /** EXTRA_TEXT, or plain text taken out of EXTRA_HTML_TEXT. Shared HTML is never rendered or executed. */
    private fun sharedTextOf(incoming: Intent): Pair<String, String?>? {
        if (incoming.action != Intent.ACTION_SEND) return null
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT) ?: incoming.getStringExtra(Intent.EXTRA_TITLE)
        val text = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        if (text != null) return text to subject
        val html = incoming.getStringExtra(Intent.EXTRA_HTML_TEXT)?.takeIf { it.isNotBlank() } ?: return null
        val plain = android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        return if (plain.isBlank()) null else plain to subject
    }

    private fun saveSharedTextAndOpen(incoming: Intent, shared: Pair<String, String?>) {
        val (text, subject) = shared
        Thread({
            try {
                val saved = SharedTextStore.save(applicationContext, text, subject)
                runOnUiThread {
                    try {
                        val forward = ViewerRouter.forwardIntent(this, saved.uri, saved.displayName, FileType.TEXT)
                        startActivity(forward)
                        if (!saved.savedToDownloads) {
                            Toast.makeText(this, "Couldn't write to Downloads; showing a private copy", Toast.LENGTH_LONG).show()
                        }
                        finish()
                    } catch (e: Exception) {
                        showProblem("The shared text was saved but could not be opened.", "${e.javaClass.name}: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save shared text", e)
                runOnUiThread { showProblem("Couldn't save the shared text.", "${e.javaClass.name}: ${e.message}") }
            }
        }, "uv-share-text").start()
    }

    /** Only shown for invalid/open-failure cases; this is not a normal app home screen. */
    private fun showProblem(message: String, details: String) {
        ViewerUi.edgeToEdge(this)
        val pad = ViewerUtils.dp(this, 24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, ViewerUtils.dp(this@MainActivity, 32), pad, pad)
            background = ViewerUi.appBackground(this@MainActivity)
        }
        ViewerUi.padForSystemBars(root)
        root.addView(TextView(this).apply {
            text = "Couldn't open this file"
            textSize = 22f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(ViewerUtils.FOREGROUND)
            setPadding(0, 0, 0, ViewerUtils.dp(this@MainActivity, 8))
        }, LinearLayout.LayoutParams(-1, -2))
        root.addView(TextView(this).apply {
            text = message
            textSize = 15f
            setLineSpacing(0f, 1.2f)
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(0, 0, 0, ViewerUtils.dp(this@MainActivity, 20))
        }, LinearLayout.LayoutParams(-1, -2))
        val detailView = TextView(this).apply {
            text = details
            textSize = 12f
            setTextColor(ViewerUtils.SECONDARY)
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            background = ViewerUi.glassBackground(this@MainActivity, 18)
            setPadding(pad, pad, pad, pad)
        }
        root.addView(ScrollView(this).apply { addView(detailView) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val buttonGap = ViewerUtils.dp(this, 10)
        root.addView(ViewerUi.pillButton(this, "Copy diagnostics", primary = true) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("File Viewer diagnostics", "$message\n\n$details"))
            Toast.makeText(this@MainActivity, "Diagnostics copied", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pad })
        root.addView(ViewerUi.pillButton(this, "Close", primary = false) { finish() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = buttonGap })
        setContentView(root)
    }
}
