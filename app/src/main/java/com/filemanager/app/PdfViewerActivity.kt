package com.filemanager.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import com.filemanager.app.pdf.PdfBookmark
import com.filemanager.app.pdf.PdfBookmarks
import com.filemanager.app.pdf.PdfDocView
import com.filemanager.app.pdf.PdfLink
import com.filemanager.app.pdf.PdfRect
import com.filemanager.app.pdf.PdfSession
import com.filemanager.app.pdf.PdfUnlock
import com.filemanager.app.pdf.PdfViewState

/**
 * The one PDF viewer. Pixels come from the platform PdfRenderer; text, search, selection and links come from the
 * app's own structure reader ([PdfSession]). Search hits and selections are transient overlays: nothing is ever written
 * into the document.
 *
 * Design: the document owns the screen. The only permanent chrome is a slim top bar (Back, file name, Search, More) that floats
 * over the page area, so tapping the page to hide or show it never resizes the view or re-renders anything. While scrolling, a
 * draggable handle on the right edge appears with a "3 / 25" label riding beside it, and both fade away. Zoom is a pinch or a
 * double tap; there are no zoom buttons and no permanent percentage. Selecting text opens the system's floating Copy / Share /
 * Select all toolbar with draggable handles. Pages are always as wide as the screen: there is no layout setting, no page-jump
 * dialog, no thumbnail grid and no contents list. More holds the common file actions and Print.
 *
 * The first page appears as soon as the file is readable: the rest of the document's page sizes and the text layer are prepared
 * in the background, and search says so while the text layer is still loading.
 */
class PdfViewerActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var fileUri: Uri
    private lateinit var fileName: String
    private lateinit var frame: FrameLayout
    private lateinit var stage: FrameLayout
    private lateinit var chrome: LinearLayout
    private lateinit var toolbar: Toolbar
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var backChip: TextView

    private var docView: PdfDocView? = null
    private var session: PdfSession? = null
    /** For a password-protected file: the unprotected copy that is shown (the original is never changed). Deleted when the viewer closes. */
    @Volatile private var unlockedCopy: File? = null
    private var passwordDialog: androidx.appcompat.app.AlertDialog? = null
    @Volatile private var destroyed = false
    private var details: PdfOutlineResult? = null
    /** The reader's own bookmarks in this file; loaded when the document opens and saved on every change. */
    private var bookmarks: List<PdfBookmark> = emptyList()
    private var detailsLoading = false
    private var chromeVisible = true
    private var selectionMode: ActionMode? = null
    private val linkHistory = ArrayList<PdfViewState>()
    private var inset = IntArray(4)   // left, top, right, bottom system bars

    // search
    private class Match(val page: Int, val rects: List<PdfRect>)
    private val matches = ArrayList<Match>()
    private var searchToken = 0
    private var currentMatch = -1
    private var searching = false

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileUri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, fileUri) ?: "document.pdf"

        ViewerUi.edgeToEdge(this)
        val p = UvPalette.from(this)
        frame = FrameLayout(this).apply { setBackgroundColor(p.pdfBackdrop) }
        stage = FrameLayout(this)
        frame.addView(stage, FrameLayout.LayoutParams(-1, -1))

        toolbar = ViewerUi.toolbar(
            context = this,
            title = fileName,
            dark = ViewerUtils.isDarkTheme(this),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, fileUri, fileName) },
            onInfo = { showInfo() },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, fileUri, "application/pdf") },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, fileUri, fileName) },
            menuProvider = { viewMenu() },
            actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { openSearch() })
        )
        buildSearchBar()
        chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bar)
            elevation = dp(2).toFloat()
            addView(toolbar, LinearLayout.LayoutParams(-1, dp(TOOLBAR_DP)))
            addView(searchBar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(12), dp(2), dp(12), dp(8)) })
        }
        frame.addView(chrome, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        buildFloatingViews()
        setContentView(frame)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            applyInsets(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(frame)

        BackPolicy.install(this,
            BackLayer("search", { searchBar.visibility == View.VISIBLE }, { closeSearch() }),
            BackLayer("selection", { docView?.hasSelection() == true }, { docView?.clearSelection() }),
            BackLayer("link-history", { backChip.visibility == View.VISIBLE && linkHistory.isNotEmpty() }, { popLinkHistory() }))

        startOpening()
    }

    /** System bars are applied by hand so the page area can sit between them while the top bar floats over it. */
    private fun applyInsets(left: Int, top: Int, right: Int, bottom: Int) {
        inset = intArrayOf(left, top, right, bottom)
        chrome.setPadding(left, top, right, 0)
        (stage.layoutParams as FrameLayout.LayoutParams).setMargins(left, top, right, bottom)
        stage.requestLayout()
        (backChip.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + dp(24)
        backChip.requestLayout()
    }

    private fun startOpening() {
        stage.removeAllViews()
        docView = null
        stage.addView(ViewerUi.loadingScreen(this, "Opening PDF…"), stateParams())
        val copy = unlockedCopy
        Thread({
            val (opened, failure) = PdfSession.open(applicationContext, fileUri, fileName, { destroyed }, copy)
            val size = FileTypeDetector.getSize(this, fileUri)
            mainHandler.post {
                if (destroyed || isFinishing) { opened?.close(); return@post }
                if (opened != null) showDocument(opened, size)
                else if (failure?.kind == PdfSession.Kind.PASSWORD && copy == null) askForPassword(wrong = false)
                else showFailure(failure)
            }
        }, "uv-pdf-open").start()
    }

    // ---- password-protected files -----------------------------------------------------------------------------------

    /**
     * The file asks for a password. The screen behind the prompt offers the same two ways forward as the prompt itself, so
     * cancelling never leaves a dead end.
     */
    private fun askForPassword(wrong: Boolean) {
        stage.removeAllViews()
        val actions = listOf(
            ViewerUi.ProblemAction("Enter password", primary = true) { askForPassword(wrong = false) },
            ViewerUi.ProblemAction("Open with another app") { ViewerUtils.openWithAnotherApp(this, fileUri, "application/pdf") }
        )
        stage.addView(
            ViewerUi.problemScreen(this, "Password-protected", "This PDF needs a password. It is only used to read the file on this device and is not kept.", actions),
            stateParams()
        )
        setChromeVisible(true)
        passwordDialog?.dismiss()
        passwordDialog = PasswordPrompt.show(
            activity = this,
            title = "Password required",
            explanation = fileName,
            wrong = wrong,
            wrongMessage = "That password didn't work. Try again.",
            onSubmit = { typed -> unlockWith(typed) },
            onCancel = { }
        )
    }

    private fun unlockWith(password: String) {
        stage.removeAllViews()
        stage.addView(ViewerUi.loadingScreen(this, "Unlocking…"), stateParams())
        Thread({
            val result = PdfUnlock.unlock(applicationContext, fileUri, fileName, password) { destroyed }
            mainHandler.post {
                if (destroyed || isFinishing) {
                    (result as? PdfUnlock.Result.Unlocked)?.file?.delete()
                    return@post
                }
                when (result) {
                    is PdfUnlock.Result.Unlocked -> { unlockedCopy = result.file; startOpening() }
                    PdfUnlock.Result.WrongPassword -> askForPassword(wrong = true)
                    PdfUnlock.Result.NotProtected -> startOpening()
                    is PdfUnlock.Result.Failed -> showFailure(PdfSession.Failure(PdfSession.Kind.CORRUPT, null), result.reason)
                }
            }
        }, "uv-pdf-unlock").start()
    }

    /** Loading and failure screens sit below the top bar; the document itself runs underneath it. */
    private fun stateParams() = FrameLayout.LayoutParams(-1, -1).apply { topMargin = dp(TOOLBAR_DP) }

    // ---- building the surface -------------------------------------------------------------------------------

    private fun buildSearchBar() {
        val p = UvPalette.from(this)
        searchInput = EditText(this).apply {
            hint = "Search in document"
            contentDescription = "Search in document"
            setHintTextColor(p.tertiary)
            setTextColor(p.foreground)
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
        searchCount = TextView(this).apply { textSize = 13f; setTextColor(p.secondary); setPadding(dp(6), 0, dp(6), 0); gravity = Gravity.CENTER }
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.searchBarBackground(this@PdfViewerActivity)
            setPadding(dp(18), 0, dp(4), 0)
            addView(searchInput, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(searchCount)
            addView(ViewerUi.iconButton(this@PdfViewerActivity, R.drawable.ic_prev, "Previous match", sizeDp = 48, iconDp = 24) { stepMatch(-1) })
            addView(ViewerUi.iconButton(this@PdfViewerActivity, R.drawable.ic_next, "Next match", sizeDp = 48, iconDp = 24) { stepMatch(1) })
            addView(ViewerUi.iconButton(this@PdfViewerActivity, R.drawable.ic_close, "Close search", sizeDp = 48, iconDp = 24) { closeSearch() })
            visibility = View.GONE
        }
    }

    private fun buildFloatingViews() {
        // Appears for a few seconds after following an internal link; Back (or a tap) returns to where the reader was.
        backChip = ViewerUi.chip(this, "Back") { popLinkHistory() }.apply { visibility = View.GONE; minHeight = dp(44); elevation = dp(4).toFloat() }
        frame.addView(backChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(24) })
    }

    private fun showDocument(s: PdfSession, sizeBytes: Long?) {
        session = s
        val p = UvPalette.from(this)
        toolbar.subtitle = buildString {
            append("${s.pageCount} ${if (s.pageCount == 1) "page" else "pages"}")
            if (sizeBytes != null && sizeBytes >= 0) append(" · ${ViewerUtils.formatSize(sizeBytes)}")
        }
        val view = PdfDocView(this).apply {
            pageBackdrop = p.pdfBackdrop
            thumbColor = (p.secondary and 0x00FFFFFF) or (0xB0 shl 24)
            handleColor = p.accent
            indicatorFill = p.menuSurface
            indicatorText = p.foreground
            contentInsetTop = dp(TOOLBAR_DP)
            attach(s)
            onPageChanged = { page -> onPageShown(page) }
            onLink = { link -> followLink(link) }
            onSelectionChanged = { _ ->
                // A visual selection can legitimately contain only whitespace; use selection state, not trimmed text.
                updateSelectionMode(docView?.hasSelection() == true)
            }
            onTapEmpty = { toggleChrome() }
            onNoTextLayer = { Toast.makeText(this@PdfViewerActivity, noTextMessage(s), Toast.LENGTH_SHORT).show() }
            onRenderError = { /* a failed tile is retried by the next scroll; nothing to tell the user per tile */ }
        }
        docView = view
        bookmarks = PdfBookmarks.withinPages(ViewerStateStore.pdfBookmarks(this, fileUri), s.pageCount)
        stage.removeAllViews()
        stage.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.restore(ViewerStateStore.pdfView(this, fileUri).let { st ->
            PdfViewState(st.page.coerceIn(0, s.pageCount - 1), st.yFraction, st.xFraction, st.zoom)
        })
        onPageShown(view.currentPage())
        view.requestFocus()
        // The text layer is built in the background; reading never waits for it. Search finds out when it is ready.
        s.onTextLayer { state -> mainHandler.post { if (!destroyed) onTextLayerChanged(state) } }
    }

    /** What to say about a page without selectable text, depending on whether the document's text layer exists at all. */
    private fun noTextMessage(s: PdfSession): String = when (s.textLayer) {
        PdfSession.TextLayer.READY -> "No selectable text on this page"
        PdfSession.TextLayer.LOADING -> "Text is still being prepared; try again in a moment"
        PdfSession.TextLayer.UNAVAILABLE -> "Text can't be selected in this PDF"
    }

    private fun showFailure(failure: PdfSession.Failure?, explanation: String? = null) {
        val (title, message) = if (explanation != null) "Can't unlock this PDF" to explanation else when (failure?.kind) {
            PdfSession.Kind.REVOKED -> "Can't access this file" to "File Manager no longer has access to it. Open it again from your file manager or the app that shared it."
            PdfSession.Kind.PASSWORD -> "Password-protected" to "This PDF needs a password. Open it again to enter one, or open it with another app."
            PdfSession.Kind.EMPTY -> "Nothing to show" to "This PDF contains no pages."
            PdfSession.Kind.TOO_LARGE -> "Too large to open" to (failure.detail ?: "This PDF is too large to open from this source.")
            PdfSession.Kind.UNREADABLE -> "Couldn't read the file" to "The file couldn't be read. This can happen with cloud files or an unstable connection."
            else -> "Can't display this PDF" to "The file is damaged or uses a feature the built-in renderer can't read."
        }
        val actions = ArrayList<ViewerUi.ProblemAction>()
        if (failure?.kind == PdfSession.Kind.UNREADABLE) actions += ViewerUi.ProblemAction("Try again", primary = true) { startOpening() }
        actions += ViewerUi.ProblemAction("Open with another app", primary = actions.isEmpty()) {
            ViewerUtils.openWithAnotherApp(this, fileUri, "application/pdf")
        }
        val details = failure?.let { "Reason: ${it.kind.name.lowercase()}${it.detail?.let { d -> "\n" + Redact.text(d) } ?: ""}" }
        stage.removeAllViews()
        stage.addView(ViewerUi.problemScreen(this, title, message, actions, details), stateParams())
        setChromeVisible(true)
    }

    // ---- top-bar menu -----------------------------------------------------------------------------------------

    /** Print is the only PDF-specific action; everything else (share, open with, save, information) is common to every viewer. */
    private fun viewMenu(): List<MenuAction> {
        if (session == null) return emptyList()
        return listOf(
            MenuAction("more", "More…", R.drawable.ic_more) { showMore() },
            MenuAction("print", "Print", R.drawable.ic_print) {
                // A protected file is printed from its unlocked copy: the print framework can't ask for the password.
                PdfContents.print(this, unlockedCopy?.let { Uri.fromFile(it) } ?: fileUri, fileName)
            }
        )
    }

    // ---- More: contents, bookmarks, go to page --------------------------------------------------------------

    private fun showMore() {
        val view = docView ?: return
        val page = view.currentPage()
        val here = PdfBookmarks.onPage(bookmarks, page)
        ViewerUi.showOptionsDialog(
            this, "More",
            listOf(
                ViewerUi.OptionRow("Contents", null, R.drawable.ic_list) { openNavigation(startOnBookmarks = false) },
                ViewerUi.OptionRow(
                    if (here.isEmpty()) "Bookmark this page" else "Remove bookmark",
                    "Page ${page + 1}", R.drawable.ic_bookmark
                ) { if (here.isEmpty()) bookmarkHere() else removeBookmarksOn(page) },
                ViewerUi.OptionRow("Bookmarks", if (bookmarks.isEmpty()) "None yet" else "${bookmarks.size} saved", R.drawable.ic_bookmark) { openNavigation(startOnBookmarks = true) },
                ViewerUi.OptionRow("Go to page…", null, R.drawable.ic_goto) {
                    PdfContents.askPage(this, page, session?.pageCount ?: 0) { target -> jumpTo(target, 0f) }
                }
            )
        )
    }

    /** Jumps to a place in the file, keeping where the reader was so the Back chip can return. */
    private fun jumpTo(page: Int, yFraction: Float) {
        val s = session ?: return
        val view = docView ?: return
        if (page !in 0 until s.pageCount) return
        linkHistory.add(view.state())
        if (linkHistory.size > MAX_LINK_HISTORY) linkHistory.removeAt(0)
        view.scrollToPage(page, yFraction)
        showBackChip()
    }

    private var outlineProblem: String? = null

    /** Opens the contents window. The chapter list is read on first use (in the background) and kept for the rest of the visit. */
    private fun openNavigation(startOnBookmarks: Boolean) {
        val view = docView ?: return
        val loaded = details
        if (loaded != null || detailsLoading) {
            if (loaded == null) { Toast.makeText(this, "Reading the contents…", Toast.LENGTH_SHORT).show(); return }
            showNavigation(view, loaded, startOnBookmarks)
            return
        }
        detailsLoading = true
        Toast.makeText(this, "Reading the contents…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try { PdfContents.load(applicationContext, fileUri, unlockedCopy) } catch (_: Throwable) { null }
            mainHandler.post {
                detailsLoading = false
                if (destroyed || isFinishing) return@post
                if (result != null) details = result
                showNavigation(view, result, startOnBookmarks)
            }
        }, "uv-pdf-contents").start()
    }

    private fun showNavigation(view: PdfDocView, result: PdfOutlineResult?, startOnBookmarks: Boolean) {
        val entries = (result as? PdfOutlineResult.Ready)?.entries
        val problem = (result as? PdfOutlineResult.Unavailable)?.reason
            ?: if (result == null) "The contents of this file could not be read." else null
        PdfNavigationDialog(
            this, session?.pageCount ?: 0, view.currentPage(), entries ?: emptyList(), problem, bookmarks,
            object : PdfNavigationDialog.Callbacks {
                override fun goTo(page: Int, yFraction: Float) = jumpTo(page, yFraction)
                override fun bookmarksChanged(list: List<PdfBookmark>) { bookmarks = list; ViewerStateStore.savePdfBookmarks(this@PdfViewerActivity, fileUri, list) }
                override fun addBookmarkHere(): List<PdfBookmark> { bookmarkHere(); return bookmarks }
            }
        ).show(startOnBookmarks)
    }

    private fun bookmarkHere() {
        val view = docView ?: return
        val state = view.state()
        val page = view.currentPage()
        // The page being read, at the height the top of the screen is at, so coming back lands where the reader was.
        val y = if (state.page == page) state.yFraction else 0f
        bookmarks = PdfBookmarks.add(bookmarks, PdfBookmark(page, y, "", System.currentTimeMillis()))
        ViewerStateStore.savePdfBookmarks(this, fileUri, bookmarks)
        Toast.makeText(this, "Bookmarked page ${page + 1}", Toast.LENGTH_SHORT).show()
    }

    private fun removeBookmarksOn(page: Int) {
        bookmarks = bookmarks.filter { it.page != page }
        ViewerStateStore.savePdfBookmarks(this, fileUri, bookmarks)
        Toast.makeText(this, "Bookmark removed", Toast.LENGTH_SHORT).show()
    }

    // ---- chrome -----------------------------------------------------------------------------------------------------

    private fun touchExploration(): Boolean =
        (getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled == true

    private fun toggleChrome() {
        if (searchBar.visibility == View.VISIBLE) return
        setChromeVisible(!chromeVisible)
    }

    private fun setChromeVisible(visible: Boolean) {
        // People using TalkBack can't tap an empty page to bring the bar back, so for them it never hides.
        val target = visible || touchExploration()
        if (target == chromeVisible && (chrome.visibility == View.VISIBLE) == target) return
        chromeVisible = target
        chrome.animate().cancel()
        if (target) {
            chrome.visibility = View.VISIBLE
            chrome.animate().translationY(0f).alpha(1f).setDuration(160).start()
        } else {
            chrome.animate().translationY(-chrome.height.toFloat()).alpha(0f).setDuration(160)
                .withEndAction { if (!chromeVisible) chrome.visibility = View.INVISIBLE }.start()
        }
    }

    private fun onPageShown(page: Int) {
        val total = session?.pageCount ?: 0
        docView?.contentDescription = "PDF document, page ${page + 1} of $total"
    }

    // ---- links ----------------------------------------------------------------------------------------------

    private val hideBackChip = Runnable { backChip.visibility = View.GONE; linkHistory.clear() }

    private fun followLink(link: PdfLink) {
        val s = session ?: return
        val uri = link.uri
        if (uri != null) { LinkSupport.confirmAndOpen(this, uri); return }
        if (link.pageIndex in 0 until s.pageCount) {
            val view = docView ?: return
            linkHistory.add(view.state())
            if (linkHistory.size > MAX_LINK_HISTORY) linkHistory.removeAt(0)
            view.scrollToPage(link.pageIndex, link.yFraction)
            showBackChip()
        }
    }

    private fun showBackChip() {
        val before = linkHistory.lastOrNull() ?: return
        backChip.text = "← Back to page ${before.page + 1}"
        backChip.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideBackChip)
        mainHandler.postDelayed(hideBackChip, 7000)
    }

    private fun popLinkHistory() {
        val before = linkHistory.removeLastOrNull() ?: run { backChip.visibility = View.GONE; return }
        docView?.restore(before)
        if (linkHistory.isEmpty()) { mainHandler.removeCallbacks(hideBackChip); backChip.visibility = View.GONE } else showBackChip()
    }

    // ---- search ---------------------------------------------------------------------------------------------

    /** A query typed while the text layer was still loading; it runs the moment the layer is ready. */
    private var pendingQuery: String? = null

    private fun openSearch() {
        val s = session ?: return
        // Three different situations, three different messages: still loading (search opens and waits), unreadable structure
        // (search cannot work at all), and - found out only by searching - a file with pages but no text (a scan).
        if (s.textLayer == PdfSession.TextLayer.UNAVAILABLE) {
            Toast.makeText(this, "Search isn't available for this PDF: its text can't be read (it may be protected or damaged)", Toast.LENGTH_LONG).show()
            return
        }
        setChromeVisible(true)
        searchBar.visibility = View.VISIBLE
        if (s.textLayer == PdfSession.TextLayer.LOADING) searchCount.text = "Preparing…"
        searchInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(searchInput, 0)
    }

    private fun onTextLayerChanged(state: PdfSession.TextLayer) {
        if (searchBar.visibility != View.VISIBLE) return
        when (state) {
            PdfSession.TextLayer.READY -> {
                if (searchCount.text == "Preparing…") searchCount.text = ""
                pendingQuery?.let { pendingQuery = null; runSearch(it) }
            }
            PdfSession.TextLayer.UNAVAILABLE -> {
                pendingQuery = null
                searchCount.text = "Unavailable"
                Toast.makeText(this, "Search isn't available for this PDF: its text can't be read (it may be protected or damaged)", Toast.LENGTH_LONG).show()
            }
            PdfSession.TextLayer.LOADING -> Unit
        }
    }

    private fun closeSearch() {
        pendingQuery = null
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
        if (query.isEmpty()) { pendingQuery = null; return }
        when (s.textLayer) {
            PdfSession.TextLayer.LOADING -> { pendingQuery = query; searchCount.text = "Preparing…"; return }
            PdfSession.TextLayer.UNAVAILABLE -> { searchCount.text = "Unavailable"; return }
            PdfSession.TextLayer.READY -> Unit
        }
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

    /** Selecting text opens the system's floating toolbar next to the words; leaving the selection closes it again. */
    private fun updateSelectionMode(active: Boolean) {
        val view = docView ?: return
        if (active) {
            val mode = selectionMode
            if (mode == null) selectionMode = view.startActionMode(selectionCallback, ActionMode.TYPE_FLOATING)
            else mode.invalidateContentRect()
        } else {
            val mode = selectionMode
            selectionMode = null
            mode?.finish()
        }
    }

    private val selectionCallback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(Menu.NONE, MENU_COPY, 0, "Copy").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_SHARE, 1, "Share").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_SELECT_ALL, 2, "Select all").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (item.itemId) {
                MENU_COPY -> { copySelection(); docView?.clearSelection() }
                MENU_SHARE -> { shareSelection(); docView?.clearSelection() }
                MENU_SELECT_ALL -> selectPageText()
                else -> return false
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (selectionMode === mode) selectionMode = null
            docView?.clearSelection()
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
            val b = docView?.selectionBounds()
            if (b != null) outRect.set(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt()) else outRect.set(0, 0, 1, 1)
        }
    }

    private fun copySelection() {
        val text = docView?.selectedText() ?: return
        (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("PDF text", text))
        // Android 13+ confirms a copy itself.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun shareSelection() {
        val text = docView?.selectedText() ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, "Share text"))
    }

    private fun selectPageText(attempt: Int = 0) {
        val view = docView ?: return
        val s = session ?: return
        if (!s.hasTextLayer) { Toast.makeText(this, noTextMessage(s), Toast.LENGTH_SHORT).show(); return }
        if (view.selectAllOnPage()) return
        val page = view.currentPage()
        if (view.isTextLoading(page) && attempt < 20) {
            // Large pages may take more than one fixed 600 ms guess; wait only while extraction is actually running.
            mainHandler.postDelayed({ selectPageText(attempt + 1) }, 180)
            return
        }
        Toast.makeText(this, if (view.isTextLoaded(page)) "No selectable text on this page" else "Text is still being prepared; try again shortly", Toast.LENGTH_SHORT).show()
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
        selectionMode?.finish()
        selectionMode = null
        docView?.release()
        passwordDialog?.dismiss()
        passwordDialog = null
        val s = session
        session = null
        val copy = unlockedCopy
        unlockedCopy = null
        if (s != null || copy != null) Thread({ s?.close(); runCatching { copy?.delete() } }, "uv-pdf-close").start()
        super.onDestroy()
    }

    companion object {
        private const val MAX_MATCHES = 5000
        private const val MAX_LINK_HISTORY = 20
        private const val TOOLBAR_DP = 56
        private const val MENU_COPY = 1
        private const val MENU_SHARE = 2
        private const val MENU_SELECT_ALL = 3
    }

    /**
     * File information: pages and size straight away; title, author and PDF version when the document's information could be read.
     * Reading it is a small separate parse, done only when someone asks for the information (never while reading).
     */
    private fun showInfo() {
        val loaded = details
        if (loaded != null || detailsLoading || session == null) {
            ViewerUtils.showFileInfo(this, fileUri, pdfDetails())
            return
        }
        detailsLoading = true
        Thread({
            val result = try { PdfContents.load(applicationContext, fileUri, unlockedCopy) } catch (_: Throwable) { null }
            mainHandler.post {
                detailsLoading = false
                if (destroyed || isFinishing) return@post
                if (result != null) details = result
                ViewerUtils.showFileInfo(this, fileUri, pdfDetails())
            }
        }, "uv-pdf-info").start()
    }

    private fun pdfDetails(): String {
        val info = (details as? PdfOutlineResult.Ready)?.info
        val pages = session?.pageCount?.takeIf { it > 0 } ?: info?.pageCount?.takeIf { it > 0 }
        return buildString {
            if (pages != null) append("Pages\n$pages\n\n")
            info?.title?.let { append("Title\n$it\n\n") }
            info?.author?.let { append("Author\n$it\n\n") }
            info?.version?.let { append("PDF version\n$it") }
        }.trim()
    }
}
