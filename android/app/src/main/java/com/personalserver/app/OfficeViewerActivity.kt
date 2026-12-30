package com.personalserver.app

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.personalserver.app.io.AndroidSources
import com.personalserver.app.io.readBytes
import com.personalserver.app.office.OfficeDiagnostics
import com.personalserver.app.office.AndroidImageEncoder
import com.personalserver.app.office.OfficeDocument
import com.personalserver.app.office.Fit
import com.personalserver.app.office.WebRequestPolicy
import com.personalserver.app.office.OfficeEngine
import com.personalserver.app.office.OfficeFailure
import com.personalserver.app.office.OfficeFormats
import com.personalserver.app.office.OfficeKind
import com.personalserver.app.office.OfficeLayout
import com.personalserver.app.office.Pager
import com.personalserver.app.office.OfficeTheme
import com.personalserver.app.office.ZipOfficePackage
import com.personalserver.app.zip.ZipArchive
import java.io.ByteArrayInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Word, Excel and PowerPoint (and OpenDocument) files shown the way they look: pages with their fonts, tables, pictures and
 * charts; slides with their shapes; spreadsheets as real grids with number formats. Everything is rendered locally to HTML and
 * shown in a locked-down WebView (no network, no file or content access, and no script except the app's own page script for
 * documents, admitted by its hash); links ask before they open.
 *
 * The screen is the document and a plain top bar: Back, title, Search and More. There is no bottom dock and no permanent zoom
 * control. Every page is scaled to the screen's real width before the WebView sees it (see [Fit]), so the first frame is already
 * the right size on any device and pinch zoom starts from that fit.
 *  - Documents: real pages (Page view) on every screen: each page is scaled to the screen's width, headers, footers and page
 *    numbers repeat, and pinch zoom reads the small print. More has one row for the Reading view (text reflowed to the screen,
 *    easier on a phone); the choice is remembered. Continuous scroll, pinch, selection.
 *  - Slides: one slide fills the canvas; swipe or tap the left / right edge to change slide; a short "3 / 12" appears while
 *    navigating. A small Notes button appears only on a slide that has speaker notes.
 *  - Workbooks: the grid at its real column widths, scrolled and pinched freely; sheet tabs along the bottom (only when there
 *    is more than one sheet) are the sheet navigation.
 * More holds only the common file actions. The WebView owns pinch zoom (one detector, not two).
 *
 * Opening is staged and cancellable (see [OfficeDiagnostics]): source, ZIP directory, model, HTML, WebView. Each stage is timed
 * and the failing stage is logged (never file names or content). When a file cannot be rendered the screen says why in plain
 * words (see [OfficeFailure]) and offers only what can work: the text view when text can really be extracted, Try again for
 * transient problems, and Open with another app.
 */
class OfficeViewerActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "OfficeViewer"
        const val BASE_URL = "https://office.invalid/"
        const val TAP_ZONE = 0.30f
        const val CACHE_ENTRIES = 4
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String

    /** The extension the router chose (the package's own contents beat the file name). */
    private lateinit var extension: String

    /** What the opened package turned out to be; the text reader is told this one. */
    @Volatile private var resolvedExtension: String = ""
    private lateinit var root: LinearLayout
    private lateinit var toolbar: Toolbar
    private lateinit var content: FrameLayout
    private lateinit var hint: HintPill
    private var web: WebView? = null
    private var stateView: View? = null
    private var sheetStrip: HorizontalScrollView? = null
    private var sheetChips: List<TextView> = emptyList()

    @Volatile private var doc: OfficeDocument? = null
    @Volatile private var zip: ZipArchive? = null
    private var failure: OfficeFailure? = null
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-office") }
    private val generation = GenerationToken()
    /** Slides always show one at a time (the "alt" layout); documents use [reflow]; sheets keep their real column widths. */
    private var alt = false
    /** Documents only: true = Reading layout (reflowed to the screen), false = Page layout (as printed, scaled to fit). */
    @Volatile private var reflow = false
    /** The screen the pages are scaled to, in dp. Starts from the configuration, then follows the measured size of the content area. */
    @Volatile private var fit: Fit = Fit(360, 640)
    @Volatile private var renderedFitWidth = 0
    private var spare: WebView? = null
    private var unit = 0
    private var scale = 1f
    private var fitScale = 0f
    private var layoutSettled = false
    private var pendingFraction = -1f
    private var pendingScrollY = -1
    private var closed = false

    /** Rendered pages for slides / sheets, so stepping back and forth does not re-render. Cleared whenever the layout changes. */
    private val htmlCache = object : LinkedHashMap<Int, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?) = size > CACHE_ENTRIES
    }
    @Volatile private var cacheEpoch = 0
    private var diagnostics = OfficeDiagnostics()
    private var webLoadStartedAt = 0L
    private var notesChip: TextView? = null

    // search
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Document"
        extension = ViewerRouter.effectiveExtension(intent, fileName)
        resolvedExtension = extension

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, infoExtra()) },
            onOpenWith = { openWithOther() },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            menuProvider = { viewerMenu() },
            actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { toggleSearch() })
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        buildSearchBar()
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        hint = HintPill(content, bottomMarginDp = 16)
        setContentView(root)

        BackPolicy.install(
            this,
            BackLayer("search", { searchBar.visibility == View.VISIBLE }, { closeSearch() })
        )

        fit = Fit(resources.configuration.screenWidthDp.coerceAtLeast(240), (resources.configuration.screenHeightDp - 100).coerceAtLeast(240))
        watchViewport()
        warmUpAfterFirstFrame()
        showLoading()
        val ticket = generation.next()
        worker.execute {
            val subtitle = ViewerUtils.subtitleFor(this, uri, fileName)
            runOnUiThread { if (!closed) toolbar.subtitle = subtitle }
            openDocument(ticket)
        }
    }

    private fun openWithOther() =
        ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName("file.${resolvedExtension.ifBlank { extension }}"))

    private fun infoExtra(): String? =
        failure?.let { "Why it can't be shown: ${it.message()}" } ?: doc?.limitations?.joinToString("\n")

    // ---- loading ------------------------------------------------------------------------------------------

    private fun theme(): OfficeTheme = if (UvTheme.palette.dark) OfficeTheme.DARK else OfficeTheme.LIGHT

    private fun showLoading() {
        clearState()
        val loading = ViewerUi.loadingScreen(this, "Opening…")
        stateView = loading
        content.addView(loading, 0, ViewGroup.LayoutParams(-1, -1))
    }

    private fun clearState() {
        stateView?.let { content.removeView(it) }
        stateView = null
    }

    private fun closeZip() {
        val z = zip
        zip = null
        try { z?.close() } catch (_: Exception) { }
    }

    private fun aborted(ticket: Int) = closed || !generation.isCurrent(ticket) || Thread.currentThread().isInterrupted

    /** Worker thread. */
    private fun openDocument(ticket: Int) {
        val diag = OfficeDiagnostics().also { diagnostics = it }
        var source: com.personalserver.app.io.RandomAccess? = null
        try {
            diag.begin(OfficeDiagnostics.Stage.OPEN_SOURCE)
            source = AndroidSources.open(this, uri, spillTag = "office", cancelled = { aborted(ticket) })
            if (aborted(ticket)) { source.close(); return }
            diag.begin(OfficeDiagnostics.Stage.ZIP_DIRECTORY)
            val z = try { ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_ENTRIES, cancelled = { aborted(ticket) }) } catch (e: Throwable) { source.close(); throw e }
            zip = z
            // The activity may have closed while the directory was being read; never leave the archive open behind it.
            if (aborted(ticket)) { closeZip(); return }
            diag.begin(OfficeDiagnostics.Stage.MODEL)
            val pkg = ZipOfficePackage(z)
            resolvedExtension = OfficeFormats.sniff(pkg, extension)
            val d = OfficeEngine.open(pkg, resolvedExtension, AndroidImageEncoder())
            if (d.kind == OfficeKind.SLIDES && d.unitCount == 0) throw OfficeEngine.EmptyDocument("The presentation has no slides.")
            if (aborted(ticket)) { closeZip(); return }
            alt = d.kind == OfficeKind.SLIDES
            reflow = desiredReflow()
            val saved = ViewerStateStore.documentPosition(this, uri)
            when (d.kind) {
                OfficeKind.DOCUMENT -> pendingFraction = saved / 10000f
                OfficeKind.SLIDES, OfficeKind.SHEETS -> unit = saved.coerceIn(0, (d.unitCount - 1).coerceAtLeast(0))
            }
            diag.begin(OfficeDiagnostics.Stage.HTML)
            val html = renderHtml(d, unit, altLayout(d))
            diag.end()
            Log.i(TAG, "Rendered kind=${d.kind} as .$resolvedExtension units=${d.unitCount} htmlKB=${html.length / 1024} ${diag.summary()}")
            if (aborted(ticket)) { closeZip(); return }
            runOnUiThread { if (!closed && generation.isCurrent(ticket)) onDocumentReady(d, html) }
        } catch (t: Throwable) {
            val stage = diag.failedStage?.label ?: "unknown"
            if (aborted(ticket)) { closeZip(); return }
            var f = OfficeFailure.classify(t)
            f = OfficeFailure.refineForHead(f, readHeadQuietly(), extension)
            if (f.kind == OfficeFailure.Kind.DAMAGED && OfficeFailure.isOdfEncrypted(odfManifest())) f = OfficeFailure(OfficeFailure.Kind.ENCRYPTED, f.technical)
            Log.w(TAG, "Could not open ${Redact.name(fileName)} (as $resolvedExtension) at stage $stage: ${f.kind} ${f.technical}")
            val canText = textViewWorks(f.kind)
            runOnUiThread { if (!closed && generation.isCurrent(ticket)) showFailure(f, canText) }
        }
    }

    /** First bytes of the file, for telling an encrypted or older-format file from a damaged one. Never throws. */
    private fun readHeadQuietly(): ByteArray? = try {
        AndroidSources.openSeekable(this, uri)?.let { src ->
            try { src.readBytes(0, 16) } finally { src.close() }
        } ?: contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(16)
            var n = 0
            while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            buf.copyOf(n)
        }
    } catch (_: Throwable) { null }

    private fun odfManifest(): String? = try {
        val z = zip
        val entry = z?.find("META-INF/manifest.xml")
        if (z != null && entry != null) String(z.readBytes(entry, 1L * 1024 * 1024), Charsets.UTF_8) else null
    } catch (_: Throwable) { null }

    /** Worker thread (renderers keep per-render state, so every render runs on this one thread). */
    private fun renderHtml(d: OfficeDocument, atUnit: Int, altLayout: Boolean): String {
        val key = cacheKey(d, atUnit, altLayout)
        synchronized(htmlCache) { htmlCache[key]?.let { return it } }
        val screen = fit
        renderedFitWidth = screen.widthPx
        val html = d.html(atUnit, if (altLayout) OfficeLayout.ALT else OfficeLayout.PAGE, theme(), screen)
        if (d.kind != OfficeKind.DOCUMENT) synchronized(htmlCache) { htmlCache[key] = html }
        return html
    }

    /** Which layout the renderer is asked for: slides one at a time, documents per [reflow], sheets at their real column widths. */
    private fun altLayout(d: OfficeDocument): Boolean = when (d.kind) {
        OfficeKind.SLIDES -> true
        OfficeKind.DOCUMENT -> reflow
        OfficeKind.SHEETS -> false
    }

    /** Documents open as real pages on every screen (scaled to the width, pinch to read); the Reading view is the reader's own choice. */
    private fun desiredReflow(): Boolean = ViewerStateStore.documentReading(this)

    private fun cacheKey(d: OfficeDocument, atUnit: Int, altLayout: Boolean): Int =
        if (d.kind == OfficeKind.SLIDES && !altLayout) -1 else atUnit

    /** Worker thread: would the simplified reader show something for this file? Only then is it offered. */
    private fun textViewWorks(kind: OfficeFailure.Kind): Boolean {
        val plausible = kind == OfficeFailure.Kind.DAMAGED || kind == OfficeFailure.Kind.TOO_LARGE ||
            kind == OfficeFailure.Kind.RENDERER || kind == OfficeFailure.Kind.WEBVIEW
        if (!plausible || !OfficeText.isSupported(resolvedExtension)) return false
        var opened: ZipArchive? = null
        return try {
            val archive = zip ?: run {
                val source = AndroidSources.open(this, uri, spillTag = "office")
                ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_ENTRIES).also { opened = it }
            }
            OfficeText.hasContent(OfficeText.extract(archive, resolvedExtension).result)
        } catch (_: Throwable) {
            false
        } finally {
            try { opened?.close() } catch (_: Exception) { }
        }
    }

    // ---- failure ------------------------------------------------------------------------------------------

    private fun failureTitle(kind: OfficeFailure.Kind) = when (kind) {
        OfficeFailure.Kind.NOT_A_PACKAGE -> "Not an Office document"
        OfficeFailure.Kind.LEGACY -> "Older Office format"
        OfficeFailure.Kind.ENCRYPTED -> "Password-protected"
        OfficeFailure.Kind.DAMAGED -> "Can't read this file"
        OfficeFailure.Kind.UNSUPPORTED -> "Format not supported"
        OfficeFailure.Kind.EMPTY -> "Nothing to show"
        OfficeFailure.Kind.TOO_LARGE -> "Too large to display"
        OfficeFailure.Kind.ACCESS -> "Can't access this file"
        OfficeFailure.Kind.IO -> "Couldn't read the file"
        OfficeFailure.Kind.RENDERER -> "Can't show this layout"
        OfficeFailure.Kind.WEBVIEW -> "The page couldn't be displayed"
    }

    private fun showFailure(f: OfficeFailure, textViewAvailable: Boolean) {
        failure = f
        closeSearch()
        web?.let { w -> content.removeView(w); w.stopLoading(); w.destroy() }
        web = null
        removeSheetStrip()
        clearState()
        val actions = ArrayList<ViewerUi.ProblemAction>()
        if (textViewAvailable) actions += ViewerUi.ProblemAction("Open text view", primary = true) { openTextOnly() }
        if (f.kind.retryable) actions += ViewerUi.ProblemAction("Try again", primary = actions.isEmpty()) { retry() }
        actions += ViewerUi.ProblemAction("Open with another app", primary = actions.isEmpty()) { openWithOther() }
        val details = "Reason: ${f.kind.name.lowercase()}\n${f.technical}\nFile: ${Redact.name(fileName)} (opened as .$resolvedExtension)"
        val screen = ViewerUi.problemScreen(this, failureTitle(f.kind), f.message(), actions, details)
        stateView = screen
        content.addView(screen, 0, ViewGroup.LayoutParams(-1, -1))
    }

    private fun retry() {
        failure = null
        doc = null
        synchronized(htmlCache) { htmlCache.clear() }
        cacheEpoch++
        closeZip()
        showLoading()
        val ticket = generation.next()
        worker.execute { openDocument(ticket) }
    }

    /**
     * Hands the file to the simplified reader and leaves. The reader never routes back here, so the two screens can't loop;
     * Back from it returns to whatever app sent the file.
     */
    private fun openTextOnly() {
        val next = Intent(this, DocumentViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, FileTypeDetector.mimeForName(fileName))
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(ViewerRouter.EXTRA_OFFICE_EXTENSION, resolvedExtension.ifBlank { extension })
        }
        try {
            startActivity(next)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the text view: ${Redact.error(e)}")
            Toast.makeText(this, "The text view could not be opened", Toast.LENGTH_SHORT).show()
            return
        }
        BackPolicy.close(this)
    }

    // ---- document ready -----------------------------------------------------------------------------------

    private fun onDocumentReady(d: OfficeDocument, html: String) {
        doc = d
        failure = null
        clearState()
        val w = try {
            (spare ?: createWebView()).also { spare = null; configure(it, d) }
        } catch (t: Throwable) {
            Log.w(TAG, "No WebView could be created: ${Redact.error(t)}")
            showFailure(OfficeFailure(OfficeFailure.Kind.WEBVIEW, "The system web component is not available."), textViewAvailable = false)
            return
        }
        web = w
        content.addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        buildSheetStrip(d)
        buildNotesChip(d)
        load(html)
        syncUi()
        // The content area may have been measured after the page was rendered (first layout, rotation while opening): fit again.
        if (abs(fit.widthPx - renderedFitWidth) > 2) refit()
    }

    // ---- fitting the page to the screen ------------------------------------------------------------------------

    /** Follows the real size of the content area, so rotation, split screen and foldables re-fit the page. Height changes (keyboard) are ignored. */
    private fun watchViewport() {
        content.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            if (w <= 0 || h <= 0 || closed) return@addOnLayoutChangeListener
            val density = resources.displayMetrics.density
            val measured = Fit((w / density).roundToInt(), (h / density).roundToInt())
            val current = fit
            if (abs(measured.widthPx - current.widthPx) <= 2) {
                if (doc == null) fit = measured    // before anything is drawn the exact height is worth having
                return@addOnLayoutChangeListener
            }
            fit = measured
            if (doc != null && web != null) {
                content.removeCallbacks(refitRunnable)
                content.postDelayed(refitRunnable, 120)
            }
        }
    }

    private val refitRunnable = Runnable { if (!closed) refit() }

    /** Renders the current page again for the current screen, keeping the reader's place. */
    private fun refit() {
        val d = doc ?: return
        if (d.kind == OfficeKind.DOCUMENT) reflow = desiredReflow()
        synchronized(htmlCache) { htmlCache.clear() }
        cacheEpoch++
        showUnit(keepPosition = true)
    }

    /** The first WebView of a process takes a while to create. Build it after the first frame, while the "Opening…" screen is up. */
    private fun warmUpAfterFirstFrame() {
        content.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                content.viewTreeObserver.removeOnPreDrawListener(this)
                content.post { if (!closed && spare == null && web == null) spare = try { createWebView() } catch (_: Throwable) { null } }
                return true
            }
        })
    }

    // ---- menu ---------------------------------------------------------------------------------------------

    /** Documents: one row that switches between the pages as printed and text reflowed to the screen. Slides and sheets have none. */
    private fun viewerMenu(): List<MenuAction> {
        val d = doc ?: return emptyList()
        if (d.kind != OfficeKind.DOCUMENT) return emptyList()
        return listOf(
            if (reflow) MenuAction("layout", "Page view", R.drawable.ic_doc, MenuGroup.VIEWER) { setReading(false) }
            else MenuAction("layout", "Reading view", R.drawable.ic_continuous, MenuGroup.VIEWER) { setReading(true) },
        )
    }

    private fun setReading(reading: Boolean) {
        if (reflow == reading || doc?.kind != OfficeKind.DOCUMENT) return
        reflow = reading
        ViewerStateStore.saveDocumentReading(this, reading)
        synchronized(htmlCache) { htmlCache.clear() }
        cacheEpoch++
        showUnit(keepPosition = true)
    }

    /** Pages are fitted to the screen in CSS, so neither the wide viewport nor the overview mode is asked to do it (no double fitting). */
    @SuppressLint("ClickableViewAccessibility")
    private fun createWebView(): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.parseColor(theme().backdrop))
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                domStorageEnabled = false
                databaseEnabled = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                setGeolocationEnabled(false)
                textZoom = 100
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val u = request.url.toString()
                    if (u.startsWith(BASE_URL) && u.contains('#')) return false     // jump inside the document
                    val scheme = request.url.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https" || scheme == "mailto" || scheme == "tel") confirmOpen(request.url)
                    return true
                }

                // Only outside requests are refused. The page's own load (and its inline data: images) must pass: a 403 on those is what
                // shows up as "The webpage at data:text/html… could not be loaded because: net::ERR_HTTP_RESPONSE_CODE_FAILURE".
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (WebRequestPolicy.blocks(request.url.scheme, request.isForMainFrame))
                        WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    else null

                // If the page itself ever fails, say so in the app's own words instead of showing the browser's error page.
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) pageLoadFailed("load error ${error.errorCode}")
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (request.isForMainFrame) pageLoadFailed("http ${errorResponse.statusCode}")
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (webLoadStartedAt > 0L) {
                        Log.i(TAG, "WebView first paint ${android.os.SystemClock.elapsedRealtime() - webLoadStartedAt} ms; open: ${diagnostics.summary()}")
                        webLoadStartedAt = 0L
                    }
                    view.postDelayed({ if (!closed) afterLayout() }, 280)
                }

                override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
                    this@OfficeViewerActivity.scale = newScale
                    if (fitScale <= 0f) { fitScale = newScale; return }
                    if (layoutSettled && oldScale > 0f && abs(newScale - oldScale) / oldScale > 0.004f) {
                        hint.show("${(newScale / fitScale * 100).roundToInt()}%", 700)
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // The WebView is unusable after this; replace it with an explanation and a way to try again.
                    val reason = if (detail.didCrash()) "The page renderer crashed." else "The page renderer was stopped by the system."
                    Log.w(TAG, "Render process gone: $reason")
                    web = null
                    content.removeView(view)
                    view.destroy()
                    showFailure(OfficeFailure(OfficeFailure.Kind.WEBVIEW, reason), textViewAvailable = false)
                    return true
                }
            }
            setFindListener { ordinal, count, done -> if (done) searchCount.text = if (count == 0) "0" else "${ordinal + 1}/$count" }
        }
    }

    private fun pageLoadFailed(technical: String) {
        if (closed || failure != null) return
        Log.w(TAG, "The document page failed to load: $technical")
        runOnUiThread { if (!closed) showFailure(OfficeFailure(OfficeFailure.Kind.WEBVIEW, technical), textViewAvailable = OfficeText.isSupported(resolvedExtension)) }
    }

    private fun configure(w: WebView, d: OfficeDocument) {
        if (d.kind == OfficeKind.SLIDES) attachSlideGestures(w)
    }

    private fun load(html: String) {
        fitScale = 0f
        layoutSettled = false
        webLoadStartedAt = android.os.SystemClock.elapsedRealtime()
        // Script is off for every page except a document laid out as pages, whose page script is the app's own and the only one the page's
        // Content-Security-Policy admits (see Pager).
        web?.settings?.javaScriptEnabled = Pager.wantsScript(html)
        web?.loadDataWithBaseURL(BASE_URL, html, "text/html", "utf-8", null)
    }

    @Suppress("DEPRECATION")
    private fun afterLayout() {
        val w = web ?: return
        if (fitScale <= 0f) { fitScale = w.scale.takeIf { it > 0f } ?: 1f; scale = fitScale }
        layoutSettled = true
        val d = doc ?: return
        if (pendingScrollY >= 0) { w.scrollTo(0, pendingScrollY); pendingScrollY = -1 }
        else if (pendingFraction > 0f && d.kind == OfficeKind.DOCUMENT) {
            val range = ((w.contentHeight * scale).toInt() - w.height).coerceAtLeast(0)
            w.scrollTo(0, (pendingFraction * range).toInt())
        }
        pendingFraction = -1f
        if (d.kind == OfficeKind.SLIDES) hint.show("${unit + 1} / ${d.unitCount}", 1100)
    }

    private fun confirmOpen(url: Uri) {
        val shown = url.toString().let { if (it.length > 120) it.take(117) + "…" else it }
        AlertDialog.Builder(this).setTitle("Open link?").setMessage(shown)
            .setPositiveButton("Open") { _, _ ->
                try { startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE), "Open with")) }
                catch (_: Exception) { Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---- zoom ---------------------------------------------------------------------------------------------

    /** True while the page is magnified past its fitted size; a slide swipe must not steal a pan then. */
    private fun isZoomed() = fitScale > 0f && scale > 0f && abs(scale / fitScale - 1f) > 0.03f

    // ---- navigation ---------------------------------------------------------------------------------------

    private fun setUnit(index: Int) {
        val d = doc ?: return
        val next = index.coerceIn(0, (d.unitCount - 1).coerceAtLeast(0))
        if (next == unit) {
            if (d.kind == OfficeKind.SLIDES) hint.show("${unit + 1} / ${d.unitCount}", 900)
            return
        }
        unit = next
        if (d.kind == OfficeKind.SLIDES) hint.show("${unit + 1} / ${d.unitCount}", 900)
        showUnit(keepPosition = false)
    }

    private fun step(delta: Int) = setUnit(unit + delta)

    /** Shows the current unit: from the cache when it was rendered before, otherwise rendered on the worker and swapped in. */
    private fun showUnit(keepPosition: Boolean) {
        val d = doc ?: return
        val w = web
        if (keepPosition && w != null) {
            @Suppress("DEPRECATION")
            val range = ((w.contentHeight * scale).toInt() - w.height).coerceAtLeast(1)
            pendingFraction = if (d.kind == OfficeKind.DOCUMENT) w.scrollY.toFloat() / range else -1f
        }
        val ticket = generation.next()
        val atUnit = unit
        val altLayout = altLayout(d)
        syncUi()
        worker.execute {
            if (!generation.isCurrent(ticket)) return@execute
            try {
                val html = renderHtml(d, atUnit, altLayout)
                runOnUiThread {
                    if (!closed && generation.isCurrent(ticket)) { load(html); prefetchNeighbours(d) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Re-render failed: ${Redact.error(t)}")
                runOnUiThread { if (!closed) Toast.makeText(this, "This page could not be displayed", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    /** Renders the slides on either side of the current one in the background so the next tap is instant. */
    private fun prefetchNeighbours(d: OfficeDocument) {
        if (d.kind != OfficeKind.SLIDES) return
        val epoch = cacheEpoch
        for (n in listOf(unit + 1, unit - 1)) {
            if (n < 0 || n >= d.unitCount) continue
            if (synchronized(htmlCache) { htmlCache.containsKey(n) }) continue
            try {
                worker.execute {
                    if (closed || epoch != cacheEpoch) return@execute
                    try {
                        val html = d.html(n, OfficeLayout.ALT, theme(), fit)
                        synchronized(htmlCache) { if (epoch == cacheEpoch) htmlCache[n] = html }
                    } catch (_: Throwable) { /* a failed prefetch only means the slide renders when it is opened */ }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { }
        }
    }

    // ---- slide gestures -----------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun attachSlideGestures(w: WebView) {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSlideTap(w, e)
                return false
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (!alt || isZoomed()) return false
                if (abs(velocityX) > 900f && abs(velocityX) > abs(velocityY) * 1.6f) step(if (velocityX < 0) 1 else -1)
                return false
            }
        })
        // The WebView keeps handling pinch, pan and double-tap; the detector only listens in on the same touches.
        w.setOnTouchListener { _, ev -> detector.onTouchEvent(ev); false }
    }

    private fun onSlideTap(w: WebView, e: MotionEvent) {
        val d = doc ?: return
        val hitType = w.hitTestResult.type
        if (hitType == WebView.HitTestResult.SRC_ANCHOR_TYPE || hitType == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) return
        if (alt && !isZoomed() && w.width > 0) {
            val x = e.x / w.width
            when {
                x < TAP_ZONE -> { step(-1); return }
                x > 1f - TAP_ZONE -> { step(1); return }
            }
        }
        hint.show("${unit + 1} / ${d.unitCount}", 1100)
    }

    // ---- sheet tabs ---------------------------------------------------------------------------------------

    private fun removeSheetStrip() {
        sheetStrip?.let { root.removeView(it) }
        sheetStrip = null
        sheetChips = emptyList()
    }

    /** Workbooks with several sheets get a slim tab strip along the bottom, like the spreadsheet apps people already know. */
    private fun buildSheetStrip(d: OfficeDocument) {
        removeSheetStrip()
        if (d.kind != OfficeKind.SHEETS || d.unitCount < 2) return
        val p = UvPalette.from(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        val chips = (0 until d.unitCount).map { i ->
            TextView(this).apply {
                text = d.unitName(i)
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(180)
                minHeight = dp(44)
                minimumHeight = dp(44)
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                isClickable = true
                isFocusable = true
                contentDescription = "${d.unitName(i)}, sheet ${i + 1} of ${d.unitCount}"
                setOnClickListener { setUnit(i) }
            }
        }
        chips.forEach { row.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginEnd = dp(6) }) }
        val strip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = android.graphics.drawable.LayerDrawable(arrayOf(android.graphics.drawable.ColorDrawable(p.bar), android.graphics.drawable.ColorDrawable(p.hairline))).apply {
                setLayerGravity(1, Gravity.TOP); setLayerHeight(1, 1)
            }
            addView(row)
        }
        root.addView(strip, LinearLayout.LayoutParams(-1, dp(48)))
        sheetStrip = strip
        sheetChips = chips
    }

    private fun syncSheetStrip() {
        if (sheetChips.isEmpty()) return
        val p = UvPalette.from(this)
        sheetChips.forEachIndexed { i, chip ->
            val selected = i == unit
            chip.isSelected = selected
            chip.setTextColor(if (selected) p.onAccent else p.foreground)
            val fill = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(if (selected) p.accent else p.pillFill) }
            chip.background = ViewerUi.ripple(this, fill, 22)
        }
        sheetChips.getOrNull(unit)?.let { chip -> sheetStrip?.post { sheetStrip?.smoothScrollTo((chip.left - dp(48)).coerceAtLeast(0), 0) } }
    }

    private fun syncUi() { syncSheetStrip(); syncNotesChip() }

    // ---- speaker notes ------------------------------------------------------------------------------------

    /**
     * A small button over the slide, present only while the current slide actually has speaker notes. It is the one place
     * notes are offered: no menu row that is empty on most slides.
     */
    private fun buildNotesChip(d: OfficeDocument) {
        notesChip?.let { content.removeView(it) }
        notesChip = null
        if (d.kind != OfficeKind.SLIDES) return
        val chip = ViewerUi.chip(this, "Notes") { showNotes() }.apply {
            contentDescription = "Speaker notes for this slide"
            visibility = View.GONE
            elevation = dp(4).toFloat()
        }
        content.addView(chip, FrameLayout.LayoutParams(-2, dp(40), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = dp(16); bottomMargin = dp(16)
        })
        notesChip = chip
        syncNotesChip()
    }

    private fun syncNotesChip() {
        val chip = notesChip ?: return
        val d = doc ?: return
        chip.visibility = if (d.kind == OfficeKind.SLIDES && d.notes(unit) != null) View.VISIBLE else View.GONE
    }

    private fun showNotes() {
        val d = doc ?: return
        val text = d.notes(unit) ?: return
        AlertDialog.Builder(this).setTitle("Notes for slide ${unit + 1}").setMessage(text).setPositiveButton("Close", null).show()
    }

    // ---- search -------------------------------------------------------------------------------------------

    private fun buildSearchBar() {
        val p = UvPalette.from(this)
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.searchBarBackground(this@OfficeViewerActivity)
            setPadding(dp(18), 0, dp(4), 0)
            visibility = View.GONE
        }
        searchInput = EditText(this).apply {
            hint = "Find in this file"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(p.foreground)
            setHintTextColor(p.tertiary)
            textSize = 16f
            background = null
            contentDescription = "Find in this file"
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) { startSearch(text.toString()); true } else false
            }
        }
        searchCount = TextView(this).apply { textSize = 13f; setTextColor(p.secondary); setPadding(dp(8), 0, dp(8), 0) }
        searchBar.addView(searchInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        searchBar.addView(searchCount)
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_chevron_left, "Previous match", 48, 24) { web?.findNext(false) })
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_chevron_right, "Next match", 48, 24) { web?.findNext(true) })
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_close, "Close search", 48, 24) { closeSearch() })
        root.addView(searchBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) })
    }

    private fun toggleSearch() {
        if (searchBar.visibility == View.VISIBLE) { closeSearch(); return }
        val d = doc ?: return
        if (web == null) return
        searchInput.hint = when (d.kind) {
            OfficeKind.DOCUMENT -> "Find in this document"
            OfficeKind.SLIDES -> "Find on this slide"
            OfficeKind.SHEETS -> "Find in this sheet"
        }
        searchBar.visibility = View.VISIBLE
        searchInput.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(searchInput, 0)
    }

    private fun closeSearch() {
        if (!::searchBar.isInitialized || searchBar.visibility != View.VISIBLE) return
        searchBar.visibility = View.GONE
        web?.clearMatches()
        searchCount.text = ""
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun startSearch(q: String) {
        if (q.isBlank()) { web?.clearMatches(); searchCount.text = ""; return }
        web?.findAllAsync(q)
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------

    override fun onPause() {
        super.onPause()
        val d = doc ?: return
        val w = web ?: return
        when (d.kind) {
            OfficeKind.DOCUMENT -> {
                @Suppress("DEPRECATION")
                val range = ((w.contentHeight * scale).toInt() - w.height).coerceAtLeast(1)
                ViewerStateStore.saveDocumentPosition(this, uri, (w.scrollY.toFloat() / range * 10000).toInt().coerceIn(0, 10000))
            }
            else -> ViewerStateStore.saveDocumentPosition(this, uri, unit)
        }
    }

    override fun onDestroy() {
        closed = true
        generation.invalidate()
        if (::hint.isInitialized) hint.release()
        web?.let { w -> content.removeView(w); w.stopLoading(); w.destroy() }
        web = null
        spare?.destroy()
        spare = null
        content.removeCallbacks(refitRunnable)
        worker.shutdownNow()
        closeZip()
        super.onDestroy()
    }
}
