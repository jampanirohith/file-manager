package com.example.universalviewer

import android.app.AlertDialog
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.io.RandomAccess
import com.example.universalviewer.io.readBytes
import com.example.universalviewer.util.HexTools
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hex view for anything with no better viewer. The file is read one page (64 KB) at a time through a random-access source, so
 * a multi-gigabyte file opens at once and nothing is held in memory but the page on screen. Pages can be stepped through,
 * jumped to by offset (hex or decimal), scrubbed, and searched for text or hex bytes across the whole file.
 */
class HexViewerActivity : AppCompatActivity() {

    private companion object {
        const val PAGE_BYTES = 64 * 1024
        const val HIGHLIGHT = 0x88FFD54F.toInt()
        const val SCRUB_STEPS = 10_000
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private var source: RandomAccess? = null
    private var size = 0L
    private var digits = 8
    private var pageStart = 0L
    private var pageLength = 0

    private lateinit var root: LinearLayout
    private lateinit var textView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var scrub: SeekBar
    private lateinit var controls: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchState: TextView

    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-hex-page") }
    private val searcher = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-hex-search") }
    private val loadToken = AtomicInteger(0)
    private val searchToken = AtomicInteger(0)
    @Volatile private var closed = false
    private var hit = -1L
    private var hitLength = 0
    private var userScrubbing = false

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Unknown file"
        val dark = ViewerUtils.isDarkTheme(this)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, dark)
        ViewerUi.padForSystemBars(root)
        root.addView(
            ViewerUi.toolbar(
                this, fileName, dark,
                subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
                onBack = { BackPolicy.up(this) },
                onShare = { ViewerUtils.share(this, uri, fileName) },
                onInfo = { ViewerUtils.showFileInfo(this, uri) },
                onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
                onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
                menu = listOf(MenuAction("goto", "Go to offset", R.drawable.ic_goto) { showGoTo() }),
                actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { toggleSearch() })
            ),
            LinearLayout.LayoutParams(-1, dp(56))
        )
        buildSearchBar()

        textView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(ViewerUtils.FOREGROUND)
            background = ViewerUi.appBackground(this@HexViewerActivity)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setHorizontallyScrolling(true)
            setTextIsSelectable(true)
            text = "Opening…"
        }
        // Rows are 16 bytes wide; scroll sideways instead of letting them wrap and break the columns.
        val sideways = HorizontalScrollView(this).apply { addView(textView, ViewGroup.LayoutParams(-2, -2)) }
        scroll = ScrollView(this).apply { addView(sideways, ViewGroup.LayoutParams(-1, -2)) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        status = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(dp(16), dp(4), dp(16), 0)
        }
        scrub = SeekBar(this).apply {
            max = SCRUB_STEPS
            ViewerUi.styleSeekBar(this)
            contentDescription = "Position in file"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || size <= 0) return
                    val target = (progress.toLong() * (size - 1)) / SCRUB_STEPS
                    status.text = "Release to go to " + offsetText(HexTools.alignDown(target, PAGE_BYTES))
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { userScrubbing = true }
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    userScrubbing = false
                    if (size > 0) loadPage(HexTools.alignDown((bar!!.progress.toLong() * (size - 1)) / SCRUB_STEPS, PAGE_BYTES), hitAt = -1)
                }
            })
        }
        controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), dp(6))
            addView(ViewerUi.chip(this@HexViewerActivity, "⏮") { loadPage(0, -1) }.apply { contentDescription = "First page" })
            addView(ViewerUi.chip(this@HexViewerActivity, "◀ Previous") { loadPage(pageStart - PAGE_BYTES, -1) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            addView(View(this@HexViewerActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(ViewerUi.chip(this@HexViewerActivity, "Next ▶") { loadPage(pageStart + PAGE_BYTES, -1) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            addView(ViewerUi.chip(this@HexViewerActivity, "⏭") { loadPage(HexTools.alignDown(size - 1, PAGE_BYTES), -1) }.apply { contentDescription = "Last page" })
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(scrub, LinearLayout.LayoutParams(-1, dp(44)).apply { setMargins(dp(8), 0, dp(8), 0) })
        root.addView(controls, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)

        loader.execute {
            try {
                val src = AndroidSources.open(this, uri, spillTag = "hex")
                if (closed) { src.close(); return@execute }
                source = src
                size = src.size
                digits = HexTools.offsetDigits(size)
                val start = HexTools.alignDown(ViewerStateStore.hexOffset(this, uri).coerceIn(0, maxOf(size - 1, 0)), PAGE_BYTES)
                runOnUiThread {
                    val multiPage = size > PAGE_BYTES
                    scrub.visibility = if (multiPage) View.VISIBLE else View.GONE
                    controls.visibility = if (multiPage) View.VISIBLE else View.GONE
                    loadPage(start, -1)
                }
            } catch (e: Exception) {
                runOnUiThread { textView.text = "Couldn't read this file. It may have been moved or deleted, or it is no longer shared with this app." }
            }
        }
    }

    // ---- paging -----------------------------------------------------------------------------------------------

    private fun offsetText(offset: Long): String = "0x" + String.format(java.util.Locale.ROOT, "%0${digits}X", offset)

    /**
     * Shows the page that starts at [start] (clamped and aligned). When [hitAt] is a file offset, the match there is highlighted
     * and scrolled into view.
     */
    private fun loadPage(start: Long, hitAt: Long) {
        val src = source ?: return
        if (size <= 0) {
            textView.text = "Empty file."
            status.text = ""
            return
        }
        val clamped = HexTools.alignDown(start.coerceIn(0, size - 1), PAGE_BYTES)
        val token = loadToken.incrementAndGet()
        loader.execute {
            try {
                val bytes = src.readBytes(clamped, PAGE_BYTES)
                val rows = HexTools.formatRows(bytes, bytes.size, clamped, digits)
                if (closed || token != loadToken.get()) return@execute
                runOnUiThread {
                    if (closed || token != loadToken.get()) return@runOnUiThread
                    pageStart = clamped
                    pageLength = bytes.size
                    showRows(rows, hitAt)
                }
            } catch (e: Exception) {
                runOnUiThread { if (!closed) textView.text = "Couldn't read this part of the file. Try going back and opening it again." }
            }
        }
    }

    private fun showRows(rows: String, hitAt: Long) {
        val shown: CharSequence = if (hitAt >= pageStart && hitAt < pageStart + pageLength && hitLength > 0) highlighted(rows, hitAt) else rows
        textView.text = shown
        val end = pageStart + pageLength - 1
        status.text = "${offsetText(pageStart)} – ${offsetText(end)} of ${offsetText(size - 1)}  (${ViewerUtils.formatSize(size)})"
        if (!userScrubbing && size > 1) scrub.progress = ((pageStart * SCRUB_STEPS) / (size - 1)).toInt().coerceIn(0, SCRUB_STEPS)
        if (hitAt in pageStart..end) {
            val row = ((hitAt - pageStart) / HexTools.ROW).toInt()
            scroll.post { scroll.scrollTo(0, (row * textView.lineHeight - scroll.height / 3).coerceAtLeast(0)) }
        } else {
            scroll.scrollTo(0, 0)
        }
        ViewerStateStore.saveHexOffset(this, uri, pageStart)
    }

    /** Marks the matched bytes in both the hex and the ASCII column. */
    private fun highlighted(rows: String, hitAt: Long): CharSequence {
        val spannable = SpannableString(rows)
        val firstRowChars = HexTools.rowLength(digits, HexTools.ROW)
        val limit = minOf(hitLength.toLong(), pageStart + pageLength - hitAt).toInt()
        for (i in 0 until limit) {
            val rel = (hitAt - pageStart + i)
            val row = (rel / HexTools.ROW).toInt()
            val col = (rel % HexTools.ROW).toInt()
            val rowStart = row * firstRowChars
            val hexAt = rowStart + HexTools.hexColumn(digits, col)
            val asciiAt = rowStart + HexTools.asciiColumn(digits, col)
            if (hexAt + 2 <= rows.length) spannable.setSpan(BackgroundColorSpan(HIGHLIGHT), hexAt, hexAt + 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (asciiAt + 1 <= rows.length) spannable.setSpan(BackgroundColorSpan(HIGHLIGHT), asciiAt, asciiAt + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return spannable
    }

    private fun showGoTo() {
        if (size <= 0) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "0x1F40 or 8000"
            setSingleLine(true)
        }
        val pad = dp(20)
        val box = FrameLayout(this).apply { setPadding(pad, dp(8), pad, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle("Go to offset")
            .setMessage("Hex (0x…, …h) or decimal. The file is ${"%,d".format(size)} bytes.")
            .setView(box)
            .setPositiveButton("Go") { _, _ ->
                val offset = HexTools.parseOffset(input.text.toString(), size)
                if (offset == null) {
                    Toast.makeText(this, "That isn't an offset inside this file", Toast.LENGTH_SHORT).show()
                } else {
                    hitLength = 1
                    loadPage(HexTools.alignDown(offset, PAGE_BYTES), offset)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- search -----------------------------------------------------------------------------------------------

    private fun buildSearchBar() {
        searchInput = EditText(this).apply {
            hint = "Text, or hex: DE AD BE EF"
            setHintTextColor(ViewerUtils.TERTIARY)
            setTextColor(ViewerUtils.FOREGROUND)
            textSize = 15f
            setSingleLine(true)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) { search(forward = true, fromHit = false); true } else false
            }
        }
        searchState = TextView(this).apply {
            textSize = 12f
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(dp(6), 0, dp(6), 0)
        }
        searchBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.glassBackground(this@HexViewerActivity, 16)
            setPadding(dp(14), 0, dp(4), 0)
            visibility = View.GONE
            addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(searchState, LinearLayout.LayoutParams(-2, -2))
            addView(ViewerUi.iconButton(this@HexViewerActivity, R.drawable.ic_prev, "Previous match", 48, 20) { search(forward = false, fromHit = true) })
            addView(ViewerUi.iconButton(this@HexViewerActivity, R.drawable.ic_next, "Next match", 48, 20) { search(forward = true, fromHit = true) })
        }
        root.addView(searchBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) })
    }

    private fun toggleSearch() {
        val show = searchBar.visibility != View.VISIBLE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) {
            searchBar.visibility = View.VISIBLE
            searchInput.requestFocus()
            imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
        } else {
            searchBar.visibility = View.GONE
            searchToken.incrementAndGet()
            hit = -1; hitLength = 0
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }

    private fun search(forward: Boolean, fromHit: Boolean) {
        val src = source ?: return
        val pattern = HexTools.parseQuery(searchInput.text.toString())
        if (pattern == null) {
            searchState.text = if (searchInput.text.isBlank()) "" else "Invalid hex"
            return
        }
        val token = searchToken.incrementAndGet()
        val from = if (fromHit && hit >= 0) (if (forward) hit + 1 else hit - 1) else if (forward) pageStart else pageStart + pageLength - 1
        searchState.text = "Searching…"
        searcher.execute {
            val cancelled = { closed || token != searchToken.get() }
            var found = try { HexTools.find(src, pattern, from.coerceAtLeast(0), forward, cancelled) } catch (_: Exception) { -1L }
            var wrapped = false
            if (found < 0 && !cancelled()) {
                wrapped = true
                found = try { HexTools.find(src, pattern, if (forward) 0 else size - 1, forward, cancelled) } catch (_: Exception) { -1L }
            }
            if (cancelled()) return@execute
            val result = found
            runOnUiThread {
                if (closed || token != searchToken.get()) return@runOnUiThread
                if (result < 0) {
                    hit = -1; hitLength = 0
                    searchState.text = "No matches"
                } else {
                    hit = result; hitLength = pattern.size
                    searchState.text = (if (wrapped) "Wrapped · " else "") + offsetText(result)
                    loadPage(HexTools.alignDown(result, PAGE_BYTES), result)
                }
            }
        }
    }

    override fun onDestroy() {
        closed = true
        loadToken.incrementAndGet()
        searchToken.incrementAndGet()
        searcher.shutdownNow()
        loader.execute { runCatching { source?.close() } }
        loader.shutdown()
        super.onDestroy()
    }
}
