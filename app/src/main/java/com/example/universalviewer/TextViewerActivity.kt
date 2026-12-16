package com.example.universalviewer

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
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.doOnLayout
import com.example.universalviewer.text.TextScale
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Text, code, Markdown, JSON and CSV/TSV.
 *
 * - Decoding: BOM, then UTF-8, then the HTML-style fallbacks in [TextDecoding]; content that is really binary
 *   is handed to the hex viewer instead of being shown as garbage.
 * - Large files: the first 8 MB are shown; a "Show end of file" action loads the last 8 MB with correct line
 *   numbers. Syntax colouring is skipped above 1 million characters so opening stays quick.
 * - The reading position is saved as a character offset, so it survives changes of text size and word wrap.
 * - Pinch resizes the text (75 %-300 % of the reader's baseline, see [TextScale]); there is no size menu. The reading anchor (the
 *   first visible line and how far into it) is captured when the pinch starts and restored after every step.
 * - Search is a bar under the toolbar with next/previous. The overflow menu holds only what applies to this file: the
 *   Markdown / JSON / CSV view switch, Wrap text for code-style views, and Keep permanently for a temporary shared text.
 *   Links are tappable in the text itself (they ask before opening); there is no generic "Open link" row.
 */
class TextViewerActivity : AppCompatActivity() {

    private companion object {
        const val MAX_BYTES = 8L * 1024L * 1024L
        const val HIGHLIGHT_LIMIT_CHARS = 1_000_000
        const val LINKIFY_LIMIT_CHARS = 1_000_000
        const val SEARCH_HIGHLIGHT = 0x66FFD54F
        const val MARKDOWN_RENDER_LIMIT = 800_000
        const val MARKDOWN_SIZE_BONUS = 1.5f
        /** Above this many characters a re-layout per pinch step is too slow; the size is applied when the fingers lift. */
        const val DEFER_SCALING_CHARS = 400_000
    }

    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var sheet: SheetPanel
    private lateinit var toolbar: Toolbar
    private lateinit var content: FrameLayout
    private lateinit var noticeBar: LinearLayout
    private lateinit var noticeText: TextView
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private lateinit var hint: HintPill
    private var pinchAnchor: Anchor? = null

    /** Where the reader is, independent of text size: the character offset of the top line and how far into that line the top edge is. */
    private class Anchor(val offset: Int, val lineFraction: Float)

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

    private var textScale = TextScale.DEFAULT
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
        textScale = ViewerStateStore.textScale(this)
        wordWrap = ViewerStateStore.wordWrap(this)
        markdownRendered = ViewerStateStore.markdownRendered(this, uri)
        rawView = ViewerStateStore.rawView(this, uri)
        totalSize = FileTypeDetector.getSize(this, uri)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)

        toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, textDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            // Search is the one icon in the bar; everything else this file can do is in the menu, built when it opens.
            menuProvider = { viewerMenu() },
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { toggleSearchBar() })
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this, 56)))

        buildNoticeBar()
        buildSearchBar()
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        hint = HintPill(content, bottomMarginDp = 24)
        // The sheet draws over the whole screen, so it lives beside the content column, not inside it.
        frame = FrameLayout(this)
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))
        sheet = SheetPanel(this, frame)
        setContentView(frame)

        BackPolicy.install(this,
            BackLayer("sheet", { sheet.isShowing }, { sheet.pop() }),
            BackLayer("search", { searchBar.visibility == View.VISIBLE }, { toggleSearchBar() }))

        content.addView(ViewerUi.loadingScreen(this, "Opening…"), ViewGroup.LayoutParams(-1, -1))
        loadHead()
    }

    // ---- menu and display options -------------------------------------------------------------------------

    /** The text size in sp: the reader's baseline at the current scale. */
    private fun sizeSp(): Float = TextScale.sp(TextScale.NORMAL_BASE_SP, textScale)

    /**
     * Only what applies to this file right now. A row is never shown when its action is unavailable: the view switch exists for
     * Markdown, JSON and CSV; Wrap text only where lines can overflow (code-style views); Keep permanently only for a temporary
     * shared text. Size is a pinch and links are tappable in the text, so neither has a row.
     */
    private fun viewerMenu(): List<MenuAction> {
        val out = ArrayList<MenuAction>()
        if (loaded) switchRow()?.let { out += it }
        if (loaded && textView is CodeTextView) {
            out += MenuAction("wrap", "Wrap text", R.drawable.ic_wrap, subtitle = if (wordWrap) "On" else "Off") { toggleWrap() }
        }
        if (SharedTextStore.isTemporary(this, uri)) out += MenuAction("keep", "Keep permanently", R.drawable.ic_keep, subtitle = "Stays in Downloads") {
            SharedTextStore.keepPermanently(this, uri)
            Toast.makeText(this, "This file will be kept in Downloads", Toast.LENGTH_SHORT).show()
        }
        return out
    }

    /** Markdown, JSON and CSV have two faces; the row names the one a tap switches to. */
    private fun switchRow(): MenuAction? = when (fileType) {
        FileType.MARKDOWN -> if (markdownRendered) MenuAction("view", "Show Markdown source", R.drawable.ic_code) { toggleMarkdown() }
            else MenuAction("view", "Show rendered Markdown", R.drawable.ic_doc) { toggleMarkdown() }
        FileType.JSON -> if (rawView) MenuAction("view", "Show formatted JSON", R.drawable.ic_list) { toggleRaw() }
            else MenuAction("view", "Show raw JSON", R.drawable.ic_code) { toggleRaw() }
        FileType.CSV -> if (rawView) MenuAction("view", "Show as table", R.drawable.ic_table) { toggleRaw() }
            else MenuAction("view", "Show source", R.drawable.ic_code) { toggleRaw() }
        else -> null
    }

    private fun showSizeHint() {
        if (::hint.isInitialized) hint.show("Text size ${TextScale.percent(textScale)}%", 900)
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
            addView(searchInput, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(searchCount, LinearLayout.LayoutParams(-2, -2))
            addView(ViewerUi.iconButton(this@TextViewerActivity, R.drawable.ic_prev, "Previous match", 48, 20) { step(false) })
            addView(ViewerUi.iconButton(this@TextViewerActivity, R.drawable.ic_next, "Next match", 48, 20) { step(true) })
            addView(ViewerUi.iconButton(this@TextViewerActivity, R.drawable.ic_close, "Close search", 48, 20) { toggleSearchBar() })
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
        content.addView(
            ViewerUi.problemScreen(
                this, "Couldn't read this file",
                "The file may have been moved or deleted, or it is no longer shared with this app.",
                listOf(
                    ViewerUi.ProblemAction("Try again", primary = true) { reloadHead() },
                    ViewerUi.ProblemAction("Open with another app") { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) }
                ),
                details = "Reason: ${Redact.error(e)}\nFile: ${Redact.name(fileName)}"
            ),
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
            textSize = sizeSp()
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
            textSize = sizeSp()
            firstLineNumber = this@TextViewerActivity.firstLineNumber
            setPadding(dp(76), dp(14), dp(16), dp(14))
            if (text.length <= HIGHLIGHT_LIMIT_CHARS) setCode(text, if (fileType == FileType.JSON) "json" else extension, ViewerUtils.isDarkTheme(this@TextViewerActivity), fileName) else setPlain(text)
            // URLs are tappable in place (they ask before opening), so no menu row is needed for them.
            if (text.length <= LINKIFY_LIMIT_CHARS) (this.text as? Spannable)?.let { LinkSupport.addLinks(it) }
            movementMethod = LinkSupport.SelectableLinks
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
        val doc = MarkdownDocView(this, document, sizeSp() + MARKDOWN_SIZE_BONUS)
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

    /**
     * Two-finger pinch resizes the text. The anchor is captured once when the pinch starts; every step re-applies it, so the
     * same line stays at the same place however far the text grows. Very large texts are re-laid out once, when the fingers lift,
     * and only the percentage follows the pinch meanwhile.
     */
    private fun pinchable(view: View): View = PinchLayout(this, view,
        onBegin = { pinchAnchor = captureAnchor() },
        onEnd = {
            if (deferScaling() && pinchPending) { pinchPending = false; applyScale(textScale, pinchAnchor) }
            pinchAnchor = null
            ViewerStateStore.saveTextScale(this, textScale)
        }
    ) { factor ->
        val next = TextScale.next(textScale, factor)
        if (TextScale.isMeaningful(textScale, next)) {
            textScale = next
            showSizeHint()
            if (deferScaling()) pinchPending = true else applyScale(next, pinchAnchor)
        }
    }

    private var pinchPending = false

    private fun deferScaling(): Boolean = rawText.length > DEFER_SCALING_CHARS

    private fun buildCsv(text: String): View {
        val delimiter = CsvParser.detectDelimiter(text.take(16 * 1024), extension)
        val rows = CsvParser.parse(text, delimiter)
        if (rows.isEmpty()) return ViewerUi.messageView(this, "This file has no rows.", true)
        val table = TableView(this)
        table.setData(rows, CsvParser.looksLikeHeader(rows))
        table.setTextSizeSp(sizeSp())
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

    /** The reading anchor right now: top line's offset and how far into that line the top edge sits. */
    private fun captureAnchor(): Anchor {
        val offset = currentTopOffset()
        val tv = textView
        val sc = scroller
        val layout = tv?.layout
        if (mdDoc != null || tv == null || sc == null || layout == null) return Anchor(offset, 0f)
        val y = (sc.scrollY - tv.paddingTop).coerceAtLeast(0)
        val line = layout.getLineForVertical(y)
        val height = (layout.getLineBottom(line) - layout.getLineTop(line)).coerceAtLeast(1)
        return Anchor(offset, ((y - layout.getLineTop(line)).toFloat() / height).coerceIn(0f, 1f))
    }

    /**
     * Scrolls so that [offset] sits [anchorFraction] of the way down the screen. Runs in the layout pass that follows a size
     * change, before the next frame is drawn, so a pinch never shows the text jumping to the top and back.
     */
    private fun scrollToOffset(offset: Int, anchorFraction: Float = 0f, lineFraction: Float = 0f) {
        mdDoc?.let { doc ->
            val sc = scroller ?: return
            doc.doOnLayout {
                val y = doc.yOfOffset(offset.coerceIn(0, doc.plainText.length))
                if (y >= 0) sc.scrollTo(0, (y - (sc.height * anchorFraction).toInt()).coerceAtLeast(0))
            }
            return
        }
        val tv = textView ?: return
        val sc = scroller ?: return
        tv.doOnLayout {
            val layout = tv.layout ?: return@doOnLayout
            val safe = offset.coerceIn(0, (tv.text?.length ?: 0))
            val line = layout.getLineForOffset(safe)
            val lineHeight = layout.getLineBottom(line) - layout.getLineTop(line)
            val y = layout.getLineTop(line) + tv.paddingTop + (lineHeight * lineFraction).toInt() - (sc.height * anchorFraction).toInt()
            sc.scrollTo(0, y.coerceAtLeast(0))
        }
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

    /** Applies [scale] to whatever is on screen and puts the reading anchor back. */
    private fun applyScale(scale: Float, anchor: Anchor?) {
        val keep = anchor ?: captureAnchor()
        val sp = TextScale.sp(TextScale.NORMAL_BASE_SP, scale)
        mdDoc?.setBaseSize(sp + MARKDOWN_SIZE_BONUS)
        textView?.textSize = sp
        tableView?.setTextSizeSp(sp)
        if (tableView == null) scrollToOffset(keep.offset, lineFraction = keep.lineFraction)
    }

    private fun toggleWrap() {
        if (tableView != null) return
        val keep = currentTopOffset()
        wordWrap = !wordWrap
        ViewerStateStore.saveWordWrap(this, wordWrap)
        render(restore = false)
        scrollToOffset(keep)
        hint.show(if (wordWrap) "Wrap text on" else "Wrap text off")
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

    // ---- lifecycle ----------------------------------------------------------------------------------------

    override fun onPause() {
        savePosition()
        super.onPause()
    }

    override fun onDestroy() {
        if (::sheet.isInitialized) sheet.dismiss()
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
