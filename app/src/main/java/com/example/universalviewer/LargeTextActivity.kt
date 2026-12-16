package com.example.universalviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.universalviewer.io.AndroidSources
import com.example.universalviewer.io.RandomAccess
import com.example.universalviewer.io.readBytes
import com.example.universalviewer.text.LineIndex
import com.example.universalviewer.text.TextCharset
import com.example.universalviewer.text.TextScale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The whole of a big text file, not just its first 8 MB. Lines are read on demand through a sparse line index, so a log of
 * several hundred megabytes opens at once and never sits in memory. Search covers the entire file (as far as indexing has got,
 * which is shown), the scrubber places you in the file, and the reading position is remembered.
 *
 * Plain text only: files in UTF-16/32 can't be scanned byte-wise and stay in the normal text viewer.
 *
 * Reading controls are gestures: scroll, long-press a line to copy it, and pinch to resize (75 %-300 % of this reader's
 * baseline). A pinch re-binds only the rows on screen and keeps the first visible line at the same pixel position; the file is
 * never loaded into memory to do it. The position read-out and scrubber float over the text while it moves and fade away, so
 * they never take space from the lines. The overflow menu has only the shared file actions; Search is in the top bar.
 */
class LargeTextActivity : AppCompatActivity() {

    private companion object {
        const val PAGE = 64
        const val MAX_LINE_CHARS = 4000
        const val MAX_CACHED_PAGES = 48
        const val SEARCH_HIGHLIGHT = 0x66FFD54F
        const val SCRUB_STEPS = 10_000
        const val NAV_HIDE_MS = 1_600L
    }

    private lateinit var uri: Uri
    private lateinit var fileName: String
    private var source: RandomAccess? = null
    private var index: LineIndex? = null
    private var charsetLabel = "UTF-8"

    private lateinit var root: LinearLayout
    private lateinit var list: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: LineAdapter
    private lateinit var status: TextView
    private lateinit var scrub: SeekBar
    private lateinit var navOverlay: LinearLayout
    private lateinit var hint: HintPill
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchState: TextView
    private lateinit var loading: View

    private val handler = Handler(Looper.getMainLooper())
    private val indexExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-large-index") }
    private val pageExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-large-pages") }
    private val searchExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-large-search") }

    @Volatile private var closed = false
    private val searchToken = AtomicInteger(0)

    private val pages = object : LinkedHashMap<Long, List<String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<String>>?): Boolean = size > MAX_CACHED_PAGES
    }
    private val pending = HashSet<Long>()

    private var textScale = TextScale.DEFAULT
    private var pinchAnchor: IntArray? = null
    private var shownLines = 0
    private var gutterDigits = 4
    private var lastLineCount = 0L
    private var restoreLine = -1L
    private var userScrubbing = false

    private var hitLine = -1L
    private var hitColumn = 0
    private var hitLength = 0

    private val ticker = object : Runnable {
        override fun run() {
            refreshIndexState()
            if (!closed) handler.postDelayed(this, 350)
        }
    }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Text file"
        textScale = ViewerStateStore.textScale(this)
        restoreLine = ViewerStateStore.textLine(this, uri)

        ViewerUi.edgeToEdge(this)
        root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)

        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, details()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            actions = listOf(ToolbarAction("Search", R.drawable.ic_search) { toggleSearch() })
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        buildSearchBar()

        val body = FrameLayout(this)
        layoutManager = LinearLayoutManager(this)
        adapter = LineAdapter()
        list = RecyclerView(this).apply {
            layoutManager = this@LargeTextActivity.layoutManager
            adapter = this@LargeTextActivity.adapter
            setItemViewCacheSize(8)
            overScrollMode = View.OVER_SCROLL_NEVER
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = onScrolledLines()
            })
        }
        // Two fingers resize the lines; one finger still scrolls, long-press still copies a line.
        val pinch = PinchLayout(this, list,
            onBegin = { pinchAnchor = captureAnchor() },
            onEnd = { pinchAnchor = null; ViewerStateStore.saveTextScale(this, textScale) }
        ) { factor ->
            val next = TextScale.next(textScale, factor)
            if (TextScale.isMeaningful(textScale, next)) {
                textScale = next
                applyScale()
                hint.show("Text size ${TextScale.percent(textScale)}%", 900)
            }
        }
        body.addView(pinch, FrameLayout.LayoutParams(-1, -1))
        loading = ViewerUi.loadingScreen(this, "Opening…")
        body.addView(loading, FrameLayout.LayoutParams(-1, -1))
        hint = HintPill(body, bottomMarginDp = 72)
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        status = TextView(this).apply {
            textSize = 12f
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(dp(16), dp(4), dp(16), 0)
        }
        scrub = SeekBar(this).apply {
            max = SCRUB_STEPS
            ViewerUi.styleSeekBar(this)
            contentDescription = "Position in file"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val total = shownLines
                    if (total > 0) layoutManager.scrollToPositionWithOffset(((progress.toLong() * (total - 1)) / SCRUB_STEPS).toInt(), 0)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { userScrubbing = true; handler.removeCallbacks(hideNav) }
                override fun onStopTrackingTouch(bar: SeekBar?) { userScrubbing = false; scheduleNavHide() }
            })
        }
        navOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ViewerUi.overlayBackground(this@LargeTextActivity, 16)
            setPadding(dp(8), dp(6), dp(8), dp(2))
            elevation = dp(4).toFloat()
            visibility = View.GONE
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(scrub, LinearLayout.LayoutParams(-1, dp(40)))
        }
        status.setPadding(dp(8), 0, dp(8), 0)
        body.addView(navOverlay, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(12)) })
        setContentView(root)

        BackPolicy.install(this,
            BackLayer("search", { searchBar.visibility == View.VISIBLE }, { toggleSearch() }))

        openAndIndex()
        handler.post(ticker)
    }

    // ---- opening and indexing ---------------------------------------------------------------------------------

    private fun openAndIndex() {
        indexExecutor.execute {
            try {
                val src = AndroidSources.open(this, uri, spillTag = "large")
                if (closed) { src.close(); return@execute }
                source = src
                val head = src.readBytes(0, 64 * 1024)
                val detected = TextCharset.detect(head)
                if (detected.wide) {
                    runOnUiThread { Toast.makeText(this, "This encoding can't be read as a large file here", Toast.LENGTH_LONG).show(); finish() }
                    return@execute
                }
                charsetLabel = detected.charset.name()
                val idx = LineIndex(src, detected.charset, startOffset = detected.bomBytes.toLong())
                index = idx
                runOnUiThread { loading.visibility = View.GONE }
                idx.build(cancelled = { closed })
            } catch (e: Exception) {
                runOnUiThread {
                    if (closed) return@runOnUiThread
                    loading.visibility = View.GONE
                    root.addView(
                        ViewerUi.errorScreen(this, "Couldn't read this file. It may have been moved or deleted, or it is no longer shared with this app.") {
                            ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))
                        },
                        LinearLayout.LayoutParams(-1, 0, 1f)
                    )
                }
            }
        }
    }

    private fun refreshIndexState() {
        val idx = index ?: return
        val count = idx.lineCount
        if (count != lastLineCount) {
            lastLineCount = count
            val before = shownLines
            shownLines = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val digits = shownLines.toString().length.coerceAtLeast(3)
            if (digits != gutterDigits) { gutterDigits = digits; adapter.notifyDataSetChanged() }
            else if (shownLines > before) adapter.notifyItemRangeInserted(before, shownLines - before)
        }
        if (restoreLine >= 0 && count > restoreLine) {
            layoutManager.scrollToPositionWithOffset(restoreLine.toInt(), 0)
            restoreLine = -1
        }
        updateStatus()
    }

    private fun updateStatus() {
        val idx = index ?: return
        val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val total = idx.lineCount
        val scanned = if (idx.sizeBytes > 0) (idx.scannedBytes * 100 / idx.sizeBytes).toInt() else 100
        val where = if (total == 0L) "Empty file" else "Line ${"%,d".format(first + 1)} of ${"%,d".format(total)}"
        status.text = if (idx.complete) where else "$where · reading the file… $scanned%"
    }

    private val hideNav = Runnable { if (!userScrubbing && !closed) ViewerUi.fade(navOverlay, false) }

    private fun scheduleNavHide() {
        handler.removeCallbacks(hideNav)
        handler.postDelayed(hideNav, NAV_HIDE_MS)
    }

    private fun showNav() {
        if (shownLines < 2 || ::navOverlay.isInitialized.not()) return
        if (navOverlay.visibility != View.VISIBLE) ViewerUi.fade(navOverlay, true) else navOverlay.alpha = 1f
        if (!userScrubbing) scheduleNavHide()
    }

    private fun onScrolledLines() {
        updateStatus()
        showNav()
        if (!userScrubbing && shownLines > 1) {
            val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
            scrub.progress = ((first.toLong() * SCRUB_STEPS) / (shownLines - 1)).toInt().coerceIn(0, SCRUB_STEPS)
        }
    }

    // ---- line access --------------------------------------------------------------------------------------------

    private fun lineText(position: Int): String? {
        val page = position / PAGE.toLong()
        val cached = synchronized(pages) { pages[page] }
        if (cached != null) return cached.getOrNull((position % PAGE))
        requestPage(page)
        return null
    }

    private fun requestPage(page: Long) {
        val idx = index ?: return
        synchronized(pending) { if (!pending.add(page)) return }
        pageExecutor.execute {
            try {
                val lines = idx.readLines(page * PAGE, PAGE, MAX_LINE_CHARS)
                if (lines.isNotEmpty() && !closed) {
                    synchronized(pages) { pages[page] = lines }
                    runOnUiThread { if (!closed) adapter.notifyItemRangeChanged((page * PAGE).toInt(), lines.size) }
                }
            } catch (_: Exception) {
            } finally {
                synchronized(pending) { pending.remove(page) }
            }
        }
    }

    // ---- list ----------------------------------------------------------------------------------------------------

    private class Row(val number: TextView, val text: TextView, root: View) : RecyclerView.ViewHolder(root)

    private inner class LineAdapter : RecyclerView.Adapter<Row>() {
        override fun getItemCount(): Int = shownLines

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            val number = TextView(this@LargeTextActivity).apply {
                typeface = Typeface.MONOSPACE
                gravity = Gravity.END
                setTextColor(ViewerUtils.TERTIARY)
                setPadding(0, 0, dp(10), 0)
            }
            val text = TextView(this@LargeTextActivity).apply {
                typeface = Typeface.MONOSPACE
                setTextColor(ViewerUtils.FOREGROUND)
            }
            val row = LinearLayout(this@LargeTextActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(8), dp(1), dp(10), dp(1))
                addView(number, LinearLayout.LayoutParams(-2, -2))
                addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            return Row(number, text, row)
        }

        override fun onBindViewHolder(holder: Row, position: Int) {
            val sp = TextScale.sp(TextScale.LARGE_BASE_SP, textScale)
            holder.number.textSize = sp
            holder.text.textSize = sp
            holder.number.minWidth = (holder.number.paint.measureText("0") * (gutterDigits + 1)).toInt()
            holder.number.text = (position + 1).toString()
            val line = lineText(position)
            val shown = line ?: "…"
            if (position.toLong() == hitLine && hitLength > 0 && hitColumn + hitLength <= shown.length) {
                val span = SpannableString(shown)
                span.setSpan(BackgroundColorSpan(SEARCH_HIGHLIGHT), hitColumn, hitColumn + hitLength, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                holder.text.text = span
            } else {
                holder.text.text = shown
            }
            holder.itemView.setOnLongClickListener {
                if (line != null) {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Line ${position + 1}", line))
                    Toast.makeText(this@LargeTextActivity, "Line ${position + 1} copied", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
    }

    /** First visible line and its pixel offset from the top of the list (the offset is what makes the anchor exact). */
    private fun captureAnchor(): IntArray {
        val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        val top = layoutManager.findViewByPosition(first)?.top ?: 0
        return intArrayOf(first, top)
    }

    /**
     * Re-binds the rows on screen at the new size and keeps the anchored line where it was. Rows are bound lazily, so only the
     * visible rows (and the few the list keeps ready) are touched; the file's lines are never reloaded or re-read.
     */
    private fun applyScale() {
        val anchor = pinchAnchor ?: captureAnchor()
        adapter.notifyDataSetChanged()
        layoutManager.scrollToPositionWithOffset(anchor[0], anchor[1])
    }

    private fun scrollToLine(line: Long, offsetDp: Int = 0) {
        if (line < 0) return
        layoutManager.scrollToPositionWithOffset(line.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), dp(offsetDp))
    }

    // ---- search --------------------------------------------------------------------------------------------------

    private fun buildSearchBar() {
        searchInput = EditText(this).apply {
            hint = "Search the whole file"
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
            background = ViewerUi.glassBackground(this@LargeTextActivity, 16)
            setPadding(dp(14), 0, dp(4), 0)
            visibility = View.GONE
            addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(searchState, LinearLayout.LayoutParams(-2, -2))
            addView(ViewerUi.iconButton(this@LargeTextActivity, R.drawable.ic_prev, "Previous match", 48, 20) { search(forward = false, fromHit = true) })
            addView(ViewerUi.iconButton(this@LargeTextActivity, R.drawable.ic_next, "Next match", 48, 20) { search(forward = true, fromHit = true) })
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
            setHit(-1, 0, 0)
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }

    private fun setHit(line: Long, column: Int, length: Int) {
        val old = hitLine
        hitLine = line; hitColumn = column; hitLength = length
        if (old >= 0 && old < shownLines) adapter.notifyItemChanged(old.toInt())
        if (line >= 0 && line < shownLines) adapter.notifyItemChanged(line.toInt())
    }

    /**
     * Finds the next / previous match in the whole indexed file. The search runs on its own thread and is cancelled by a newer
     * one, so typing or tapping again never queues work. If nothing is found before the end it wraps once to the other end.
     */
    private fun search(forward: Boolean, fromHit: Boolean) {
        val idx = index ?: return
        val query = searchInput.text.toString()
        if (query.isEmpty()) { searchState.text = ""; return }
        val token = searchToken.incrementAndGet()
        val startLine: Long
        val startColumn: Int
        if (fromHit && hitLine >= 0) {
            startLine = hitLine
            startColumn = if (forward) hitColumn + 1 else hitColumn
        } else {
            val top = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0).toLong()
            startLine = top; startColumn = 0
        }
        searchState.text = "Searching…"
        searchExecutor.execute {
            val cancelled = { closed || token != searchToken.get() }
            var found = try { idx.find(query, startLine, startColumn, forward, cancelled) } catch (_: Exception) { null }
            var wrapped = false
            if (found == null && !cancelled()) {
                val total = idx.lineCount
                if (total > 0) {
                    wrapped = true
                    found = try {
                        if (forward) idx.find(query, 0, 0, true, cancelled) else idx.find(query, total - 1, Int.MAX_VALUE / 2, false, cancelled)
                    } catch (_: Exception) { null }
                }
            }
            if (cancelled()) return@execute
            val result = found
            runOnUiThread {
                if (closed || token != searchToken.get()) return@runOnUiThread
                if (result == null) {
                    setHit(-1, 0, 0)
                    searchState.text = if (idx.complete) "No matches" else "None so far"
                } else {
                    setHit(result.first, result.second, query.length)
                    scrollToLine(result.first, offsetDp = 96)
                    val line = "%,d".format(result.first + 1)
                    searchState.text = (if (wrapped) "Wrapped · " else "") + "Line $line" + if (idx.complete) "" else " · partial"
                }
            }
        }
    }

    // ---- misc ----------------------------------------------------------------------------------------------------

    private fun details(): String {
        val idx = index ?: return "Encoding: $charsetLabel"
        return buildString {
            append("Encoding\n$charsetLabel\n\n")
            append("Lines\n${"%,d".format(idx.lineCount)}${if (idx.complete) "" else " so far (still reading)"}\n\n")
            append("Longest line\n${ViewerUtils.formatSize(idx.longestLineBytes)}")
            if (idx.longestLineBytes > MAX_LINE_CHARS) append("\n\nLines longer than $MAX_LINE_CHARS characters are shortened on screen; the file itself isn't changed.")
        }
    }

    override fun onPause() {
        index?.let { idx ->
            val first = layoutManager.findFirstVisibleItemPosition()
            if (first >= 0 && idx.lineCount > 0) ViewerStateStore.saveTextLine(this, uri, first.toLong())
        }
        super.onPause()
    }

    override fun onDestroy() {
        closed = true
        searchToken.incrementAndGet()
        handler.removeCallbacksAndMessages(null)
        searchExecutor.shutdownNow()
        pageExecutor.shutdownNow()
        // The indexing task notices `closed`, stops, and only then is the source closed (on its own thread).
        indexExecutor.execute { runCatching { source?.close() } }
        indexExecutor.shutdown()
        super.onDestroy()
    }
}
