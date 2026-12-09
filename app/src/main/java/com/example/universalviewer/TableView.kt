package com.example.universalviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max
import kotlin.math.min

/**
 * Virtualised table used for CSV/TSV and spreadsheet sheets: only the rows on screen exist as views, the
 * header stays pinned while rows scroll, and the whole table scrolls sideways as one. Tap a cell to copy it,
 * long-press a row to copy the row (tab separated).
 */
class TableView(context: Context) : HorizontalScrollView(context) {

    private val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val list = RecyclerView(context)
    private val inner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var rows: List<List<String>> = emptyList()
    private var widths = IntArray(0)
    private var matches = IntArray(0)
    private var matchIndex = -1
    private var highlightedRow = -1
    private var headerRow: List<String>? = null
    private var textSp = 14f
    private var rawData: List<List<String>> = emptyList()
    private var rawHeader = false

    init {
        isFillViewport = false
        setBackgroundColor(ViewerUtils.BACKGROUND)
        list.layoutManager = LinearLayoutManager(context)
        list.overScrollMode = OVER_SCROLL_NEVER
        list.adapter = RowAdapter()
        inner.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        inner.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 0, 1f))
        addView(inner, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun dp(v: Int) = ViewerUtils.dp(context, v)

    /** [firstRowIsHeader] pins row 0 as a header; all other rows are data. */
    fun setData(data: List<List<String>>, firstRowIsHeader: Boolean) {
        rawData = data
        rawHeader = firstRowIsHeader
        headerRow = if (firstRowIsHeader && data.isNotEmpty()) data[0] else null
        rows = if (firstRowIsHeader && data.isNotEmpty()) data.subList(1, data.size) else data
        val columns = data.maxOfOrNull { it.size } ?: 0
        widths = IntArray(columns) { dp(72) }
        val charPx = 7.5f * (textSp / 14f) * context.resources.displayMetrics.density
        val sample = (if (headerRow != null) listOf(headerRow!!) else emptyList()) + rows.take(300)
        for (r in sample) for (c in r.indices) {
            val want = (r[c].take(48).length * charPx).toInt() + dp(28)
            widths[c] = max(widths[c], min(want, dp(260)))
        }
        header.removeAllViews()
        headerRow?.let { h ->
            for (c in 0 until columns) header.addView(cell(h.getOrElse(c) { "" }, c, true, false))
            header.visibility = View.VISIBLE
        } ?: run { header.visibility = View.GONE }
        matches = IntArray(0)
        matchIndex = -1
        highlightedRow = -1
        list.adapter?.notifyDataSetChanged()
    }

    val rowCount: Int get() = rows.size

    val textSizeSp: Float get() = textSp

    /** Resizes the table text (pinch / dock buttons). Column widths follow; the position is kept by the list. */
    fun setTextSizeSp(sp: Float) {
        val next = sp.coerceIn(9f, 30f)
        if (Math.abs(next - textSp) < 0.01f || rawData.isEmpty()) { textSp = next; return }
        textSp = next
        val firstVisible = (list.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
        val matchSnapshot = matches
        val index = matchIndex
        val highlighted = highlightedRow
        setData(rawData, rawHeader)
        matches = matchSnapshot; matchIndex = index; highlightedRow = highlighted
        scrollToRow(firstVisible)
    }

    private fun cell(text: String, column: Int, isHeader: Boolean, highlighted: Boolean): TextView = TextView(context).apply {
        this.text = text
        textSize = textSp
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(ViewerUtils.FOREGROUND)
        setBackgroundColor(
            when {
                highlighted -> UvTheme.palette.tableHit
                isHeader -> UvTheme.palette.tableHeader
                else -> ViewerUtils.BACKGROUND
            }
        )
        if (isHeader) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        layoutParams = LinearLayout.LayoutParams(widths.getOrElse(column) { dp(72) }, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, 0, 1, 1)
        }
        if (!isHeader) setOnClickListener { copy("Cell", text) }
    }

    private fun copy(label: String, value: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    // ---- search -----------------------------------------------------------------------------------------

    /** Rows with a cell containing [query]; returns how many. The first match is shown. */
    fun search(query: String): Int {
        val found = ArrayList<Int>()
        if (query.isNotBlank()) {
            for ((i, r) in rows.withIndex()) {
                if (r.any { it.contains(query, ignoreCase = true) }) {
                    found.add(i)
                    if (found.size >= 50_000) break
                }
            }
        }
        matches = found.toIntArray()
        matchIndex = if (matches.isEmpty()) -1 else 0
        showMatch()
        return matches.size
    }

    fun step(forward: Boolean): Int {
        if (matches.isEmpty()) return -1
        matchIndex = (matchIndex + if (forward) 1 else matches.size - 1) % matches.size
        showMatch()
        return matchIndex
    }

    private fun showMatch() {
        val old = highlightedRow
        highlightedRow = if (matchIndex >= 0) matches[matchIndex] else -1
        if (old >= 0) list.adapter?.notifyItemChanged(old)
        if (highlightedRow >= 0) {
            list.adapter?.notifyItemChanged(highlightedRow)
            (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(highlightedRow, dp(48))
        }
    }

    /** Scrolls so that data row [index] (0-based, header excluded) is near the top. */
    fun scrollToRow(index: Int) {
        if (rows.isEmpty()) return
        val target = index.coerceIn(0, rows.size - 1)
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target, 0)
    }

    // ---- adapter ----------------------------------------------------------------------------------------

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.Holder>() {
        inner class Holder(val row: LinearLayout) : RecyclerView.ViewHolder(row)

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            return Holder(row)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val data = rows[position]
            holder.row.removeAllViews()
            val highlighted = position == highlightedRow
            for (c in widths.indices) holder.row.addView(cell(data.getOrElse(c) { "" }, c, false, highlighted))
            holder.row.setOnLongClickListener {
                copy("Row", data.joinToString("\t"))
                true
            }
        }
    }
}
