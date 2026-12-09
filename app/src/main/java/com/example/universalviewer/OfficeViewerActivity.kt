package com.example.universalviewer

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.office.AndroidImageEncoder
import com.example.universalviewer.office.OfficeDocument
import com.example.universalviewer.office.OfficeEngine
import com.example.universalviewer.office.OfficeKind
import com.example.universalviewer.office.OfficeLayout
import com.example.universalviewer.office.OfficeTheme
import com.example.universalviewer.office.ZipOfficePackage
import com.example.universalviewer.zip.ZipArchive
import java.io.ByteArrayInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Word, Excel and PowerPoint (and OpenDocument) files shown the way they look: pages with their fonts, tables, pictures and
 * charts; slides with their shapes; spreadsheets as real grids with number formats. Everything is rendered locally to HTML and
 * shown in a locked-down WebView (no scripts, no network, no file or content access); links ask before they open.
 *
 * Bottom dock, per format: zoom out / zoom in, layout (page <-> reflow / all slides <-> one slide / real widths <-> fit),
 * and search. Slides add previous / next / slide picker / notes; workbooks add previous / next / sheet picker.
 * If a file cannot be rendered (damaged, unsupported variant) the text-only reader opens instead.
 */
class OfficeViewerActivity : AppCompatActivity() {

    private companion object {
        const val BASE_URL = "https://office.invalid/"
        const val ZOOM_STEP = 1.25f
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private lateinit var extension: String
    private lateinit var root: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var hint: HintPill
    private var web: WebView? = null
    private var loadingView: View? = null
    private var doc: OfficeDocument? = null
    private var zip: ZipArchive? = null
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-office") }
    private var alt = false
    private var unit = 0
    private var scale = 1f
    private var fitScale = 0f
    private var pendingFraction = -1f
    private var pendingScrollY = -1
    private var generation = 0
    private var closed = false

    // dock
    private var dock: ViewerDock? = null
    private lateinit var zoomOutCell: ViewerDock.Cell
    private lateinit var zoomInCell: ViewerDock.Cell
    private lateinit var layoutCell: ViewerDock.Cell
    private var zoomLabel: ViewerDock.Cell? = null
    private var unitLabel: ViewerDock.Cell? = null
    private var prevCell: ViewerDock.Cell? = null
    private var nextCell: ViewerDock.Cell? = null
    private var notesCell: ViewerDock.Cell? = null

    // search
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Document"
        extension = FileTypeDetector.extensionOf(fileName)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { finish() },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, doc?.limitations?.joinToString("\n")) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            menuProvider = {
                val d = doc
                if (d == null) emptyList() else listOf(
                    MenuAction("about", "About this view", R.drawable.ic_doc, subtitle = "What is and isn't shown") { showAbout(d) },
                    MenuAction("text_only", "Text only", R.drawable.ic_text_a, subtitle = "Simplified reader") { openTextOnly() }
                )
            },
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName)
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        buildSearchBar()
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        hint = HintPill(content, bottomMarginDp = 14)
        setContentView(root)
        loadingView = ViewerUi.loadingScreen(this, "Opening…")
        content.addView(loadingView, 0, ViewGroup.LayoutParams(-1, -1))
        worker.execute { openDocument() }
    }

    // ---- loading ------------------------------------------------------------------------------------------

    private fun theme(): OfficeTheme = if (UvTheme.palette.dark) OfficeTheme.DARK else OfficeTheme.LIGHT

    private fun openDocument() {
        try {
            val source = AndroidSources.open(this, uri, spillTag = "office")
            val z = try { ZipArchive.open(source, maxEntries = ArchivePolicy.MAX_ENTRIES) } catch (e: Throwable) { source.close(); throw e }
            zip = z
            val d = OfficeEngine.open(ZipOfficePackage(z), extension, AndroidImageEncoder())
            alt = ViewerStateStore.officeAltLayout(this, d.kind.ordinal)
            val saved = ViewerStateStore.documentPosition(this, uri)
            when (d.kind) {
                OfficeKind.DOCUMENT -> pendingFraction = saved / 10000f
                OfficeKind.SLIDES -> { unit = saved.coerceIn(0, (d.unitCount - 1).coerceAtLeast(0)); }
                OfficeKind.SHEETS -> unit = saved.coerceIn(0, (d.unitCount - 1).coerceAtLeast(0))
            }
            doc = d
            val html = d.html(unit, if (alt) OfficeLayout.ALT else OfficeLayout.PAGE, theme())
            runOnUiThread { if (!closed) onDocumentReady(d, html) }
        } catch (t: Throwable) {
            runOnUiThread { if (!closed) fallBack(t) }
        }
    }

    /** The text-only reader handles anything this renderer cannot (damaged parts, odd variants, very large files). */
    private fun fallBack(@Suppress("UNUSED_PARAMETER") reason: Throwable) {
        openTextOnly()
    }

    private fun openTextOnly() {
        startActivity(Intent(this, DocumentViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, FileTypeDetector.mimeForName(fileName))
            clipData = android.content.ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        finish()
    }

    private fun onDocumentReady(d: OfficeDocument, html: String) {
        loadingView?.let { content.removeView(it) }
        val w = buildWebView()
        web = w
        content.addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        buildDock(d)
        load(html)
        syncDock()
    }

    private fun buildWebView(): WebView {
        val p = UvPalette.from(this)
        return WebView(this).apply {
            setBackgroundColor(if (p.dark) 0xFF0B0B0B.toInt() else 0xFFE4E4E4.toInt())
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
                loadWithOverviewMode = true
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

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                    WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

                override fun onPageFinished(view: WebView, url: String?) {
                    view.postDelayed({ if (!closed) afterLayout() }, 280)
                }

                override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) {
                    this@OfficeViewerActivity.scale = newScale
                    if (fitScale <= 0f) fitScale = newScale
                    syncZoom()
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    content.removeAllViews()
                    web = null
                    content.addView(ViewerUi.errorScreen(this@OfficeViewerActivity, "The page could not be displayed.") {
                        ViewerUtils.openWithAnotherApp(this@OfficeViewerActivity, uri, FileTypeDetector.mimeForName(fileName))
                    }, ViewGroup.LayoutParams(-1, -1))
                    return true
                }
            }
            setOnScrollChangeListener { _, _, y, _, _ -> onScrolled(y) }
            setFindListener { ordinal, count, done -> if (done) searchCount.text = if (count == 0) "0" else "${ordinal + 1}/$count" }
        }
    }

    private fun load(html: String) {
        fitScale = 0f
        web?.loadDataWithBaseURL(BASE_URL, html, "text/html", "utf-8", null)
    }

    @Suppress("DEPRECATION")
    private fun afterLayout() {
        val w = web ?: return
        if (fitScale <= 0f) { fitScale = w.scale.takeIf { it > 0f } ?: 1f; scale = fitScale }
        val d = doc ?: return
        if (pendingScrollY >= 0) { w.scrollTo(0, pendingScrollY); pendingScrollY = -1 }
        else if (pendingFraction > 0f && d.kind == OfficeKind.DOCUMENT) {
            val range = ((w.contentHeight * scale).toInt() - w.height).coerceAtLeast(0)
            w.scrollTo(0, (pendingFraction * range).toInt())
        }
        pendingFraction = -1f
        if (d.kind == OfficeKind.SLIDES && !alt && unit > 0) scrollToSlide(unit, smooth = false)
        syncZoom(); syncDock()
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

    // ---- dock ---------------------------------------------------------------------------------------------

    private fun buildDock(d: OfficeDocument) {
        val dk = ViewerDock(this)
        dock = dk
        val slides = d.kind == OfficeKind.SLIDES
        val sheets = d.kind == OfficeKind.SHEETS
        if (slides || sheets) {
            prevCell = dk.button(R.drawable.ic_chevron_left, if (slides) "Previous slide" else "Previous sheet", caption = "Prev") { step(-1) }
            unitLabel = dk.label(minWidthDp = 56, caption = if (slides) "Slide" else "Sheet").apply { setOnClickListener { pickUnit() } }
            nextCell = dk.button(R.drawable.ic_chevron_right, if (slides) "Next slide" else "Next sheet", caption = "Next") { step(1) }
        }
        zoomOutCell = dk.button(R.drawable.ic_zoom_out, "Zoom out", caption = "Zoom out") { zoom(1f / ZOOM_STEP) }
        if (!slides && !sheets) zoomLabel = dk.label(minWidthDp = 50, caption = "Zoom").apply { setOnClickListener { resetZoom() } }
        zoomInCell = dk.button(R.drawable.ic_zoom_in, "Zoom in", caption = "Zoom in") { zoom(ZOOM_STEP) }
        layoutCell = dk.button(R.drawable.ic_page_relative, "Layout", caption = "Layout") { toggleLayout() }
        if (slides) notesCell = dk.button(R.drawable.ic_text_select, "Speaker notes", caption = "Notes") { showNotes() }
        else dk.button(R.drawable.ic_search, "Search", caption = "Search") { toggleSearch() }
        dk.attachTo(root)
    }

    private fun syncDock() {
        val d = doc ?: return
        val dk = dock ?: return
        val slides = d.kind == OfficeKind.SLIDES
        val sheets = d.kind == OfficeKind.SHEETS
        val labelText = d.layoutLabel(if (alt) OfficeLayout.ALT else OfficeLayout.PAGE)
        layoutCell.contentDescription = "Layout: $labelText. Tap to change."
        layoutCell.tooltipText = layoutCell.contentDescription
        layoutCell.setImageResource(when (d.kind) {
            OfficeKind.DOCUMENT -> if (alt) R.drawable.ic_reflow else R.drawable.ic_page_relative
            OfficeKind.SLIDES -> if (alt) R.drawable.ic_single_page else R.drawable.ic_continuous
            OfficeKind.SHEETS -> if (alt) R.drawable.ic_fit_width else R.drawable.ic_table
        })
        if (slides || sheets) {
            val count = d.unitCount
            val shown = if (slides) unit + 1 else unit + 1
            unitLabel?.setValue("$shown / $count")
            if (sheets) unitLabel?.setCaption(d.unitName(unit).let { if (it.length > 9) it.take(8) + "…" else it })
            prevCell?.let { dk.setEnabled(it, unit > 0) }
            nextCell?.let { dk.setEnabled(it, unit < count - 1) }
            notesCell?.let { dk.setEnabled(it, d.notes(unit) != null) }
        }
        syncZoom()
    }

    private fun syncZoom() {
        val base = if (fitScale > 0f) fitScale else 1f
        val rel = (scale / base)
        zoomLabel?.setValue("${(rel * 100).roundToInt()}%")
        if (::zoomOutCell.isInitialized) dock?.let { it.setEnabled(zoomOutCell, rel > 0.3f); it.setEnabled(zoomInCell, rel < 8f) }
    }

    private fun zoom(factor: Float) {
        try { web?.zoomBy(factor) } catch (_: Exception) { }
    }

    private fun resetZoom() {
        if (fitScale > 0f && scale > 0f) zoom(fitScale / scale)
    }

    // ---- layout / navigation ----------------------------------------------------------------------------

    private fun toggleLayout() {
        val d = doc ?: return
        alt = !alt
        ViewerStateStore.saveOfficeAltLayout(this, d.kind.ordinal, alt)
        hint.show(d.layoutLabel(if (alt) OfficeLayout.ALT else OfficeLayout.PAGE))
        rerender(keepPosition = true)
    }

    private fun setUnit(index: Int) {
        val d = doc ?: return
        val next = index.coerceIn(0, (d.unitCount - 1).coerceAtLeast(0))
        if (next == unit && !(d.kind == OfficeKind.SLIDES && !alt)) return
        if (d.kind == OfficeKind.SLIDES && !alt) { unit = next; scrollToSlide(next, smooth = true); syncDock(); return }
        unit = next
        rerender(keepPosition = false)
    }

    private fun step(delta: Int) = setUnit(unit + delta)

    private fun pickUnit() {
        val d = doc ?: return
        if (d.unitCount <= 1) return
        val opts = (0 until d.unitCount).map { i -> ViewerUi.ChoiceOption(d.unitName(i)) }
        ViewerUi.showChoiceDialog(this, if (d.kind == OfficeKind.SLIDES) "Go to slide" else "Sheets", opts, unit) { setUnit(it) }
    }

    /** Re-renders on the worker thread (renderers keep per-render state) and swaps the page in. */
    private fun rerender(keepPosition: Boolean) {
        val d = doc ?: return
        val w = web
        val ticket = ++generation
        if (keepPosition && w != null) {
            @Suppress("DEPRECATION")
            val range = ((w.contentHeight * scale).toInt() - w.height).coerceAtLeast(1)
            pendingFraction = if (d.kind == OfficeKind.DOCUMENT) w.scrollY.toFloat() / range else -1f
        }
        val layout = if (alt) OfficeLayout.ALT else OfficeLayout.PAGE
        val u = unit
        val theme = theme()
        worker.execute {
            try {
                val html = d.html(u, layout, theme)
                runOnUiThread { if (!closed && ticket == generation) { load(html); syncDock() } }
            } catch (t: Throwable) {
                runOnUiThread { if (!closed) Toast.makeText(this, "This page could not be displayed", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun slideTopPx(index: Int): Float {
        val d = doc ?: return 0f
        return ((d.slideTopPx + index * d.slideStridePx) * scale).toFloat()
    }

    private fun scrollToSlide(index: Int, smooth: Boolean) {
        val w = web ?: return
        val y = slideTopPx(index).toInt()
        if (smooth) w.post { w.scrollTo(0, y) } else w.scrollTo(0, y)
    }

    private fun onScrolled(y: Int) {
        val d = doc ?: return
        if (d.kind != OfficeKind.SLIDES || alt || d.slideStridePx <= 0.0 || scale <= 0f) return
        val css = y / scale - d.slideTopPx + d.slideStridePx * 0.35
        val idx = Math.floor(css / d.slideStridePx).toInt().coerceIn(0, (d.unitCount - 1).coerceAtLeast(0))
        if (idx != unit) { unit = idx; syncDock() }
    }

    private fun showNotes() {
        val d = doc ?: return
        val text = d.notes(unit) ?: return
        AlertDialog.Builder(this).setTitle("Notes for slide ${unit + 1}").setMessage(text).setPositiveButton("Close", null).show()
    }

    private fun showAbout(d: OfficeDocument) {
        val body = (listOf("Shown with its layout, pictures and formatting as far as this reader supports.") + d.limitations).joinToString("\n\n")
        AlertDialog.Builder(this).setTitle("About this view").setMessage(body).setPositiveButton("Close", null).show()
    }

    // ---- search -------------------------------------------------------------------------------------------

    private fun buildSearchBar() {
        val p = UvPalette.from(this)
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(p.bar)
            setPadding(dp(12), dp(4), dp(4), dp(4))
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
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) { startSearch(text.toString()); true } else false
            }
        }
        searchCount = TextView(this).apply { textSize = 13f; setTextColor(p.secondary); setPadding(dp(8), 0, dp(8), 0) }
        searchBar.addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
        searchBar.addView(searchCount)
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_chevron_left, "Previous match", 40, 22) { web?.findNext(false) })
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_chevron_right, "Next match", 40, 22) { web?.findNext(true) })
        searchBar.addView(ViewerUi.iconButton(this, R.drawable.ic_close, "Close search", 40, 22) { toggleSearch() })
        root.addView(searchBar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun toggleSearch() {
        val show = searchBar.visibility != View.VISIBLE
        searchBar.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) { searchInput.requestFocus(); imm.showSoftInput(searchInput, 0) }
        else { web?.clearMatches(); searchCount.text = ""; imm.hideSoftInputFromWindow(searchInput.windowToken, 0) }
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
        hint.release()
        web?.let { w -> content.removeView(w); w.stopLoading(); w.destroy() }
        web = null
        worker.shutdownNow()
        try { zip?.close() } catch (_: Exception) { }
        super.onDestroy()
    }
}
