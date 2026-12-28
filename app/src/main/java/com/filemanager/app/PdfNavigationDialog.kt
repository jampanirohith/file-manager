package com.filemanager.app

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.filemanager.app.pdf.PdfBookmark
import com.filemanager.app.pdf.PdfOutlineLogic

/**
 * The PDF viewer's "Contents and bookmarks" window: the document's own chapter list on one tab and the reader's bookmarks on the
 * other. Picking an entry closes the window and jumps there. Rows are recycled, so a book with thousands of chapters opens as fast as
 * a short one.
 *
 * Nothing here reads the file: the viewer hands over the chapter list (null while it is still being read) and the bookmarks.
 */
class PdfNavigationDialog(
    private val activity: Activity,
    private val pageCount: Int,
    private val currentPage: Int,
    /** Null while the chapter list is still being read; empty when the file has none. */
    private val outline: List<PdfOutlineEntry>?,
    /** Why the chapter list is missing, when it could not be read at all. */
    private val outlineProblem: String?,
    private var bookmarks: List<PdfBookmark>,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun goTo(page: Int, yFraction: Float)
        /** The reader added, renamed or removed a bookmark; [list] is the new full list to save. */
        fun bookmarksChanged(list: List<PdfBookmark>)
        /** The reader wants a bookmark at the page now shown; the viewer builds it (it knows the position) and returns the new list. */
        fun addBookmarkHere(): List<PdfBookmark>
    }

    private class Row(
        val title: String,
        val page: String,
        val depth: Int,
        val current: Boolean,
        val removable: Boolean,
        val onClick: () -> Unit,
        val onLongClick: (() -> Unit)?,
        val onRemove: (() -> Unit)?
    )

    private val p = UvPalette.from(activity)
    private var showingBookmarks = false
    private var rows: List<Row> = emptyList()
    private lateinit var dialog: AlertDialog
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var search: EditText
    private lateinit var addButton: TextView
    private lateinit var tabContents: TextView
    private lateinit var tabBookmarks: TextView
    private val adapter = RowAdapter()

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    fun show(startOnBookmarks: Boolean = false) {
        showingBookmarks = startOnBookmarks
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        val tabs = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        tabContents = tab("Contents") { selectTab(false) }
        tabBookmarks = tab("Bookmarks") { selectTab(true) }
        tabs.addView(tabContents, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tabs.addView(tabBookmarks, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        column.addView(tabs, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), dp(4), dp(6), dp(8)) })

        search = EditText(activity).apply {
            hint = "Search the contents"
            setSingleLine(true)
            textSize = 15f
            setTextColor(p.foreground)
            setHintTextColor(p.tertiary)
            background = ViewerUi.glass(activity, 14, ViewerUi.Glass.FIELD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { rebuild(scrollToCurrent = false) }
            })
        }
        column.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), 0, dp(6), dp(6)) })

        addButton = ViewerUi.chip(activity, "Bookmark page ${currentPage + 1}") { addHere() }
        column.addView(addButton, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(6), 0, dp(6), dp(6)) })

        list = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@PdfNavigationDialog.adapter
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        val height = (activity.resources.displayMetrics.heightPixels * 0.5f).toInt().coerceAtLeast(dp(220))
        column.addView(list, LinearLayout.LayoutParams(-1, height))

        empty = TextView(activity).apply {
            textSize = 14f
            setTextColor(p.secondary)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
            setPadding(dp(20), dp(28), dp(20), dp(28))
            visibility = View.GONE
        }
        column.addView(empty, LinearLayout.LayoutParams(-1, -2))

        dialog = AlertDialog.Builder(activity)
            .setTitle("Contents and bookmarks")
            .setView(column)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
        ViewerUi.tintButtons(dialog)
        selectTab(startOnBookmarks)
    }

    private fun tab(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = UvFont.medium
        setPadding(dp(14), dp(9), dp(14), dp(9))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun styleTab(view: TextView, selected: Boolean) {
        view.background = ViewerUi.ripple(activity, ViewerUi.pillBackground(activity, selected), 100, p.ripple)
        view.setTextColor(if (selected) p.onAccent else p.foreground)
        view.contentDescription = view.text.toString() + if (selected) ", selected" else ""
    }

    private fun selectTab(bookmarksTab: Boolean) {
        showingBookmarks = bookmarksTab
        styleTab(tabContents, !bookmarksTab)
        styleTab(tabBookmarks, bookmarksTab)
        search.visibility = if (bookmarksTab) View.GONE else View.VISIBLE
        addButton.visibility = if (bookmarksTab) View.VISIBLE else View.GONE
        rebuild(scrollToCurrent = true)
    }

    private fun addHere() {
        bookmarks = callbacks.addBookmarkHere()
        rebuild(scrollToCurrent = false)
    }

    private fun rebuild(scrollToCurrent: Boolean) {
        if (showingBookmarks) buildBookmarkRows() else buildContentRows()
        adapter.notifyDataSetChanged()
        if (rows.isEmpty()) {
            list.visibility = View.GONE
            empty.visibility = View.VISIBLE
        } else {
            list.visibility = View.VISIBLE
            empty.visibility = View.GONE
            if (scrollToCurrent) {
                val at = rows.indexOfFirst { it.current }
                if (at >= 0) (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(at, dp(40))
            }
        }
    }

    private fun buildContentRows() {
        val entries = outline
        if (entries == null) {
            rows = emptyList()
            empty.text = "Reading the contents…"
            return
        }
        if (entries.isEmpty()) {
            rows = emptyList()
            empty.text = outlineProblem ?: "This PDF has no contents list.\n\nYou can still add bookmarks of your own on the Bookmarks tab."
            return
        }
        val here = PdfOutlineLogic.currentIndex(entries.map { it.pageIndex }, currentPage)
        val query = search.text?.toString().orEmpty()
        val shown = PdfOutlineLogic.matching(entries.map { it.title }, query)
        rows = shown.map { i ->
            val e = entries[i]
            Row(
                title = e.title,
                page = if (e.pageIndex >= 0) (e.pageIndex + 1).toString() else "",
                depth = e.depth.coerceAtMost(6),
                current = i == here && query.isBlank(),
                removable = false,
                onClick = { if (e.pageIndex >= 0) { dialog.dismiss(); callbacks.goTo(e.pageIndex, e.yFraction) } },
                onLongClick = null,
                onRemove = null
            )
        }
        if (rows.isEmpty()) empty.text = "No chapter matches \"${query.trim()}\"."
    }

    private fun buildBookmarkRows() {
        val here = bookmarks.indexOfFirst { it.page == currentPage }
        rows = bookmarks.mapIndexed { i, b ->
            Row(
                title = b.title(),
                page = (b.page + 1).toString(),
                depth = 0,
                current = i == here,
                removable = true,
                onClick = { dialog.dismiss(); callbacks.goTo(b.page, b.yFraction) },
                onLongClick = { rename(b) },
                onRemove = { removeBookmark(b) }
            )
        }
        empty.text = "No bookmarks yet.\n\nTap \"Bookmark page ${currentPage + 1}\" above to mark where you are. Press and hold a bookmark to rename it."
    }

    private fun removeBookmark(b: PdfBookmark) {
        bookmarks = com.filemanager.app.pdf.PdfBookmarks.remove(bookmarks, b)
        callbacks.bookmarksChanged(bookmarks)
        rebuild(scrollToCurrent = false)
    }

    private fun rename(b: PdfBookmark) {
        com.filemanager.app.fm.FmDialogs.prompt(
            activity, "Name this bookmark", b.label, "Page ${b.page + 1}", "Save", false, { null }
        ) { name ->
            bookmarks = com.filemanager.app.pdf.PdfBookmarks.rename(bookmarks, b, name)
            callbacks.bookmarksChanged(bookmarks)
            rebuild(scrollToCurrent = false)
        }
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.Holder>() {
        inner class Holder(val line: LinearLayout, val title: TextView, val page: TextView, val remove: ImageView) : RecyclerView.ViewHolder(line)

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                background = ViewerUi.ripple(activity, null, 14, p.ripple)
                isClickable = true
                isFocusable = true
            }
            val title = TextView(activity).apply { textSize = 15f; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }
            val page = TextView(activity).apply { textSize = 13f; setTextColor(p.secondary); gravity = Gravity.END }
            val remove = ImageView(activity).apply {
                setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_close, p.secondary))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = ViewerUi.ripple(activity, null, 20, p.ripple)
                contentDescription = "Remove bookmark"
            }
            line.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(page, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            line.addView(remove, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
            return Holder(line, title, page, remove)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            holder.line.setPadding(dp(14 + 16 * row.depth), dp(6), dp(8), dp(6))
            holder.title.text = row.title
            holder.title.setTextColor(if (row.current) p.accent else p.foreground)
            holder.title.typeface = if (row.current) UvFont.medium else android.graphics.Typeface.DEFAULT
            holder.page.text = row.page
            holder.page.setTextColor(if (row.current) p.accent else p.secondary)
            holder.remove.visibility = if (row.removable) View.VISIBLE else View.GONE
            holder.remove.setOnClickListener { row.onRemove?.invoke() }
            holder.line.setOnClickListener { row.onClick() }
            holder.line.setOnLongClickListener { row.onLongClick?.let { it(); true } ?: false }
            holder.line.contentDescription = row.title + if (row.page.isNotEmpty()) ", page ${row.page}" else ""
        }
    }
}
