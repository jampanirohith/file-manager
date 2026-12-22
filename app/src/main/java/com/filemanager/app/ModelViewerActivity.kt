package com.filemanager.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.Collections

/**
 * 3D models: glTF/GLB, OBJ (with its MTL), STL, PLY, Collada, 3MF and FBX. Drag turns the model, two fingers zoom and move it, a double tap
 * puts it back. The drawing is done by three.js (MIT) in a WebView that is locked down like the HTML viewer's: the page is served from
 * this app, not from the internet, and has
 *
 * - no network (every address outside the page's own private origin is refused),
 * - no file access of its own and no JavaScript bridge into the app (it talks to the app only in console lines, see [Model3dLogic.parseLine]),
 * - only what this class hands it: the viewer files from the app's assets, the model itself, and companion files (textures, .bin, .mtl)
 *   that lie in the model's own folder, when that folder can be reached (it needs "All files access").
 *
 * A missing texture is answered with a transparent picture and a missing data file with "not found", so a model still opens, without them,
 * and the Info dialog says what was missing. The original file is never changed.
 */
class ModelViewerActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private lateinit var host: FrameLayout
    private lateinit var webView: WebView
    private lateinit var uri: Uri
    private var fileName = "model"
    private var format: String? = null
    private var facts: Model3dLogic.Facts? = null
    private var problemView: View? = null
    private var wireframe = false
    private var autoRotate = false
    private var gridOn = true
    private var zUp = false
    private var animate = true
    private var background = "dark"
    private val missing: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    private var missingToldAt = 0
    @Volatile private var destroyed = false
    private var sizeBytes: Long? = null
    private var siblingBase: File? = null
    private var siblingChecked = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fileUri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        uri = fileUri
        fileName = FileTypeDetector.getFileName(this, fileUri) ?: fileName
        background = ViewerStateStore.model3dBackground(this)
        gridOn = ViewerStateStore.model3dGrid(this)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            subtitle = ViewerUtils.subtitleFor(this, fileUri, fileName),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, fileUri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, fileUri, infoText()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, fileUri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, fileUri, fileName) },
            menuProvider = { modelMenu() }
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this, 56)))

        webView = WebView(this).apply {
            setBackgroundColor(backgroundColor())
            webViewClient = client
            webChromeClient = chrome
            setDownloadListener { _, _, _, _, _ -> /* a model never starts a download */ }
            isLongClickable = false
        }
        host = FrameLayout(this).apply {
            setBackgroundColor(backgroundColor())
            addView(webView, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        start()
    }

    private fun backgroundColor() = when (background) { "light" -> Color.rgb(0xE9, 0xE9, 0xE9); "grey" -> Color.rgb(0x3B, 0x3B, 0x3B); else -> Color.rgb(0x0B, 0x0B, 0x0B) }

    /** Works out what the file is (off the main thread: it reads the first bytes) and then loads the viewer page. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun start() {
        Thread({
            val head = try { contentResolver.openInputStream(uri)?.use { s -> ByteArray(2048).let { b -> val n = s.read(b); if (n > 0) b.copyOf(n) else null } } } catch (_: Exception) { null }
            val size = FileTypeDetector.getSize(this, uri)
            val kind = Model3dLogic.formatOf(fileName, head)
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                sizeBytes = size
                format = kind
                when {
                    head == null -> showProblem("Couldn't read this file", "The file may have been moved or deleted, or it is no longer shared with this app.")
                    kind == null -> showProblem("Not a 3D model this viewer can open", "Supported: GLB, glTF, OBJ, STL, PLY, DAE, 3MF and FBX.")
                    size != null && size > Model3dLogic.MAX_BYTES -> showProblem("This model is too large", "It is ${ViewerUtils.formatSize(size)}. Models up to ${Model3dLogic.MAX_BYTES / (1024 * 1024)} MB open here; try another app for this one.")
                    else -> load(kind)
                }
            }
        }, "uv-model-probe").start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load(kind: String) {
        val s = webView.settings
        // The page needs scripts and WebGL and nothing else: no storage, no file access, no window of its own, no zoom of the page itself.
        s.javaScriptEnabled = true
        s.domStorageEnabled = false
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.allowFileAccessFromFileURLs = false
        s.allowUniversalAccessFromFileURLs = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(false)
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.mediaPlaybackRequiresUserGesture = true
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        webView.loadUrl("https://$HOST/index.html?ext=$kind")
    }

    // ---- What the page may fetch -----------------------------------------------------------------------------

    private val client = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            val scheme = url.scheme.orEmpty()
            if (scheme != "https" && scheme != "http") return null            // data: and blob: addresses carry their own bytes
            if (scheme != "https" || url.host != HOST) return refused(403, "Blocked")
            if (request.method != "GET") return refused(405, "Method Not Allowed")
            val path = url.path.orEmpty()
            return try {
                when {
                    path == "/index.html" -> asset("viewer3d/index.html", "text/html", "UTF-8")
                    path == "/viewer3d.js" -> asset("viewer3d/viewer3d.js", "text/javascript", "UTF-8")
                    path.startsWith("/draco/") -> when (val name = path.removePrefix("/draco/")) {
                        "draco_wasm_wrapper.js" -> asset("viewer3d/draco/$name", "text/javascript", "UTF-8")
                        "draco_decoder.wasm" -> asset("viewer3d/draco/$name", "application/wasm", null)
                        else -> refused(404, "Not Found")
                    }
                    path == "/model" -> model()
                    path.startsWith("/res/") -> companion(url.encodedPath.orEmpty().removePrefix("/res/"))
                    else -> refused(404, "Not Found")
                }
            } catch (e: Exception) {
                refused(500, "Error")
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true   // the page never navigates anywhere

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // The graphics process died (usually not enough memory for a big model). The activity stays; the person can try again.
            runOnUiThread { if (!destroyed) showProblem("The 3D view stopped", "There wasn't enough memory for this model. Close other apps and try again, or open it in another app.", retry = true) }
            return true
        }
    }

    private fun refused(code: Int, reason: String) = WebResourceResponse("text/plain", "UTF-8", code, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun asset(path: String, mime: String, encoding: String?): WebResourceResponse {
        val headers = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff")
        return WebResourceResponse(mime, encoding, 200, "OK", headers, assets.open(path))
    }

    private fun model(): WebResourceResponse {
        val stream = contentResolver.openInputStream(uri) ?: return refused(404, "Not Found")
        return WebResourceResponse("application/octet-stream", null, 200, "OK", mapOf("Cache-Control" to "no-store"), stream)
    }

    /** A texture or data file the model refers to, from the model's own folder when it can be reached. */
    private fun companion(encoded: String): WebResourceResponse {
        if (!siblingChecked) {
            siblingChecked = true
            siblingBase = if (SiblingFiles.hasAccess(this)) SiblingFiles.resolvePath(this, uri)?.parentFile else null
        }
        val base = siblingBase
        val file = if (base != null) Model3dLogic.companionFile(base, encoded) else null
        if (file == null) {
            missing += java.net.URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8").take(80)
            // A missing picture becomes a clear one so the model still opens; anything else is a real "not found".
            return if (Model3dLogic.isImageName(encoded.substringBefore('?'))) WebResourceResponse("image/png", null, 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(Model3dLogic.TRANSPARENT_PNG))
            else refused(404, "Not Found")
        }
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"; "bmp" -> "image/bmp"
            else -> "application/octet-stream"
        }
        return WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), FileInputStream(file))
    }

    // ---- What the page says --------------------------------------------------------------------------------------

    private val chrome = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            val line = Model3dLogic.parseLine(message.message()) ?: return true   // anything else the page prints is ignored
            runOnUiThread { if (!destroyed) onPage(line) }
            return true
        }
    }

    private fun onPage(line: Model3dLogic.Line) {
        when (line.kind) {
            "ready" -> {
                val f = Model3dLogic.parseFacts(line.payload)
                facts = f
                zUp = f?.zUp ?: false
                applyChoices()
                if (missing.size > missingToldAt) {
                    missingToldAt = missing.size
                    Toast.makeText(this, "Some files this model uses weren't found next to it. See File information.", Toast.LENGTH_LONG).show()
                }
            }
            "error" -> {
                val (code, text) = Model3dLogic.errorOf(line.payload) ?: ("script" to "")
                val title = when (code) {
                    "webgl", "context" -> "3D can't be shown here"
                    "read" -> "Couldn't read this file"
                    "type" -> "Not a 3D model this viewer can open"
                    else -> "This file can't be opened as a 3D model"
                }
                showProblem(title, text.ifBlank { "The file may be damaged, or use a feature this viewer doesn't have." })
            }
            "missing" -> Regex("\"what\":\"([^\"]*)\"").find(line.payload)?.groupValues?.get(1)?.let { missing += it.take(80) }
        }
    }

    /** Sends the remembered choices to a page that has just finished loading. */
    private fun applyChoices() {
        run("fm3d.setBackground('$background')")
        run("fm3d.setGrid($gridOn)")
    }

    private fun run(script: String) {
        if (::webView.isInitialized && !destroyed) webView.evaluateJavascript("try{$script}catch(e){}", null)
    }

    // ---- Menu ------------------------------------------------------------------------------------------------------

    private fun modelMenu(): List<MenuAction> = buildList {
        if (facts == null) return@buildList
        add(MenuAction("reset", "Reset view", R.drawable.ic_reload, MenuGroup.VIEWER) { run("fm3d.resetView()") })
        add(MenuAction("rotate", if (autoRotate) "Stop turning" else "Turn automatically", R.drawable.ic_rotate, MenuGroup.VIEWER) { autoRotate = !autoRotate; run("fm3d.setAutoRotate($autoRotate)") })
        add(MenuAction("wire", if (wireframe) "Show solid" else "Show wireframe", R.drawable.ic_cube, MenuGroup.VIEWER) { wireframe = !wireframe; run("fm3d.setWireframe($wireframe)") })
        add(MenuAction("up", if (zUp) "Treat Y as up" else "Treat Z as up", R.drawable.ic_sort_arrows, MenuGroup.VIEWER,
            subtitle = "If the model lies on its side") { zUp = !zUp; run("fm3d.setZUp($zUp)") })
        if ((facts?.animations ?: 0) > 0) add(MenuAction("anim", if (animate) "Pause animation" else "Play animation", if (animate) R.drawable.ic_pause else R.drawable.ic_play, MenuGroup.VIEWER) { animate = !animate; run("fm3d.setAnimation($animate)") })
        add(MenuAction("grid", if (gridOn) "Hide floor grid" else "Show floor grid", R.drawable.ic_grid, MenuGroup.APPEARANCE) { gridOn = !gridOn; ViewerStateStore.saveModel3dGrid(this@ModelViewerActivity, gridOn); run("fm3d.setGrid($gridOn)") })
        add(MenuAction("bg", "Background", R.drawable.ic_aspect, MenuGroup.APPEARANCE, subtitle = background.replaceFirstChar { it.uppercase() }) { chooseBackground() })
    }

    private fun chooseBackground() {
        val names = listOf("dark", "grey", "light")
        ViewerUi.showChoiceDialog(
            this, "Background",
            listOf(ViewerUi.ChoiceOption("Dark"), ViewerUi.ChoiceOption("Grey"), ViewerUi.ChoiceOption("Light")),
            names.indexOf(background).coerceAtLeast(0)
        ) { i ->
            background = names[i]
            ViewerStateStore.saveModel3dBackground(this, background)
            run("fm3d.setBackground('$background')")
            webView.setBackgroundColor(backgroundColor()); host.setBackgroundColor(backgroundColor())
        }
    }

    private fun infoText(): String? {
        val f = facts ?: return null
        return Model3dLogic.describe(f, synchronized(missing) { missing.toList() }, SiblingFiles.hasAccess(this))
    }

    // ---- Problems ------------------------------------------------------------------------------------------------------

    private fun showProblem(title: String, message: String, retry: Boolean = false) {
        clearProblem()
        webView.visibility = View.INVISIBLE
        val actions = ArrayList<ViewerUi.ProblemAction>()
        if (retry) actions += ViewerUi.ProblemAction("Try again", primary = true) { clearProblem(); format?.let { facts = null; load(it) } }
        actions += ViewerUi.ProblemAction("Open with another app", primary = !retry) { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) }
        val screen = ViewerUi.problemScreen(this, title, message, actions, details = "File: ${Redact.name(fileName)}")
        problemView = screen
        host.addView(screen, FrameLayout.LayoutParams(-1, -1))
    }

    private fun clearProblem() {
        problemView?.let { host.removeView(it) }
        problemView = null
        if (::webView.isInitialized) webView.visibility = View.VISIBLE
    }

    // ---- Lifecycle -------------------------------------------------------------------------------------------------------

    override fun onPause() { if (::webView.isInitialized) webView.onPause(); super.onPause() }
    override fun onResume() { super.onResume(); if (::webView.isInitialized) webView.onResume() }

    override fun onDestroy() {
        destroyed = true
        if (::webView.isInitialized) {
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        /** The page's own private origin; ".invalid" can never be a real site, so nothing here can be mistaken for the internet. */
        const val HOST = "model3d.viewer.invalid"
    }
}
