package com.example.universalviewer

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.example.universalviewer.pdf.PdfDocView
import com.example.universalviewer.pdf.PdfLink
import com.example.universalviewer.pdf.PdfRect
import com.example.universalviewer.pdf.PdfSession
import com.example.universalviewer.pdf.PdfViewState
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The one PDF viewer. Pixels come from the platform PdfRenderer; text, search, selection and links come from the
 * app's own structure reader ([PdfSession]). Pages keep their true proportions; "Relative page sizes" is the
 * default layout, with "Fit width" and "Fit page" selectable. Search hits and selections are transient overlays:
 * nothing is ever written into the document.
 */
class PdfViewerActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var fileUri: Uri
    private lateinit var fileName: String
    private lateinit var contentFrame: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var dock: ViewerDock
    private lateinit var normalGroup: LinearLayout
    private lateinit var selectionGroup: LinearLayout
    private lateinit var pageLabel: ViewerDock.Cell
    private lateinit var layoutButton: ViewerDock.Cell
    private lateinit var zoomOutButton: ViewerDock.Cell
    private lateinit var zoomInButton: ViewerDock.Cell
    private lateinit var hint: HintPill
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var backChip: TextView

    private var docView: PdfDocView? = null
    private var session: PdfSession? = null
    @Volatile private var destroyed = false
    private var opening = true
    private var outline: PdfOutlineResult? = null
    private var outlineLoading = false

    private val thumbExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-pdf-thumb").apply { isDaemon = true } }
    private val thumbCache = object : LruCache<Int, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

    // search
    private class Match(val page: Int, val rects: List<PdfRect>)
    private val matches = ArrayList<Match>()
    private var searchToken = 0
    private var currentMatch = -1
    private var searching = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileUri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, fileUri) ?: "document.pdf"
        val dark = ViewerUtils.isDarkTheme(this)

        ViewerUi.edgeToEdge(this)
        val root = ViewerUi.root(this, dark)
        rootLayout = root
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            context = this,
            title = fileName,
            dark = dark,
            onBack = { finish() },
            onShare = { ViewerUtils.share(this, fileUri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, fileUri, pdfDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, fileUri, "application/pdf") },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, fileUri, fileName) },
            subtitle = ViewerUtils.subtitleFor(this, fileUri, fileName),
            // Frequent PDF tools live in the persistent bottom dock; the overflow keeps file actions plus two PDF extras.
            menu = listOf(
                MenuAction("contents", "Contents", R.drawable.ic_list, subtitle = "Outline and bookmarks") { showContents() },
                MenuAction("print", "Print", R.drawable.ic_print) { PdfContents.print(this, fileUri, fileName) }
            ),
            actions = emptyList()
        )
        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewerUtils.dp(this, 56)))

        contentFrame = FrameLayout(this)
        root.addView(contentFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        contentFrame.addView(ViewerUi.loadingScreen(this, "Opening PDF…"), matchParent())

        buildOverlays()
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    docView?.hasSelection() == true -> docView?.clearSelection()
                    searchBar.isShown -> closeSearch()
                    else -> finish()
                }
            }
        })

        Thread({
            val (opened, failure) = PdfSession.open(applicationContext, fileUri, fileName) { destroyed }
            mainHandler.post {
                opening = false
                if (destroyed || isFinishing) { opened?.close(); return@post }
                if (opened != null) showDocument(opened) else showFailure(failure)
            }
        }, "uv-pdf-open").start()
    }

    private fun matchParent() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    // ---- building the surface -------------------------------------------------------------------------------

    private fun buildOverlays() {
        val dpv = { v: Int -> ViewerUtils.dp(this, v) }

        // One unified dock: page status on the left, document controls on the right. No scrub bar: scrolling, the page
        // pill (tap to jump) and the Pages grid cover navigation. Selecting text swaps the controls for Copy / Share / Done.
        dock = ViewerDock(this)
        normalGroup = dock.group()
        selectionGroup = dock.group().apply { visibility = View.GONE }

        pageLabel = dock.label(minWidthDp = 60, into = normalGroup, caption = "Page").apply {
            contentDescription = "Current PDF page and total pages. Tap to go to a page."
            setOnClickListener { goToPagePrompt() }
        }
        dock.button(R.drawable.ic_search, "Search", normalGroup) { openSearch() }
        dock.button(R.drawable.ic_grid, "Pages", normalGroup) { showThumbnails() }
        zoomOutButton = dock.button(R.drawable.ic_zoom_out, "Zoom out", normalGroup) { docView?.zoomBy(1f / 1.35f) }
        zoomInButton = dock.button(R.drawable.ic_zoom_in, "Zoom in", normalGroup) { docView?.zoomBy(1.35f) }
        layoutButton = dock.button(R.drawable.ic_fit_width, "Page layout", normalGroup, caption = "Layout") { cycleFit() }

        selectionGroup.addView(TextView(this).apply {
            text = "Text selected"
            textSize = 13f
            setTextColor(UvPalette.from(this@PdfViewerActivity).secondary)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpv(10), 0, dpv(5), 0)
        }, LinearLayout.LayoutParams(0, dpv(40), 1f))
        dock.button(R.drawable.ic_copy, "Copy selected text", selectionGroup) { copySelection() }
        dock.button(R.drawable.ic_share, "Share selected text", selectionGroup) { shareSelection() }
        dock.button(R.drawable.ic_check, "Finish text selection", selectionGroup) { docView?.clearSelection() }

        dock.view.visibility = View.GONE
        dock.attachTo(rootLayout)

        // search bar
        searchInput = EditText(this).apply {
            hint = "Search in document"
            setHintTextColor(ViewerUtils.TERTIARY)
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = 16f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setSingleLine(true)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) { runSearch(text.toString()); hideKeyboard(); true } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { if (s.isNullOrEmpty()) clearSearchResults() }
            })
        }
        searchCount = TextView(this).apply { textSize = 13f; setTextColor(ViewerUtils.SECONDARY); setPadding(dpv(6), 0, dpv(6), 0); gravity = Gravity.CENTER }
        val prev = ViewerUi.iconButton(this, R.drawable.ic_prev, "Previous match", sizeDp = 40, iconDp = 20) { stepMatch(-1) }
        val next = ViewerUi.iconButton(this, R.drawable.ic_next, "Next match", sizeDp = 40, iconDp = 20) { stepMatch(1) }
        val close = ViewerUi.iconButton(this, R.drawable.ic_back, "Close search", sizeDp = 40, iconDp = 20) { closeSearch() }
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@PdfViewerActivity, 22, raised = true)
            setPadding(dpv(14), dpv(2), dpv(6), dpv(2))
            addView(searchInput, LinearLayout.LayoutParams(0, dpv(44), 1f))
            addView(searchCount)
            addView(prev); addView(next); addView(close)
            visibility = View.GONE
        }

        // chip that returns from an internal link jump
        backChip = ViewerUi.chip(this, "Back") { }.apply { visibility = View.GONE }
    }

    private fun attachOverlays() {
        val m = ViewerUtils.dp(this, 12)
        contentFrame.addView(searchBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(m, m, m, 0) })
        contentFrame.addView(backChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = m * 5 })
        hint = HintPill(contentFrame, bottomMarginDp = 18)
    }

    private fun showDocument(s: PdfSession) {
        session = s
        val view = PdfDocView(this).apply {
            pageBackdrop = UvPalette.from(this@PdfViewerActivity).pdfBackdrop
            fit = PdfDocView.Fit.values()[ViewerStateStore.pdfFit(this@PdfViewerActivity)]
            attach(s)
            onPageChanged = { page -> onPageShown(page) }
            onLink = { link -> followLink(link) }
            onSelectionChanged = { _ ->
                // A visual selection can legitimately contain only whitespace; use selection state, not trimmed text,
                // so the action dock never disappears while the selection highlight is still present.
                val active = docView?.hasSelection() == true
                selectionGroup.visibility = if (active) View.VISIBLE else View.GONE
                normalGroup.visibility = if (active) View.GONE else View.VISIBLE
            }
            onZoomChanged = { z -> onZoom(z) }
            onTapEmpty = { /* The page/status dock is persistent; taps belong to document gestures. */ }
            onNoTextLayer = { Toast.makeText(this@PdfViewerActivity, if (s.hasTextLayer) "No selectable text on this page" else "This PDF has no readable text layer", Toast.LENGTH_SHORT).show() }
            onRenderError = { /* a failed tile is retried by the next scroll; nothing to tell the user per tile */ }
        }
        docView = view
        contentFrame.removeAllViews()
        contentFrame.addView(view, matchParent())
        attachOverlays()
        dock.view.visibility = View.VISIBLE
        syncLayoutButton()
        onZoom(view.zoom)
        setPageLabel(0)
        view.restore(ViewerStateStore.pdfView(this, fileUri).let { st ->
            PdfViewState(st.page.coerceIn(0, s.pageCount - 1), st.yFraction, st.xFraction, st.zoom)
        })
        view.requestFocus()
    }

    private fun showFailure(failure: PdfSession.Failure?) {
        val message = when (failure?.kind) {
            PdfSession.Kind.REVOKED -> "This app no longer has access to this file.\n\nOpen it again from your file manager or the app that shared it."
            PdfSession.Kind.PASSWORD -> "This PDF is password-protected.\n\nThe built-in renderer can't open protected PDFs here. Open it with another app that supports passwords."
            PdfSession.Kind.EMPTY -> "This PDF contains no pages."
            PdfSession.Kind.TOO_LARGE -> failure.detail ?: "This PDF is too large to open from this source."
            PdfSession.Kind.UNREADABLE -> "Couldn't read this file.\n\n${failure.detail ?: "The source did not provide it."}"
            else -> "This PDF is damaged or uses a feature the built-in renderer can't read.${failure?.detail?.let { "\n\n$it" } ?: ""}"
        }
        dock.view.visibility = View.GONE
        contentFrame.removeAllViews()
        contentFrame.addView(ViewerUi.errorScreen(this, message) { ViewerUtils.openWithAnotherApp(this, fileUri, "application/pdf") }, matchParent())
    }

    // ---- page / zoom / layout -------------------------------------------------------------------------------

    private fun setPageLabel(page: Int) {
        val total = session?.pageCount ?: 0
        pageLabel.setValue("${page + 1} / $total")
    }

    private fun onPageShown(page: Int) = setPageLabel(page)

    private fun onZoom(zoom: Float) {
        val view = docView
        dock.setEnabled(zoomOutButton, view?.canZoomOut() == true)
        dock.setEnabled(zoomInButton, view?.canZoomIn() == true)
        if (view != null && Math.abs(zoom - 1f) > 0.001f) hint.show("${(zoom * 100).roundToInt()}%", 900)
    }

    private fun goToPagePrompt() {
        val s = session ?: return
        PdfContents.askPage(this, docView?.currentPage() ?: 0, s.pageCount) { docView?.scrollToPage(it) }
    }

    /** One tap changes the page layout: relative sizes, then fit width, then fit page, then round again. */
    private fun cycleFit() {
        val view = docView ?: return
        val modes = PdfDocView.Fit.values()
        val next = modes[(view.fit.ordinal + 1) % modes.size]
        view.fit = next
        ViewerStateStore.savePdfFit(this, next.ordinal)
        syncLayoutButton()
        onZoom(view.zoom)
        hint.show(next.label)
    }

    private fun syncLayoutButton() {
        val fit = docView?.fit ?: return
        val icon = when (fit) {
            PdfDocView.Fit.RELATIVE -> R.drawable.ic_page_relative
            PdfDocView.Fit.WIDTH -> R.drawable.ic_fit_width
            PdfDocView.Fit.PAGE -> R.drawable.ic_fit_page
        }
        layoutButton.setImageResource(icon)
        layoutButton.contentDescription = "Page layout: ${fit.label}. Tap to change."
        layoutButton.tooltipText = "Page layout: ${fit.label}"
    }

    // ---- links ----------------------------------------------------------------------------------------------

    private fun followLink(link: PdfLink) {
        val s = session ?: return
        val uri = link.uri
        if (uri != null) { LinkSupport.confirmAndOpen(this, uri); return }
        if (link.pageIndex in 0 until s.pageCount) {
            val view = docView ?: return
            val before = view.state()
            view.scrollToPage(link.pageIndex)
            backChip.text = "← Back to page ${before.page + 1}"
            backChip.setOnClickListener { view.restore(before); backChip.visibility = View.GONE }
            backChip.visibility = View.VISIBLE
            mainHandler.postDelayed({ backChip.visibility = View.GONE }, 7000)
        }
    }

    // ---- contents -------------------------------------------------------------------------------------------

    private fun showContents() {
        outline?.let { PdfContents.show(this, it) { page -> docView?.scrollToPage(page) }; return }
        if (outlineLoading) return
        outlineLoading = true
        Thread({
            val result = PdfContents.load(applicationContext, fileUri, null)
            mainHandler.post {
                outlineLoading = false
                if (destroyed || isFinishing) return@post
                outline = result
                PdfContents.show(this, result) { page -> docView?.scrollToPage(page) }
            }
        }, "uv-pdf-outline").start()
    }

    // ---- search ---------------------------------------------------------------------------------------------

    private fun openSearch() {
        val s = session ?: return
        if (!s.hasTextLayer) {
            Toast.makeText(this, "Search isn't available: this PDF is encrypted, damaged or has no readable text layer", Toast.LENGTH_LONG).show()
            return
        }
        searchBar.visibility = View.VISIBLE
        searchInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(searchInput, 0)
    }

    private fun closeSearch() {
        searchToken++
        searching = false
        clearSearchResults()
        searchInput.setText("")
        searchBar.visibility = View.GONE
        hideKeyboard()
        docView?.requestFocus()
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun clearSearchResults() {
        searchToken++
        searching = false
        matches.clear(); currentMatch = -1
        searchCount.text = ""
        docView?.clearHighlights()
    }

    private fun runSearch(raw: String) {
        val s = session ?: return
        val query = raw.trim()
        clearSearchResults()
        if (query.isEmpty()) return
        val token = ++searchToken
        searching = true
        searchCount.text = "0 / …"
        Thread({
            val pageRects = HashMap<Int, ArrayList<PdfRect>>()
            val found = ArrayList<Match>()
            var textPages = 0
            var total = 0
            var lastPost = 0L
            for (page in 0 until s.pageCount) {
                if (token != searchToken || destroyed) return@Thread
                val t = try { s.textOf(page) } catch (_: Exception) { null }
                if (t != null) {
                    textPages++
                    for (hit in t.find(query)) {
                        val rects = t.rectsFor(hit[0], hit[1])
                        if (rects.isEmpty()) continue
                        found.add(Match(page, rects))
                        pageRects.getOrPut(page) { ArrayList() }.addAll(rects)
                        total++
                    }
                }
                val now = System.currentTimeMillis()
                if (total >= MAX_MATCHES) break
                if (now - lastPost > 250 || page == s.pageCount - 1) {
                    lastPost = now
                    val snapshotMatches = ArrayList(found)
                    val snapshotRects = HashMap<Int, List<PdfRect>>(pageRects)
                    val progress = page + 1
                    mainHandler.post { if (token == searchToken) applySearchProgress(snapshotMatches, snapshotRects, progress, s.pageCount, false, textPages) }
                }
            }
            val finalMatches = ArrayList(found)
            val finalRects = HashMap<Int, List<PdfRect>>(pageRects)
            val tp = textPages
            mainHandler.post { if (token == searchToken) applySearchProgress(finalMatches, finalRects, s.pageCount, s.pageCount, true, tp) }
        }, "uv-pdf-search").start()
    }

    private fun applySearchProgress(found: List<Match>, rects: Map<Int, List<PdfRect>>, progress: Int, pages: Int, done: Boolean, textPages: Int) {
        val hadNone = matches.isEmpty()
        matches.clear(); matches.addAll(found)
        if (hadNone && matches.isNotEmpty()) currentMatch = nearestMatchFromCurrentPage()
        if (done) searching = false
        updateHighlights(rects)
        searchCount.text = when {
            matches.isNotEmpty() -> "${currentMatch + 1} / ${matches.size}${if (done) "" else "+"}"
            !done -> "Searching $progress/$pages"
            textPages == 0 -> "No text"
            else -> "No matches"
        }
        if (done && textPages == 0) Toast.makeText(this, "This PDF has no text layer to search; it may be a scan", Toast.LENGTH_LONG).show()
        if (hadNone && matches.isNotEmpty()) revealCurrent()
    }

    private var lastRects: Map<Int, List<PdfRect>> = emptyMap()

    private fun updateHighlights(rects: Map<Int, List<PdfRect>>) {
        lastRects = rects
        val m = matches.getOrNull(currentMatch)
        docView?.setHighlights(rects, m?.page ?: -1, m?.rects?.firstOrNull())
    }

    private fun nearestMatchFromCurrentPage(): Int {
        val page = docView?.currentPage() ?: 0
        val i = matches.indexOfFirst { it.page >= page }
        return if (i >= 0) i else 0
    }

    private fun revealCurrent() {
        val m = matches.getOrNull(currentMatch) ?: return
        updateHighlights(lastRects)
        docView?.scrollToRect(m.page, m.rects.first())
    }

    private fun stepMatch(dir: Int) {
        if (matches.isEmpty()) return
        currentMatch = ((currentMatch + dir) % matches.size + matches.size) % matches.size
        searchCount.text = "${currentMatch + 1} / ${matches.size}${if (searching) "+" else ""}"
        revealCurrent()
    }

    // ---- selection ------------------------------------------------------------------------------------------

    private fun copySelection() {
        val text = docView?.selectedText() ?: return
        (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("PDF text", text))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun shareSelection() {
        val text = docView?.selectedText() ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share text"))
    }

    private fun selectPageText(attempt: Int = 0) {
        val view = docView ?: return
        val s = session ?: return
        if (!s.hasTextLayer) { Toast.makeText(this, "This PDF has no readable text layer", Toast.LENGTH_SHORT).show(); return }
        if (view.selectAllOnPage()) return
        val page = view.currentPage()
        if (view.isTextLoading(page) && attempt < 20) {
            // Large pages may take more than one fixed 600 ms guess; wait only while extraction is actually running.
            mainHandler.postDelayed({ selectPageText(attempt + 1) }, 180)
            return
        }
        Toast.makeText(this, if (view.isTextLoaded(page)) "No selectable text on this page" else "Text is still being prepared; try again shortly", Toast.LENGTH_SHORT).show()
    }

    // ---- thumbnails -----------------------------------------------------------------------------------------

    private fun showThumbnails() {
        val s = session ?: return
        val dpv = { v: Int -> ViewerUtils.dp(this, v) }
        val current = docView?.currentPage() ?: 0
        val thumbW = dpv(104)
        val grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = thumbW
            horizontalSpacing = dpv(8)
            verticalSpacing = dpv(10)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            setPadding(dpv(12), dpv(12), dpv(12), dpv(12))
            clipToPadding = false
        }
        lateinit var dialog: AlertDialog
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = s.pageCount
            override fun getItem(position: Int) = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val cell = (convertView as? LinearLayout) ?: LinearLayout(this@PdfViewerActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(ImageView(this@PdfViewerActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.WHITE) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpv(140)))
                    addView(TextView(this@PdfViewerActivity).apply { textSize = 12f; gravity = Gravity.CENTER; setPadding(0, dpv(4), 0, 0) })
                }
                val image = cell.getChildAt(0) as ImageView
                val label = cell.getChildAt(1) as TextView
                label.text = "${position + 1}"
                label.setTextColor(if (position == current) ViewerUtils.ACCENT else ViewerUtils.SECONDARY)
                image.tag = position
                val cached = thumbCache.get(position)
                image.setImageBitmap(cached)
                if (cached == null) {
                    thumbExecutor.execute {
                        if (destroyed) return@execute
                        val (pw, ph) = s.pageSize(position)
                        // Bound both dimensions; unusual long-strip pages must not allocate a huge thumbnail bitmap.
                        val scale = minOf((thumbW * 1.5f) / pw.coerceAtLeast(1f), dpv(180).toFloat() / ph.coerceAtLeast(1f))
                        val bmp = try {
                            s.renderRegion(position, scale, 0, 0, max(1, (pw * scale).roundToInt()), max(1, (ph * scale).roundToInt()))
                        } catch (_: Throwable) { null }
                        if (bmp != null) {
                            thumbCache.put(position, bmp)
                            mainHandler.post { if (image.tag == position) image.setImageBitmap(bmp) }
                        }
                    }
                }
                return cell
            }
        }
        grid.setOnItemClickListener { _, _, position, _ -> dialog.dismiss(); docView?.scrollToPage(position) }
        dialog = AlertDialog.Builder(this).setTitle("Pages").setView(grid).setNegativeButton("Close", null).create()
        dialog.show()
        grid.post { grid.setSelection(current) }
    }

    // ---- lifecycle ------------------------------------------------------------------------------------------

    override fun onPause() {
        saveState()
        super.onPause()
    }

    private fun saveState() {
        val v = docView ?: return
        if (session == null) return
        ViewerStateStore.savePdfView(this, fileUri, v.state())
    }

    override fun onDestroy() {
        destroyed = true
        searchToken++
        mainHandler.removeCallbacksAndMessages(null)
        if (::hint.isInitialized) hint.release()
        docView?.release()
        thumbExecutor.shutdownNow()
        thumbCache.evictAll()
        val s = session
        session = null
        if (s != null) Thread({ s.close() }, "uv-pdf-close").start()
        super.onDestroy()
    }

    companion object {
        private const val MAX_MATCHES = 5000
    }

    /** Page count from the open document, plus title, author and version when the contents list has been read. */
    private fun pdfDetails(): String {
        val info = (outline as? PdfOutlineResult.Ready)?.info
        val pages = session?.pageCount?.takeIf { it > 0 } ?: info?.pageCount?.takeIf { it > 0 }
        return buildString {
            if (pages != null) append("Pages\n$pages\n\n")
            info?.title?.let { append("Title\n$it\n\n") }
            info?.author?.let { append("Author\n$it\n\n") }
            info?.version?.let { append("PDF version\n$it\n\n") }
            append("Rendered by the built-in viewer. Text search and selection need an unencrypted file with a text layer.")
        }
    }
}
