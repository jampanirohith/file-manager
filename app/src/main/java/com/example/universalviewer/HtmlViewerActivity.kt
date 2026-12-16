package com.example.universalviewer

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.webkit.ConsoleMessage
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.example.universalviewer.html.HtmlAssets
import java.io.ByteArrayInputStream

/**
 * HTML viewer with three modes:
 *
 * - **Rendered, static** (default): JavaScript off, DOM storage off.
 * - **Rendered, interactive** (opt-in per document): JavaScript and DOM storage on, so checkboxes that
 *   toggle, buttons, accordions and the page's own localStorage work. The page still cannot read device
 *   files, cannot use file:// access, and gets no JavaScript bridge into the app.
 * - **Source**: the markup as inert text. Nothing in it ever runs.
 *
 * The document is served from memory under its own private https origin (one per document, so one page's
 * localStorage never leaks into another). Network resources are blocked unless the user allows them; relative
 * files next to the document cannot be reached through a content URI and are reported as missing in
 * "Page diagnostics". External links ask for confirmation. The original file is never modified.
 *
 * Pages that use companion files (CSS, scripts, images, other pages) work once the user grants the folder they live
 * in through the system folder picker. That grant is read-only, scoped to the chosen folder, remembered for this
 * document and never widened to other storage; requests are validated segment by segment ([HtmlAssets]) and bounded
 * ([HtmlAssetFolder]). Nothing here asks for broad storage access.
 */
class HtmlViewerActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private lateinit var webView: WebView
    private lateinit var uri: Uri
    private var fileName = "page.html"
    private var html = ""
    private var loaded = false
    private var sourceMode = false
    private var interactive = false
    private var allowNetwork = false
    private var origin = "https://d-doc.viewer.invalid"
    private val diagnostics = ArrayList<String>()
    private var blockedCount = 0
    private var restoreScrollY = 0
    private var folder: HtmlAssetFolder? = null
    private var pageSegments: List<String> = listOf("index.html")
    private lateinit var hintBar: LinearLayout
    private var hintShown = false
    @Volatile private var destroyed = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) onFolderPicked(tree)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fileUri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        uri = fileUri
        fileName = FileTypeDetector.getFileName(this, fileUri) ?: fileName
        interactive = ViewerStateStore.htmlInteractive(this, fileUri)
        origin = "https://d-" + ViewerStateStore.keyFor(fileUri).take(20) + ".viewer.invalid"
        restoreScrollY = ViewerStateStore.textScrollY(this, fileUri)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            subtitle = ViewerUtils.subtitleFor(this, fileUri, fileName),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, fileUri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, fileUri, modeSummary()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, fileUri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, fileUri, fileName) },
            // Built when the menu opens so each row says what its next tap does. Everything about what a page may load or
            // run sits behind one entry, so script execution is never a one-tap default.
            menuProvider = { pageMenu() }
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this, 56)))

        webView = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            webViewClient = viewerClient
            webChromeClient = chromeClient
            setDownloadListener { url, _, _, _, _ -> note("Blocked download: $url") }
        }
        hintBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@HtmlViewerActivity, 16, raised = true)
            setPadding(ViewerUtils.dp(this@HtmlViewerActivity, 14), ViewerUtils.dp(this@HtmlViewerActivity, 8), ViewerUtils.dp(this@HtmlViewerActivity, 8), ViewerUtils.dp(this@HtmlViewerActivity, 8))
            visibility = android.view.View.GONE
            addView(android.widget.TextView(this@HtmlViewerActivity).apply {
                text = "This page uses files stored next to it."
                textSize = 13f
                setTextColor(ViewerUtils.FOREGROUND)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ViewerUi.chip(this@HtmlViewerActivity, "Choose folder") { showFolderDialog() })
            addView(ViewerUi.chip(this@HtmlViewerActivity, "Dismiss") { visibility = android.view.View.GONE }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ViewerUtils.dp(this@HtmlViewerActivity, 6) })
        }
        root.addView(hintBar, LinearLayout.LayoutParams(-1, -2).apply {
            val m = ViewerUtils.dp(this@HtmlViewerActivity, 10); setMargins(m, m / 2, m, m / 2)
        })
        webHost = FrameLayout(this).apply {
            setBackgroundColor(ViewerUtils.BACKGROUND)
            addView(webView, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(webHost, LinearLayout.LayoutParams(-1, 0, 1f))
        // Pinch zooms the page; assistive services get the same two actions by name instead of on-screen buttons.
        androidx.core.view.ViewCompat.addAccessibilityAction(webView, "Zoom in") { _, _ -> zoom(1.25f); true }
        androidx.core.view.ViewCompat.addAccessibilityAction(webView, "Zoom out") { _, _ -> zoom(1f / 1.25f); true }
        setContentView(root)
        loadFile()
        BackPolicy.install(this,
            BackLayer("web-history", { ::webView.isInitialized && webView.canGoBack() }, { webView.goBack() }))
    }

    private lateinit var webHost: FrameLayout
    private var problemView: android.view.View? = null

    private fun pageMenu(): List<MenuAction> = buildList {
        add(MenuAction("source", if (sourceMode) "Show rendered page" else "Show page source", if (sourceMode) R.drawable.ic_doc else R.drawable.ic_code) { toggleSource() })
        add(MenuAction("reload", "Reload", R.drawable.ic_reload) { saveScroll(); render() })
        add(MenuAction("page_options", "Page options", R.drawable.ic_settings, subtitle = "Scripts, online resources, folder") { showPageOptions() })
        add(MenuAction("diagnostics", "Page diagnostics", R.drawable.ic_list,
            subtitle = if (diagnostics.isEmpty()) "Nothing to report" else "${diagnostics.size} notes") { showDiagnostics() })
    }

    private fun zoom(factor: Float) {
        try { webView.zoomBy(factor) } catch (_: Exception) { /* the page is not laid out yet */ }
    }

    private fun showPageOptions() {
        ViewerUi.showOptionsDialog(this, "Page options", listOf(
            ViewerUi.OptionRow("Interactive mode", "Let this page run JavaScript", R.drawable.ic_bolt, interactive) { toggleInteractive() },
            ViewerUi.OptionRow("Allow online resources", "Images, styles and scripts from the internet", R.drawable.ic_globe, allowNetwork) { toggleNetwork() },
            ViewerUi.OptionRow("Local files folder", folder?.displayName ?: "Pages that use files stored next to them", R.drawable.ic_folder_open) { showFolderDialog() }
        ))
    }

    private fun loadFile() {
        Thread({
            val text = try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytesCapped(MAX_BYTES + 1) }
                if (bytes == null) null else {
                    val truncated = bytes.size > MAX_BYTES
                    val body = if (truncated) bytes.copyOf(MAX_BYTES.toInt()) else bytes
                    if (truncated) note("File larger than ${MAX_BYTES / (1024 * 1024)} MB: only the beginning is shown.")
                    TextDecoding.decodeHtml(body, truncated).text
                }
            } catch (_: Exception) { null }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                if (text == null || text.isBlank()) {
                    showProblem(empty = text != null)
                } else {
                    clearProblem()
                    html = text
                    loaded = true
                    ViewerStateStore.htmlFolder(this, uri)?.let { useFolder(it) }
                    render()
                }
            }
        }, "uv-html-load").start()
    }

    private fun showProblem(empty: Boolean) {
        clearProblem()
        webView.visibility = android.view.View.INVISIBLE
        val screen = ViewerUi.problemScreen(
            this,
            if (empty) "This page is empty" else "Couldn't read this file",
            if (empty) "The file has no content to show." else "The file may have been moved or deleted, or it is no longer shared with this app.",
            listOf(
                ViewerUi.ProblemAction("Try again", primary = true) { clearProblem(); loadFile() },
                ViewerUi.ProblemAction("Open with another app") { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) }
            ),
            details = "File: ${Redact.name(fileName)}"
        )
        problemView = screen
        webHost.addView(screen, FrameLayout.LayoutParams(-1, -1))
    }

    private fun clearProblem() {
        problemView?.let { webHost.removeView(it) }
        problemView = null
        webView.visibility = android.view.View.VISIBLE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun render() {
        if (!loaded) return
        blockedCount = 0
        val s = webView.settings
        // Nothing here ever turns on file access or cross-origin access from file URLs.
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.allowFileAccessFromFileURLs = false
        s.allowUniversalAccessFromFileURLs = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(false)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        if (sourceMode) {
            s.javaScriptEnabled = false
            s.domStorageEnabled = false
            webView.setBackgroundColor(ViewerUtils.BACKGROUND)
            webView.loadDataWithBaseURL(null, sourcePage(), "text/html", "UTF-8", null)
        } else {
            s.javaScriptEnabled = interactive
            s.domStorageEnabled = interactive
            // Rendered pages keep the colours they were authored with; only the chrome around them is black.
            webView.setBackgroundColor(Color.WHITE)
            webView.loadUrl(pageUrl())
        }
    }

    private val viewerClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            val sameOrigin = "${url.scheme}://${url.host}" == origin
            if (sameOrigin) {
                val path = url.path.orEmpty()
                val segments = HtmlAssets.segments(path)
                if (segments == null) {
                    note("Refused unsafe path: $path")
                    return emptyResponse(400, "Bad Request")
                }
                if (segments == pageSegments || (folder == null && request.isForMainFrame)) {
                    return WebResourceResponse(
                        "text/html", "UTF-8", 200, "OK",
                        mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to "frame-ancestors 'none'"),
                        ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
                    )
                }
                return serveCompanion(segments, path)
            }
            if (url.scheme == "http" || url.scheme == "https") {
                if (allowNetwork) return null
                blockedCount++
                note("Blocked online resource: $url")
                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            if ("${url.scheme}://${url.host}" == origin) return false // anchors and same-document navigation
            val scheme = url.scheme.orEmpty()
            val external = scheme in setOf("http", "https", "mailto", "tel", "sms", "geo")
            if (!external) {
                note("Blocked navigation to $url")
                return true
            }
            if (!request.hasGesture()) {
                note("Blocked automatic navigation to $url")
                return true
            }
            confirmExternal(url)
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (!sourceMode && url.startsWith(origin) && !url.contains('#')) {
                // restored once the page has finished
            }
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!sourceMode && restoreScrollY > 0) {
                val y = restoreScrollY
                restoreScrollY = 0
                view.postDelayed({ view.scrollTo(0, y) }, 250)
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            note("Load error ${error.errorCode} for ${request.url}: ${error.description}")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (errorResponse.statusCode != 403) note("HTTP ${errorResponse.statusCode} for ${request.url}")
        }
    }

    private fun emptyResponse(code: Int, reason: String) =
        WebResourceResponse("text/plain", "UTF-8", code, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    /** A file the page asked for next to itself: served from the granted folder, or reported as missing. */
    private fun serveCompanion(segments: List<String>, path: String): WebResourceResponse {
        val f = folder
        if (f == null) {
            note("Missing file next to the document: ${segments.joinToString("/")} (choose the page's folder in \"Local files folder…\")")
            runOnUiThread { showHint() }
            return emptyResponse(404, "Not Found")
        }
        return when (val r = f.lookup(segments)) {
            is HtmlAssetFolder.Lookup.Found -> {
                val mime = r.opened.mime
                WebResourceResponse(
                    mime, if (HtmlAssets.isText(mime)) "UTF-8" else null, 200, "OK",
                    mapOf("Cache-Control" to "no-cache", "X-Content-Type-Options" to "nosniff"), r.opened.stream
                )
            }
            is HtmlAssetFolder.Lookup.Refused -> { note("Refused ${segments.joinToString("/")}: ${r.reason}"); emptyResponse(403, "Refused") }
            HtmlAssetFolder.Lookup.Missing -> { note("Not found in ${f.displayName}: ${segments.joinToString("/")}"); emptyResponse(404, "Not Found") }
        }
    }

    private fun pageUrl(): String = origin + "/" + pageSegments.joinToString("/") { Uri.encode(it) }

    private fun showHint() {
        if (hintShown || folder != null || sourceMode) return
        hintShown = true
        hintBar.visibility = android.view.View.VISIBLE
    }

    // ---- local files folder -------------------------------------------------------------------------------

    private fun showFolderDialog() {
        val current = folder
        val message = "Pages that use CSS, scripts, images or other pages stored next to them need access to that folder. " +
            "Choose the folder that contains this file (or one above it).\n\n" +
            "The viewer can then read only inside that folder, only for this page, and never changes anything in it. " +
            "This is separate from storage access: nothing else on the device becomes readable." +
            (if (current != null) "\n\nCurrent folder: ${current.displayName}" else "")
        val b = AlertDialog.Builder(this).setTitle("Local files folder").setMessage(message)
            .setPositiveButton(if (current != null) "Choose another" else "Choose folder") { _, _ ->
                try { pickFolder.launch(uri) } catch (_: Exception) { pickFolder.launch(null) }
            }
            .setNegativeButton("Cancel", null)
        if (current != null) b.setNeutralButton("Stop using") { _, _ -> stopUsingFolder() }
        b.show()
    }

    private fun onFolderPicked(tree: Uri) {
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
            note("The folder grant could not be kept for next time; it works for this session only.")
        }
        ViewerStateStore.saveHtmlFolder(this, uri, tree)
        hintBar.visibility = android.view.View.GONE
        useFolder(tree)
        if (folder != null) { saveScroll(); render() }
    }

    private fun useFolder(tree: Uri) {
        val f = HtmlAssetFolder(this, tree)
        if (!f.isReadable()) {
            note("The chosen folder can't be read any more (moved, deleted or access withdrawn). Choose it again in \"Local files folder…\".")
            ViewerStateStore.forgetHtmlFolder(this, uri)
            folder = null
            pageSegments = listOf("index.html")
            return
        }
        folder = f
        pageSegments = locatePage(f, tree)
    }

    private fun stopUsingFolder() {
        folder = null
        pageSegments = listOf("index.html")
        hintShown = false
        ViewerStateStore.forgetHtmlFolder(this, uri)
        saveScroll()
        render()
    }

    /** Works out where the opened file sits inside the granted folder so relative links resolve the way the author intended. */
    private fun locatePage(f: HtmlAssetFolder, tree: Uri): List<String> {
        val docId = runCatching { if (DocumentsContract.isDocumentUri(this, uri)) DocumentsContract.getDocumentId(uri) else null }.getOrNull()
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
        if (docId != null && treeId != null) {
            HtmlAssets.relativeSegments(treeId, docId)?.let {
                note("Page located at ${it.joinToString("/")} inside ${f.displayName}.")
                return it
            }
        }
        if (f.hasRootFile(fileName)) {
            note("Page assumed to be at the root of ${f.displayName}.")
            return listOf(fileName)
        }
        note("Couldn't tell where this page sits inside ${f.displayName}; relative paths are resolved from that folder's root.")
        return listOf(fileName)
    }

    private val chromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            note("[console ${message.messageLevel()}] ${message.message()} (${message.sourceId().substringAfterLast('/')}:${message.lineNumber()})")
            return true
        }

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            AlertDialog.Builder(this@HtmlViewerActivity).setMessage(message)
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }.show()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            AlertDialog.Builder(this@HtmlViewerActivity).setMessage(message)
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setNegativeButton("Cancel") { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }.show()
            return true
        }
    }

    private fun confirmExternal(url: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Open link?")
            .setMessage(url.toString())
            .setPositiveButton("Open") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: Exception) {
                    Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- modes ------------------------------------------------------------------------------------------

    private fun toggleSource() {
        sourceMode = !sourceMode
        saveScroll()
        render()
    }

    private fun toggleInteractive() {
        if (interactive) {
            interactive = false
            ViewerStateStore.saveHtmlInteractive(this, uri, false)
            Toast.makeText(this, "Interactive mode off", Toast.LENGTH_SHORT).show()
            sourceMode = false
            render()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Run this page's JavaScript?")
            .setMessage(
                "Interactive mode lets the page's scripts run so checklists, buttons and forms work.\n\n" +
                    "The page cannot read other files on your device and has no connection to this app. " +
                    "Online resources stay blocked unless you allow them. Only turn this on for files you trust."
            )
            .setPositiveButton("Turn on") { _, _ ->
                interactive = true
                sourceMode = false
                ViewerStateStore.saveHtmlInteractive(this, uri, true)
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleNetwork() {
        if (allowNetwork) {
            allowNetwork = false
            Toast.makeText(this, "Online resources blocked", Toast.LENGTH_SHORT).show()
            render()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Allow online resources?")
            .setMessage("Images, styles and (in interactive mode) scripts from the internet will load for this session. The page may contact other servers.")
            .setPositiveButton("Allow") { _, _ -> allowNetwork = true; render() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun modeSummary(): String = buildString {
        append("Mode: ")
        append(when { sourceMode -> "source (inert text)"; interactive -> "rendered, interactive (JavaScript on)"; else -> "rendered, static (JavaScript off)" })
        append("\nOnline resources: ").append(if (allowNetwork) "allowed this session" else "blocked")
        append("\nBlocked online requests: ").append(blockedCount)
        folder?.let {
            append("\nLocal files folder: ").append(it.displayName)
            append(" (").append(it.budget.fileCount).append(" files, ").append(ViewerUtils.formatSize(it.budget.totalBytes)).append(" read)")
        } ?: append("\nLocal files folder: none chosen")
        append("\nThe original file is never modified.")
    }

    private fun showDiagnostics() {
        val text = if (diagnostics.isEmpty()) "Nothing to report: no console messages, blocked resources or load errors." else diagnostics.joinToString("\n\n")
        AlertDialog.Builder(this)
            .setTitle("Page diagnostics")
            .setMessage(modeSummary() + "\n\n" + text)
            .setPositiveButton("OK", null)
            .setNeutralButton("Copy") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Page diagnostics", modeSummary() + "\n\n" + text))
            }
            .show()
    }

    private fun note(message: String) {
        val add = { if (diagnostics.size < 300) diagnostics.add(message) }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) add() else runOnUiThread { add() }
    }

    // ---- pages ------------------------------------------------------------------------------------------

    private fun cssColor(argb: Int): String = String.format("#%06X", argb and 0xFFFFFF)

    private fun sourcePage(): String =
        "<!doctype html><html><head><meta charset='utf-8'>" +
            "<meta name='viewport' content='width=device-width, initial-scale=1'>" +
            "<meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; style-src 'unsafe-inline'\">" +
            "<style>:root{color-scheme:${if (UvTheme.dark) "dark" else "light"}}body{margin:0;background:${cssColor(ViewerUtils.BACKGROUND)};color:${cssColor(ViewerUtils.FOREGROUND)}}" +
            "pre{margin:0;padding:16px;white-space:pre-wrap;word-break:break-word;" +
            "font:13px/1.5 ui-monospace,Menlo,Consolas,monospace}</style></head><body><pre>" +
            android.text.Html.escapeHtml(html) + "</pre></body></html>"

    private fun saveScroll() {
        if (::webView.isInitialized && !sourceMode) ViewerStateStore.saveTextScrollY(this, uri, webView.scrollY)
    }

    private fun java.io.InputStream.readBytesCapped(max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (total < max) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), max - total).toInt())
            if (n < 0) break
            out.write(buffer, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    override fun onPause() {
        saveScroll()
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        destroyed = true
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        const val MAX_BYTES = 8L * 1024 * 1024
    }
}
