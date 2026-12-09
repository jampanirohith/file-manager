package com.example.universalviewer

import android.app.AlertDialog
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.doOnLayout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Text, code, Markdown, JSON and CSV/TSV.
 *
 * - Decoding: BOM, then UTF-8, then the HTML-style fallbacks in [TextDecoding]; content that is really binary
 *   is handed to the hex viewer instead of being shown as garbage.
 * - Large files: the first 8 MB are shown; a "Show end of file" action loads the last 8 MB with correct line
 *   numbers. Syntax colouring is skipped above 1 million characters so opening stays quick.
 * - The reading position is saved as a character offset, so it survives changes of text size and word wrap.
 * - Search is a bar under the toolbar with next/previous; Go to line/row is in the overflow menu.
 */
class TextViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_BYTES = 8L * 1024L * 1024L
        const val HIGHLIGHT_LIMIT_CHARS = 1_000_000
        const val LINKIFY_LIMIT_CHARS = 1_000_000
        const val SEARCH_HIGHLIGHT = 0x66FFD54F
        const val MARKDOWN_RENDER_LIMIT = 800_000
        const val MARKDOWN_SIZE_BONUS = 1.5f
    }

    private lateinit var root: LinearLayout
    private lateinit var toolbar: Toolbar
    private lateinit var content: FrameLayout
    private lateinit var noticeBar: LinearLayout
    private lateinit var noticeText: TextView
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var dock: ViewerDock
    private lateinit var sizeLabel: ViewerDock.Cell
    private lateinit var zoomOutButton: ViewerDock.Cell
    private lateinit var zoomInButton: ViewerDock.Cell
    private lateinit var wrapButton: ViewerDock.Cell
    private lateinit var gotoButton: ViewerDock.Cell
    private lateinit var modeButton: ViewerDock.Cell
    private lateinit var hint: HintPill
    private var pinchSp = 0f

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private var extension = ""
    private var fileType = FileType.TEXT
    private var totalSize: Long? = null

    private var rawText = ""
    private var charsetName = "UTF-8"
    private var headTruncated = false
    private var tailMode = false
    private var firstLineNumber = 1

    private var textSizeSp = 15f
    private var wordWrap = false
    private var markdownRendered = true
    private var rawView = false
    private var jsonNote: String? = null

    private var scroller: ScrollView? = null
    private var textView: TextView? = null
    private var mdDoc: MarkdownDocView? = null
    private var tableView: TableView? = null
    private var loaded = false

    // search state (text views)
    private var haystack: String? = null
    private var lowered: String? = null
    private var searchStart = -1
    private var searchEnd = -1
    private var highlightSpan: BackgroundColorSpan? = null
    private var tableMatchCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Text file"
        extension = FileTypeDetector.extensionOf(fileName)
        fileType = FileTypeDetector.detect(this, uri)
        textSizeSp = ViewerStateStore.textSizeSp(this)
        wordWrap = ViewerStateStore.wordWrap(this)
        markdownRendered = ViewerStateStore.markdownRendered(this, uri)
        rawView = ViewerStateStore.rawView(this, uri)
        totalSize = FileTypeDetector.getSize(this, uri)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)

        toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { finish() },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, textDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            // Size, wrap, search, go-to and the format switch live in the bottom dock; the menu keeps only what is
            // genuinely situational for this file.
            menuProvider = { situationalMenu() },
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName)
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this, 56)))

        buildNoticeBar()
        buildSearchBar()
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        buildDock()
        hint = HintPill(content, bottomMarginDp = 14)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (searchBar.visibility == View.VISIBLE) toggleSearchBar() else finish()
            }
        })

        content.addView(ViewerUi.loadingScreen(this, "Opening…"), ViewGroup.LayoutParams(-1, -1))
        loadHead()
    }

    // ---- dock ---------------------------------------------------------------------------------------------

    private fun situationalMenu(): List<MenuAction> {
        val out = ArrayList<MenuAction>()
        if (SharedTextStore.isTemporary(this, uri)) out += MenuAction("keep", "Keep permanently", R.drawable.ic_keep, subtitle = "Stays in Downloads") {
            SharedTextStore.keepPermanently(this, uri)
            Toast.makeText(this, "This file will be kept in Downloads", Toast.LENGTH_SHORT).show()
        }
        if (loaded && ShareNaming.extractUrls(rawText).isNotEmpty()) out += MenuAction("open_link", "Open link", R.drawable.ic_open, subtitle = "From the text") { openLinkFromText() }
        return out
    }

    private fun buildDock() {
        dock = ViewerDock(this)
        zoomOutButton = dock.button(R.drawable.ic_zoom_out, "Smaller text", caption = "Smaller") { changeTextSize(-1f); showSizeHint() }
        sizeLabel = dock.label(minWidthDp = 50, caption = "Size").apply {
            contentDescription = "Text size. Tap to reset."
            setOnClickListener { setTextSizeSp(15f); showSizeHint() }
        }
        zoomInButton = dock.button(R.drawable.ic_zoom_in, "Larger text", caption = "Larger") { changeTextSize(1f); showSizeHint() }
        wrapButton = dock.button(R.drawable.ic_wrap, "Word wrap", caption = "Wrap") { toggleWrap() }
        dock.button(R.drawable.ic_search, "Search") { toggleSearchBar() }
        gotoButton = dock.button(R.drawable.ic_goto, "Go to line", caption = "Go to") { showGoTo() }
        modeButton = dock.button(R.drawable.ic_code, "Switch view") { switchFormatView() }
        dock.attachTo(root)
        updateDock()
    }

    private fun showSizeHint() {
        if (::hint.isInitialized) hint.show("Text size ${(textSizeSp / 15f * 100).roundToInt()}%", 900)
    }

    private fun updateDock() {
        if (!::dock.isInitialized) return
        val tableShown = tableView != null
        val rendered = fileType == FileType.MARKDOWN && markdownRendered
        sizeLabel.setValue("${(textSizeSp / 15f * 100).roundToInt()}%")
        dock.setEnabled(zoomOutButton, textSizeSp > 10f + 0.01f)
        dock.setEnabled(zoomInButton, textSizeSp < 30f - 0.01f)
        wrapButton.visibility = if (tableShown || rendered) View.GONE else View.VISIBLE
        dock.setActive(wrapButton, wordWrap)
        gotoButton.visibility = if (rendered) View.GONE else View.VISIBLE
        gotoButton.contentDescription = if (tableShown) "Go to row" else "Go to line"
        val showMode = fileType == FileType.MARKDOWN || fileType == FileType.JSON || fileType == FileType.CSV
        modeButton.visibility = if (showMode) View.VISIBLE else View.GONE
        when (fileType) {
            FileType.MARKDOWN -> { modeButton.setImageResource(if (markdownRendered) R.drawable.ic_code else R.drawable.ic_doc); modeButton.contentDescription = if (markdownRendered) "Show Markdown source" else "Show rendered Markdown"; modeButton.setCaption(if (markdownRendered) "Source" else "Rendered") }
            FileType.JSON -> { modeButton.setImageResource(if (rawView) R.drawable.ic_list else R.drawable.ic_code); modeButton.contentDescription = if (rawView) "Show formatted JSON" else "Show raw JSON"; modeButton.setCaption(if (rawView) "Formatted" else "Raw") }
            FileType.CSV -> { modeButton.setImageResource(if (rawView) R.drawable.ic_table else R.drawable.ic_code); modeButton.contentDescription = if (rawView) "Show table" else "Show source"; modeButton.setCaption(if (rawView) "Table" else "Source") }
            else -> {}
        }
        modeButton.tooltipText = modeButton.contentDescription
    }

    private fun switchFormatView() {
        when (fileType) {
            FileType.MARKDOWN -> toggleMarkdown()
            FileType.JSON, FileType.CSV -> toggleRaw()
            else -> {}
        }
    }

    // ---- chrome -------------------------------------------------------------------------------------------

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    private fun buildNoticeBar() {
        noticeText = TextView(this).apply {
            textSize = 13f
            setTextColor(ViewerUtils.SECONDARY)
        }
        noticeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@TextViewerActivity, 14)
            setPadding(dp(14), dp(8), dp(8), dp(8))
            visibility = View.GONE
            addView(noticeText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(noticeBar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), dp(4), dp(12), dp(4))
        })
    }

    private fun showNotice(
        message: String,
        actionLabel: String? = null,
        action: (() -> Unit)? = null,
        secondLabel: String? = null,
        secondAction: (() -> Unit)? = null
    ) {
        noticeText.text = message
        // Keep the text view (index 0); drop any previous action chips.
        while (noticeBar.childCount > 1) noticeBar.removeViewAt(1)
        if (actionLabel != null && action != null) {
            noticeBar.addView(ViewerUi.chip(this, actionLabel) { action() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        if (secondLabel != null && secondAction != null) {
            noticeBar.addView(ViewerUi.chip(this, secondLabel) { secondAction() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        noticeBar.visibility = View.VISIBLE
    }

    /** The whole-file reader needs plain text it can scan byte by byte; Markdown, CSV tables and wide encodings stay here. */
    private fun canOpenWholeFile(): Boolean =
        totalSize != null && !charsetName.startsWith("UTF-16") && !charsetName.startsWith("UTF-32") &&
            (fileType == FileType.TEXT || fileType == FileType.CODE || fileType == FileType.JSON)

    private fun openWholeFile() {
        val forward = android.content.Intent(this, LargeTextActivity::class.java).apply {
            action = android.content.Intent.ACTION_VIEW
            setDataAndType(uri, FileTypeDetector.mimeForName(fileName))
            clipData = android.content.ClipData.newRawUri(fileName, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(forward)
    }

    private fun hideNotice() { noticeBar.visibility = View.GONE }

    private fun buildSearchBar() {
        searchInput = EditText(this).apply {
            hint = "Search"
            setHintTextColor(ViewerUtils.TERTIARY)
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            background = null
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                    step(true); true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { startSearch(s?.toString().orEmpty()) }
            })
        }
        searchCount = TextView(this).apply {
            textSize = 12f
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(dp(6), 0, dp(6), 0)
        }
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@TextViewerActivity, 16)
            setPadding(dp(14), 0, dp(4), 0)
            visibility = View.GONE
            addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(searchCount, LinearLayout.LayoutParams(-2, -2))
            addView(ViewerUi.iconButton(this@TextViewerActivity, R.drawable.ic_prev, "Previous match", 40, 20) { step(false) })
            addView(ViewerUi.iconButton(this@TextViewerActivity, R.drawable.ic_next, "Next match", 40, 20) { step(true) })
            addView(TextView(this@TextViewerActivity).apply {
                text = "✕"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(ViewerUtils.FOREGROUND)
                contentDescription = "Close search"
                setOnClickListener { toggleSearchBar() }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        root.addView(searchBar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), dp(4), dp(12), dp(4))
        })
    }

    private fun toggleSearchBar() {
        val show = searchBar.visibility != View.VISIBLE
        if (show) {
            searchBar.visibility = View.VISIBLE
            searchInput.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            if (searchInput.text.isNotEmpty()) startSearch(searchInput.text.toString())
        } else {
            searchBar.visibility = View.GONE
            clearHighlight()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }

    // ---- loading ------------------------------------------------------------------------------------------

    private fun loadHead() {
        Thread({
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readLimited(MAX_BYTES + 1) }
                    ?: throw IllegalStateException("The file could not be opened")
                val truncated = bytes.size > MAX_BYTES
                val visible = if (truncated) bytes.copyOf(MAX_BYTES.toInt()) else bytes
                val head = visible.copyOf(minOf(visible.size, 8192))
                if (!TextDecoding.looksLikeText(head)) {
                    runOnUiThread { openAsBinary() }
                    return@Thread
                }
                val decoded = TextDecoding.decode(visible, truncated)
                runOnUiThread { present(decoded.text, decoded.charsetName, truncated, tail = false, firstLine = 1) }
            } catch (e: Exception) {
                runOnUiThread { showFailure(e) }
            }
        }, "uv-text-load").start()
    }

    private fun loadTail() {
        val size = totalSize ?: return
        content.removeAllViews()
        content.addView(ViewerUi.loadingScreen(this, "Loading the end of the file…"), ViewGroup.LayoutParams(-1, -1))
        Thread({
            try {
                val start = (size - MAX_BYTES).coerceAtLeast(0)
                val out = ByteArrayOutputStream((MAX_BYTES + 1024).toInt())
                var newlinesBefore = 0L
                contentResolver.openInputStream(uri)?.use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    var position = 0L
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        for (i in 0 until n) {
                            val absolute = position + i
                            if (absolute < start) {
                                if (buffer[i].toInt() == 10) newlinesBefore++
                            } else {
                                out.write(buffer[i].toInt())
                            }
                        }
                        position += n
                    }
                } ?: throw IllegalStateException("The file could not be opened")
                var bytes = out.toByteArray()
                // Start on a line boundary so the first line is whole and numbering is exact.
                if (start > 0) {
                    val firstNewline = bytes.indexOf(10.toByte())
                    if (firstNewline >= 0) {
                        newlinesBefore++
                        bytes = bytes.copyOfRange(firstNewline + 1, bytes.size)
                    }
                }
                val decoded = TextDecoding.decode(bytes)
                val first = (newlinesBefore + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                runOnUiThread { present(decoded.text, decoded.charsetName, truncated = false, tail = true, firstLine = first) }
            } catch (e: Exception) {
                runOnUiThread { showFailure(e) }
            }
        }, "uv-text-tail").start()
    }

    private fun openAsBinary() {
        startActivity(ViewerRouter.forwardIntent(this, uri, fileName, FileType.UNKNOWN))
        finish()
    }

    private fun showFailure(e: Exception) {
        content.removeAllViews()
        val reason = e.message?.takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty()
        content.addView(
            ViewerUi.errorScreen(this, "Couldn't read this file.$reason") {
                ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))
            },
            ViewGroup.LayoutParams(-1, -1)
        )
    }

    private fun present(text: String, charset: String, truncated: Boolean, tail: Boolean, firstLine: Int) {
        rawText = text
        charsetName = charset
        headTruncated = truncated
        tailMode = tail
        firstLineNumber = firstLine
        loaded = true
        haystack = null
        lowered = null
        render(restore = !tail)
    }

    // ---- rendering ----------------------------------------------------------------------------------------

    private fun variant() = when {
        fileType == FileType.MARKDOWN && markdownRendered -> "md"
        (fileType == FileType.JSON || fileType == FileType.CSV) && !rawView -> "fmt"
        else -> "src"
    }

    private fun render(restore: Boolean) {
        if (!loaded) return
        clearHighlight()
        hideNotice()
        haystack = null
        lowered = null
        scroller = null
        textView = null
        mdDoc = null
        tableView = null
        jsonNote = null

        val view: View = when (fileType) {
            FileType.MARKDOWN -> if (markdownRendered) buildMarkdown(rawText) else buildCode(rawText)
            FileType.JSON -> buildCode(if (rawView) rawText else prettyJsonOrRaw(rawText))
            FileType.CSV -> if (rawView) buildCode(rawText) else buildCsv(rawText)
            FileType.CODE -> buildCode(rawText)
            else -> buildPlain(rawText)
        }
        content.removeAllViews()
        content.addView(view, ViewGroup.LayoutParams(-1, -1))

        // Notices, most important one wins.
        when {
            tailMode -> showNotice("Showing the last 8 MB of this file", "Show start", { reloadHead() },
                if (canOpenWholeFile()) "Whole file" else null, if (canOpenWholeFile()) ({ openWholeFile() }) else null)
            headTruncated -> {
                val canTail = totalSize != null && !charsetName.startsWith("UTF-16")
                val whole = canOpenWholeFile()
                when {
                    canTail && whole -> showNotice("Showing the first 8 MB of this file", "Show end", { loadTail() }, "Whole file", { openWholeFile() })
                    canTail -> showNotice("Showing the first 8 MB of this file", "Show end") { loadTail() }
                    else -> showNotice("Showing the first 8 MB of this file")
                }
            }
            jsonNote != null -> showNotice(jsonNote!!)
            charsetName != "UTF-8" && charsetName != "US-ASCII" -> showNotice("Decoded as $charsetName")
        }

        if (restore && tableView == null) restorePosition()
        if (searchBar.visibility == View.VISIBLE && searchInput.text.isNotEmpty()) startSearch(searchInput.text.toString())
        updateDock()
    }

    private fun reloadHead() {
        content.removeAllViews()
        content.addView(ViewerUi.loadingScreen(this, "Opening…"), ViewGroup.LayoutParams(-1, -1))
        loadHead()
    }

    private fun prettyJsonOrRaw(text: String): String {
        if (headTruncated || tailMode) {
            jsonNote = "Showing the raw text: only part of this file is loaded"
            return text
        }
        if (extension == "jsonl" || extension == "ndjson") return text
        val result = com.example.universalviewer.text.JsonFormatter.format(text)
        if (!result.ok) {
            jsonNote = "Couldn't format this file: ${result.problem}. Showing the raw text."
            return text
        }
        if (result.json5Features.isNotEmpty()) jsonNote = "Formatted for reading (JSON5 style: ${result.json5Features.joinToString(", ")}). The file is unchanged."
        return result.text
    }

    private fun buildPlain(text: String): View {
        val tv = TextView(this).apply {
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = textSizeSp
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.15f)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            setHorizontallyScrolling(false)
            setTextIsSelectable(true)
            val shown: CharSequence = if (text.length <= LINKIFY_LIMIT_CHARS) LinkSupport.linkify(text, this@TextViewerActivity) else text
            this.text = shown
            movementMethod = LinkSupport.SelectableLinks
        }
        textView = tv
        return verticalScroller(tv, wrapped = true)
    }

    private fun buildCode(text: String): View {
        val code = CodeTextView(this).apply {
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = textSizeSp
            firstLineNumber = this@TextViewerActivity.firstLineNumber
            setPadding(dp(76), dp(14), dp(16), dp(14))
            if (text.length <= HIGHLIGHT_LIMIT_CHARS) setCode(text, if (fileType == FileType.JSON) "json" else extension, ViewerUtils.isDarkTheme(this@TextViewerActivity), fileName) else setPlain(text)
            setHorizontallyScrolling(!wordWrap)
        }
        textView = code
        return if (wordWrap) {
            verticalScroller(code, wrapped = true)
        } else {
            val horizontal = HorizontalScrollView(this).apply {
                isFillViewport = true
                addView(code, ViewGroup.LayoutParams(-2, -2))
            }
            verticalScroller(horizontal, wrapped = false)
        }
    }

    private fun buildMarkdown(text: String): View {
        if (text.length > MARKDOWN_RENDER_LIMIT) {
            jsonNote = "This Markdown file is large, so it is shown as source. Rendering is limited to ${MARKDOWN_RENDER_LIMIT / 1000} thousand characters."
            return buildCode(text)
        }
        val document = com.example.universalviewer.md.MarkdownParser.parse(text)
        val doc = MarkdownDocView(this, document, textSizeSp + MARKDOWN_SIZE_BONUS)
        mdDoc = doc
        if (document.truncated) jsonNote = "Very long document: the rest is not shown. Switch to source to read everything."
        return verticalScroller(doc, wrapped = true)
    }

    private fun verticalScroller(child: View, @Suppress("UNUSED_PARAMETER") wrapped: Boolean): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ViewerUtils.BACKGROUND)
            isFillViewport = true
            addView(child, ViewGroup.LayoutParams(-1, -2))
        }
        scroller = scroll
        return pinchable(scroll)
    }

    /** Two-finger pinch resizes the text; the size is saved and shared with the dock buttons. */
    private fun pinchable(view: View): View = PinchLayout(this, view) { factor ->
        if (pinchSp <= 0f) pinchSp = textSizeSp
        pinchSp = (pinchSp * factor).coerceIn(10f, 30f)
        if (Math.abs(pinchSp - textSizeSp) >= 0.5f) setTextSizeSp(pinchSp.roundToInt().toFloat().let { if (it == textSizeSp) pinchSp else it })
    }

    private fun buildCsv(text: String): View {
        val delimiter = CsvParser.detectDelimiter(text.take(16 * 1024), extension)
        val rows = CsvParser.parse(text, delimiter)
        if (rows.isEmpty()) return ViewerUi.messageView(this, "This file has no rows.", true)
        val table = TableView(this)
        table.setData(rows, CsvParser.looksLikeHeader(rows))
        table.setTextSizeSp(textSizeSp)
        tableView = table
        val ragged = CsvParser.raggedRows(rows)
        jsonNote = when {
            rows.size >= CsvParser.MAX_ROWS -> "Showing the first ${"%,d".format(CsvParser.MAX_ROWS)} rows. Use Table / source to read the raw text."
            ragged > 0 -> "$ragged row(s) have a different number of columns than the first row. Use Table / source to see the raw text."
            else -> null
        }
        return pinchable(table)
    }

    // ---- position -----------------------------------------------------------------------------------------

    private fun currentTopOffset(): Int {
        mdDoc?.let { doc -> return scroller?.let { doc.offsetAtY(it.scrollY) } ?: 0 }
        val tv = textView ?: return 0
        val sc = scroller ?: return 0
        val layout = tv.layout ?: return 0
        val y = (sc.scrollY - tv.paddingTop).coerceAtLeast(0)
        return layout.getLineStart(layout.getLineForVertical(y))
    }

    private fun scrollToOffset(offset: Int, anchorFraction: Float = 0f) {
        mdDoc?.let { doc ->
            val sc = scroller ?: return
            doc.doOnLayout { sc.post {
                val y = doc.yOfOffset(offset.coerceIn(0, doc.plainText.length))
                if (y >= 0) sc.scrollTo(0, (y - (sc.height * anchorFraction).toInt()).coerceAtLeast(0))
            } }
            return
        }
        val tv = textView ?: return
        val sc = scroller ?: return
        tv.doOnLayout { sc.post {
            val layout = tv.layout ?: return@post
            val safe = offset.coerceIn(0, (tv.text?.length ?: 0))
            val line = layout.getLineForOffset(safe)
            val y = layout.getLineTop(line) + tv.paddingTop - (sc.height * anchorFraction).toInt()
            sc.scrollTo(0, y.coerceAtLeast(0))
        } }
    }

    private fun restorePosition() {
        val saved = ViewerStateStore.textOffset(this, uri, variant())
        if (saved > 0) scrollToOffset(saved)
    }

    private fun savePosition() {
        if (!loaded || tailMode || (textView == null && mdDoc == null)) return
        ViewerStateStore.saveTextOffset(this, uri, variant(), currentTopOffset())
    }

    // ---- preferences --------------------------------------------------------------------------------------

    private fun changeTextSize(delta: Float) = setTextSizeSp(textSizeSp + delta)

    private fun setTextSizeSp(sp: Float) {
        val next = sp.coerceIn(10f, 30f)
        if (Math.abs(next - textSizeSp) < 0.01f) { updateDock(); return }
        val keep = currentTopOffset()
        textSizeSp = next
        pinchSp = next
        ViewerStateStore.saveTextSizeSp(this, textSizeSp)
        mdDoc?.setBaseSize(textSizeSp + MARKDOWN_SIZE_BONUS)
        textView?.textSize = textSizeSp
        tableView?.setTextSizeSp(textSizeSp)
        scrollToOffset(keep)
        updateDock()
    }

    private fun toggleWrap() {
        if (tableView != null) return
        val keep = currentTopOffset()
        wordWrap = !wordWrap
        ViewerStateStore.saveWordWrap(this, wordWrap)
        render(restore = false)
        scrollToOffset(keep)
        hint.show(if (wordWrap) "Word wrap on" else "Word wrap off")
    }

    private fun toggleRaw() {
        savePosition()
        rawView = !rawView
        ViewerStateStore.saveRawView(this, uri, rawView)
        render(restore = true)
    }

    private fun toggleMarkdown() {
        savePosition()
        markdownRendered = !markdownRendered
        ViewerStateStore.saveMarkdownRendered(this, uri, markdownRendered)
        render(restore = true)
    }

    // ---- search -------------------------------------------------------------------------------------------

    private fun ensureHaystack(): String? {
        haystack?.let { return it }
        val text = mdDoc?.plainText ?: textView?.text?.toString() ?: return null
        haystack = text
        // Length-preserving lower-casing, so offsets in the copy are valid offsets in the shown text.
        lowered = String(CharArray(text.length) { Character.toLowerCase(text[it]) })
        return text
    }

    private fun clearHighlight() {
        mdDoc?.clearMatch()
        val tv = textView
        val span = highlightSpan
        if (tv != null && span != null) (tv.text as? Spannable)?.removeSpan(span)
        highlightSpan = null
        searchStart = -1
        searchEnd = -1
        tableView?.search("")
    }

    private fun startSearch(query: String) {
        clearHighlight()
        val table = tableView
        if (table != null) {
            tableMatchCount = table.search(query)
            searchCount.text = if (query.isBlank()) "" else if (tableMatchCount == 0) "0" else "1/${tableMatchCount}"
            return
        }
        if (query.isBlank()) { searchCount.text = ""; return }
        ensureHaystack() ?: return
        val low = lowered ?: return
        val q = String(CharArray(query.length) { Character.toLowerCase(query[it]) })
        // Count (capped) and show the first match at or after the current reading position.
        var count = 0
        var from = 0
        while (count < 99_999) {
            val i = low.indexOf(q, from)
            if (i < 0) break
            count++
            from = i + q.length
        }
        searchCount.text = if (count == 0) "0" else if (count >= 99_999) "99999+" else count.toString()
        if (count > 0) {
            val begin = currentTopOffset()
            var hit = low.indexOf(q, begin)
            if (hit < 0) hit = low.indexOf(q, 0)
            showMatch(hit, q.length, low, q)
        }
    }

    private fun step(forward: Boolean) {
        val query = searchInput.text.toString()
        if (query.isBlank()) return
        val table = tableView
        if (table != null) {
            if (tableMatchCount == 0) { startSearch(query); return }
            val index = table.step(forward)
            if (index >= 0) searchCount.text = "${index + 1}/$tableMatchCount"
            return
        }
        ensureHaystack() ?: return
        val low = lowered ?: return
        val q = String(CharArray(query.length) { Character.toLowerCase(query[it]) })
        if (searchStart < 0) { startSearch(query); return }
        val hit = if (forward) {
            low.indexOf(q, searchStart + 1).let { if (it < 0) low.indexOf(q, 0) else it }
        } else {
            (if (searchStart - 1 >= 0) low.lastIndexOf(q, searchStart - 1) else -1).let { if (it < 0) low.lastIndexOf(q) else it }
        }
        if (hit < 0) { searchCount.text = "0"; return }
        showMatch(hit, q.length, low, q)
    }

    private fun showMatch(start: Int, length: Int, low: String, q: String) {
        val doc = mdDoc
        if (doc != null) {
            doc.showMatch(start, length)
        } else {
            val tv = textView ?: return
            val spannable = tv.text as? Spannable ?: return
            highlightSpan?.let { spannable.removeSpan(it) }
            val span = BackgroundColorSpan(SEARCH_HIGHLIGHT)
            spannable.setSpan(span, start, start + length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            highlightSpan = span
        }
        searchStart = start
        searchEnd = start + length
        scrollToOffset(start, anchorFraction = 0.3f)
        // Position among matches is only counted on demand; keep the total and show it.
        var count = 0
        var from = 0
        var position = 0
        while (count < 99_999) {
            val i = low.indexOf(q, from)
            if (i < 0) break
            count++
            if (i <= start) position = count
            from = i + q.length
        }
        searchCount.text = if (count >= 99_999) "$position/99999+" else "$position/$count"
    }

    // ---- go to --------------------------------------------------------------------------------------------

    private fun showGoTo() {
        val table = tableView
        if (table == null && (textView == null || (fileType == FileType.MARKDOWN && markdownRendered))) {
            Toast.makeText(this, "Switch to source view to go to a line", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = if (table != null) "Row number" else "Line number"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setTextColor(ViewerUtils.FOREGROUND)
            setHintTextColor(ViewerUtils.TERTIARY)
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input, ViewGroup.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this)
            .setTitle(if (table != null) "Go to row" else "Go to line")
            .setView(frame)
            .setPositiveButton("Go") { _, _ ->
                val number = input.text.toString().trim().toIntOrNull() ?: return@setPositiveButton
                if (table != null) table.scrollToRow(number - 1) else goToLine(number)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun goToLine(number: Int) {
        val text = rawText.let { textView?.text?.toString() ?: it }
        val index = number - firstLineNumber
        if (index < 0) {
            Toast.makeText(this, "This view starts at line $firstLineNumber", Toast.LENGTH_SHORT).show()
            return
        }
        var offset = 0
        var line = 0
        while (line < index) {
            val next = text.indexOf('\n', offset)
            if (next < 0) {
                Toast.makeText(this, "The file has fewer lines than that", Toast.LENGTH_SHORT).show()
                scrollToOffset(text.length)
                return
            }
            offset = next + 1
            line++
        }
        scrollToOffset(offset)
    }

    // ---- links --------------------------------------------------------------------------------------------

    private fun openLinkFromText() {
        val urls = ShareNaming.extractUrls(rawText)
        when {
            urls.isEmpty() -> Toast.makeText(this, "No link found in this file", Toast.LENGTH_SHORT).show()
            urls.size == 1 -> LinkSupport.confirmAndOpen(this, urls[0])
            else -> {
                val shown = urls.take(20)
                AlertDialog.Builder(this)
                    .setTitle("Open which link?")
                    .setItems(shown.toTypedArray()) { _, which -> LinkSupport.confirmAndOpen(this, shown[which]) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------

    override fun onPause() {
        savePosition()
        super.onPause()
    }

    override fun onDestroy() {
        textView = null
        mdDoc = null
        scroller = null
        tableView = null
        if (::hint.isInitialized) hint.release()
        super.onDestroy()
    }

    /** What the viewer knows about the text it loaded: encoding, size of the loaded part, and kind-specific counts. */
    private fun textDetails(): String {
        val text = rawText
        var lines = 1
        for (ch in text) if (ch == '\n') lines++
        return buildString {
            append("Encoding\n$charsetName\n\n")
            append("Loaded text\n${"%,d".format(lines)} lines, ${"%,d".format(text.length)} characters")
            if (headTruncated || tailMode) append(" (part of the file)")
            append("\n")
            when (fileType) {
                FileType.MARKDOWN -> {
                    val headings = text.lineSequence().count { it.startsWith("#") && it.drop(it.takeWhile { c -> c == '#' }.length).startsWith(" ") }
                    append("\nMarkdown\n$headings headings, ${"%,d".format(Regex("\\S+").findAll(text).count())} words\n")
                }
                FileType.CSV -> tableView?.let { append("\nTable\nShown as a table; use Table / source for the raw text\n") }
                FileType.JSON -> append("\nJSON\nShown formatted unless Formatted / raw is switched\n")
                else -> {}
            }
        }.trimEnd()
    }

    private fun InputStream.readLimited(maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (total < maxBytes) {
            val count = read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - total).toInt())
            if (count < 0) break
            output.write(buffer, 0, count)
            total += count
        }
        return output.toByteArray()
    }
}
