package com.personalserver.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.personalserver.app.pdf.PdfBookmark
import com.personalserver.app.pdf.PdfBookmarks
import com.personalserver.app.pdf.PdfOutlineLogic

/**
 * The PDF viewer's contents and bookmarks window: the document's own chapter list on one tab, the reader's bookmarks on the other.
 *
 * The chapter list is a tree. Chapters that hold sections show an arrow that opens and closes them; the list starts closed except for
 * the chapters around the page being read, so a long book opens as a short, clean list. Picking an entry closes the window and jumps
 * there. Rows are recycled and only the open chapters are listed, so a book with thousands of entries opens as fast as a short one.
 *
 * Nothing here reads the file: the viewer hands over the chapter list and the bookmarks.
 */
class PdfNavigationDialog(
    private val activity: Activity,
    private val currentPage: Int,
    /** Empty when the file has no contents list. */
    private val outline: List<PdfOutlineEntry>,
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

    /** What a row shows at its left: nothing at all, a blank gap that keeps titles in line, or an arrow for a chapter. */
    private enum class Arrow { NONE, GAP, CLOSED, OPEN }

    private enum class Scroll { KEEP, TOP, CURRENT }

    private class Row(
        val title: String,
        val detail: String?,
        val page: String,
        val depth: Int,
        val current: Boolean,
        /** A chapter shown only because a match sits inside it. */
        val muted: Boolean,
        /** A chapter that holds sections. */
        val chapter: Boolean,
        val arrow: Arrow,
        val removable: Boolean,
        /** Gets the row's current position. */
        val onClick: (Int) -> Unit,
        /** Opens or closes the chapter; gets the row's current position. */
        val onArrow: ((Int) -> Unit)?,
        val onLongClick: (() -> Unit)?,
        val onRemove: (() -> Unit)?
    )

    private val p = UvPalette.from(activity)
    private val titles = outline.map { it.title }
    private val depths = outline.map { it.depth }
    private val pages = outline.map { it.pageIndex }
    private val chapters: Set<Int> = PdfOutlineLogic.withChildren(depths)
    private val here = PdfOutlineLogic.currentIndex(pages, currentPage)
    private val open: MutableSet<Int> = PdfOutlineLogic.initiallyOpen(depths, here).toMutableSet()

    private var showingBookmarks = false
    private var rows: List<Row> = emptyList()
    private lateinit var dialog: AlertDialog
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var searchRow: LinearLayout
    private lateinit var search: EditText
    private lateinit var foldButton: ImageView
    private lateinit var addButton: TextView
    private lateinit var tabContents: TextView
    private lateinit var tabBookmarks: TextView
    private val adapter = RowAdapter()

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    fun show(startOnBookmarks: Boolean = false) {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(12), dp(8), 0)
        }
        val tabs = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        tabContents = tab("Contents") { selectTab(false) }
        tabBookmarks = tab("Bookmarks") { selectTab(true) }
        tabs.addView(tabContents, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tabs.addView(tabBookmarks, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        column.addView(tabs, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), 0, dp(6), dp(10)) })

        search = EditText(activity).apply {
            hint = "Search"
            setSingleLine(true)
            textSize = 15f
            setTextColor(p.foreground)
            setHintTextColor(p.tertiary)
            background = ViewerUi.glass(activity, 14, ViewerUi.Glass.FIELD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { rebuild(Scroll.TOP) }
            })
        }
        foldButton = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER
            background = ViewerUi.ripple(activity, null, 20, p.ripple)
            setOnClickListener { foldAll() }
        }
        searchRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        searchRow.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(foldButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(2) })
        column.addView(searchRow, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(6), 0, dp(6), dp(6)) })

        addButton = ViewerUi.chip(activity, "Bookmark page ${currentPage + 1}") { addHere() }
        column.addView(addButton, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(6), 0, dp(6), dp(6)) })

        list = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@PdfNavigationDialog.adapter
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            // Opening a chapter slides its sections in; the arrow row itself is redrawn in place, not faded out and back in.
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        empty = TextView(activity).apply {
            textSize = 14f
            setTextColor(p.secondary)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
            visibility = View.GONE
        }
        // The list and its empty message share one fixed-size box, so switching tabs never changes the window's size.
        val metrics = activity.resources.displayMetrics
        val landscape = metrics.widthPixels > metrics.heightPixels
        val height = (metrics.heightPixels * (if (landscape) 0.42f else 0.5f)).toInt().coerceAtLeast(dp(160))
        val body = FrameLayout(activity)
        body.addView(list, FrameLayout.LayoutParams(-1, -1))
        body.addView(empty, FrameLayout.LayoutParams(-1, -1))
        column.addView(body, LinearLayout.LayoutParams(-1, height))

        dialog = AlertDialog.Builder(activity)
            .setView(column)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
        ViewerUi.tintButtons(dialog)
        // A file without a contents list opens on the bookmarks, where the reader can add one.
        selectTab(startOnBookmarks || (outline.isEmpty() && outlineProblem == null))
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
        searchRow.visibility = if (bookmarksTab || outline.isEmpty()) View.GONE else View.VISIBLE
        addButton.visibility = if (bookmarksTab) View.VISIBLE else View.GONE
        rebuild(Scroll.CURRENT)
    }

    private fun addHere() {
        bookmarks = callbacks.addBookmarkHere()
        rebuild(Scroll.CURRENT)
    }

    private fun searching(): Boolean = !showingBookmarks && search.text?.toString().orEmpty().isNotBlank()

    private fun rebuild(scroll: Scroll) {
        if (showingBookmarks) buildBookmarkRows() else buildContentRows()
        adapter.notifyDataSetChanged()
        updateFoldButton()
        if (rows.isEmpty()) {
            list.visibility = View.GONE
            empty.visibility = View.VISIBLE
            return
        }
        list.visibility = View.VISIBLE
        empty.visibility = View.GONE
        val manager = list.layoutManager as LinearLayoutManager
        when (scroll) {
            Scroll.KEEP -> {}
            Scroll.TOP -> manager.scrollToPositionWithOffset(0, 0)
            Scroll.CURRENT -> {
                val at = rows.indexOfFirst { it.current }
                manager.scrollToPositionWithOffset(if (at >= 0) at else 0, if (at >= 0) dp(40) else 0)
            }
        }
    }

    // ---- contents -------------------------------------------------------------------------------------------------

    private fun buildContentRows() {
        if (outline.isEmpty()) {
            rows = emptyList()
            empty.text = outlineProblem ?: "No contents"
            return
        }
        val query = search.text?.toString().orEmpty().trim()
        val hits = if (query.isEmpty()) emptySet() else PdfOutlineLogic.matching(titles, query).toSet()
        val shown = if (query.isEmpty()) PdfOutlineLogic.visibleIndices(depths, open) else PdfOutlineLogic.searchResults(titles, depths, query)
        rows = shown.map { i -> contentRow(i, query.isNotEmpty(), i !in hits && query.isNotEmpty()) }
        if (rows.isEmpty()) empty.text = "No results"
    }

    private fun contentRow(i: Int, searching: Boolean, muted: Boolean): Row {
        val e = outline[i]
        val isChapter = i in chapters
        val canFold = isChapter && !searching
        return Row(
            title = e.title,
            detail = null,
            page = if (e.pageIndex >= 0) (e.pageIndex + 1).toString() else "",
            depth = e.depth.coerceIn(0, MAX_DEPTH),
            current = i == here && !searching,
            muted = muted,
            chapter = isChapter,
            arrow = when {
                canFold -> if (i in open) Arrow.OPEN else Arrow.CLOSED
                chapters.isNotEmpty() -> Arrow.GAP
                else -> Arrow.NONE
            },
            removable = false,
            onClick = { at ->
                when {
                    e.pageIndex >= 0 -> { dialog.dismiss(); callbacks.goTo(e.pageIndex, e.yFraction) }
                    // A heading with no page of its own just opens and closes.
                    canFold -> toggle(i, at)
                }
            },
            onArrow = if (canFold) { at -> toggle(i, at) } else null,
            onLongClick = null,
            onRemove = null
        )
    }

    /** Opens or closes one chapter. Only its own sections come or go, so the rest of the list stays where it is. */
    private fun toggle(entry: Int, at: Int) {
        if (at < 0) return
        val before = rows.size
        if (!open.add(entry)) open.remove(entry)
        buildContentRows()
        val after = rows.size
        adapter.notifyItemChanged(at)
        if (after > before) adapter.notifyItemRangeInserted(at + 1, after - before)
        else if (after < before) adapter.notifyItemRangeRemoved(at + 1, before - after)
        updateFoldButton()
    }

    private fun foldAll() {
        if (open.isEmpty()) open.addAll(chapters) else open.clear()
        rebuild(if (open.isEmpty()) Scroll.TOP else Scroll.CURRENT)
    }

    private fun updateFoldButton() {
        val show = !showingBookmarks && chapters.isNotEmpty() && !searching()
        foldButton.visibility = if (show) View.VISIBLE else View.GONE
        val anyOpen = open.isNotEmpty()
        foldButton.setImageDrawable(ViewerUi.icon(activity, if (anyOpen) R.drawable.ic_unfold_less else R.drawable.ic_unfold_more, p.secondary))
        foldButton.contentDescription = if (anyOpen) "Close all chapters" else "Open all chapters"
    }

    // ---- bookmarks ------------------------------------------------------------------------------------------------

    private fun buildBookmarkRows() {
        val onThisPage = bookmarks.indexOfFirst { it.page == currentPage }
        rows = bookmarks.mapIndexed { i, b ->
            Row(
                title = b.title(),
                detail = PdfOutlineLogic.bookmarkDetail(b.label, b.page, titles.getOrNull(PdfOutlineLogic.currentIndex(pages, b.page))),
                page = "",
                depth = 0,
                current = i == onThisPage,
                muted = false,
                chapter = false,
                arrow = Arrow.NONE,
                removable = true,
                onClick = { dialog.dismiss(); callbacks.goTo(b.page, b.yFraction) },
                onArrow = null,
                onLongClick = { rename(b) },
                onRemove = { removeBookmark(b) }
            )
        }
        empty.text = "No bookmarks"
    }

    private fun removeBookmark(b: PdfBookmark) {
        bookmarks = PdfBookmarks.remove(bookmarks, b)
        callbacks.bookmarksChanged(bookmarks)
        rebuild(Scroll.KEEP)
    }

    private fun rename(b: PdfBookmark) {
        com.personalserver.app.fm.FmDialogs.prompt(
            activity, "Name this bookmark", b.label, "Page ${b.page + 1}", "Save", false, { null }
        ) { name ->
            bookmarks = PdfBookmarks.rename(bookmarks, b, name)
            callbacks.bookmarksChanged(bookmarks)
            rebuild(Scroll.KEEP)
        }
    }

    // ---- rows -----------------------------------------------------------------------------------------------------

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.Holder>() {
        inner class Holder(
            val line: LinearLayout,
            val arrow: ImageView,
            val title: TextView,
            val detail: TextView,
            val page: TextView,
            val remove: ImageView
        ) : RecyclerView.ViewHolder(line)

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
            val arrow = ImageView(activity).apply {
                setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_chevron_right, p.secondary))
                scaleType = ImageView.ScaleType.CENTER
                background = ViewerUi.ripple(activity, null, 20, p.ripple)
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(activity).apply { textSize = 15f; maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
            val detail = TextView(activity).apply {
                textSize = 12.5f
                setTextColor(p.secondary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            texts.addView(title, LinearLayout.LayoutParams(-1, -2))
            texts.addView(detail, LinearLayout.LayoutParams(-1, -2))
            val page = TextView(activity).apply { textSize = 13f; setTextColor(p.secondary); gravity = Gravity.END }
            val remove = ImageView(activity).apply {
                setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_close, p.secondary))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = ViewerUi.ripple(activity, null, 20, p.ripple)
                contentDescription = "Remove bookmark"
            }
            line.addView(arrow, LinearLayout.LayoutParams(dp(40), dp(40)))
            line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(page, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            line.addView(remove, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(4) })
            val holder = Holder(line, arrow, title, detail, page, remove)
            // The row is looked up when it is tapped: rows slide in and out above it, so a position kept from binding would be stale.
            line.setOnClickListener { val at = holder.bindingAdapterPosition; rows.getOrNull(at)?.onClick?.invoke(at) }
            line.setOnLongClickListener { rowAt(holder)?.onLongClick?.let { it(); true } ?: false }
            arrow.setOnClickListener { val at = holder.bindingAdapterPosition; rows.getOrNull(at)?.onArrow?.invoke(at) }
            remove.setOnClickListener { rowAt(holder)?.onRemove?.invoke() }
            return holder
        }

        private fun rowAt(holder: Holder): Row? = rows.getOrNull(holder.bindingAdapterPosition)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            holder.line.setPadding(dp((if (row.arrow == Arrow.NONE) 12 else 4) + INDENT_DP * row.depth), dp(4), dp(8), dp(4))
            holder.title.text = row.title
            holder.title.setTextColor(
                when {
                    row.current -> p.accent
                    row.muted -> p.secondary
                    else -> p.foreground
                }
            )
            holder.title.typeface = if (row.current || row.chapter) UvFont.medium else Typeface.DEFAULT
            holder.detail.text = row.detail.orEmpty()
            holder.detail.visibility = if (row.detail == null) View.GONE else View.VISIBLE
            holder.page.text = row.page
            holder.page.setTextColor(if (row.current) p.accent else p.secondary)
            holder.page.visibility = if (row.page.isEmpty()) View.GONE else View.VISIBLE
            holder.remove.visibility = if (row.removable) View.VISIBLE else View.GONE
            when (row.arrow) {
                Arrow.NONE -> holder.arrow.visibility = View.GONE
                Arrow.GAP -> { holder.arrow.visibility = View.INVISIBLE; holder.arrow.rotation = 0f }
                Arrow.CLOSED, Arrow.OPEN -> {
                    holder.arrow.visibility = View.VISIBLE
                    holder.arrow.rotation = if (row.arrow == Arrow.OPEN) 90f else 0f
                    holder.arrow.contentDescription = (if (row.arrow == Arrow.OPEN) "Close " else "Open ") + row.title
                }
            }
            holder.line.contentDescription = row.title + if (row.page.isNotEmpty()) ", page ${row.page}" else ""
        }
    }

    private companion object {
        /** How far each level of sections is moved in. */
        const val INDENT_DP = 14
        /** Levels deeper than this share one indent, so a very nested book still leaves room for the titles. */
        const val MAX_DEPTH = 6
    }
}
