package com.personalserver.app.fm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.personalserver.app.R
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.HeadedRows
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.ViewMode

/**
 * One row of a list: the item and the second line under its name ("3 items | 16 December").
 * [storageKind] is set for the rows of the storage list (a storage, not a folder); [disabled] greys out a storage that cannot be chosen
 * as a destination; [unavailable] marks a file of a saved view whose contents are not on this phone.
 */
class Entry(
    val item: StorageItem, var subtitle: String,
    val storageKind: com.personalserver.app.storage.LocationKind? = null,
    val disabled: Boolean = false,
    val unavailable: Boolean = false,
    /** Set for a card of the Gallery's Albums (or a row of the Music folders): the folder, its cover and how many files it holds; null for a file or a folder. */
    val album: com.personalserver.app.storage.Album? = null,
    /** What the row is called when that is not the file name (a song is shown without its extension). */
    val title: String? = null
) {
    /** Made once, when the entry is: it is asked for on every bind, every selection check and every thumbnail request. */
    val key: String = item.storageId + "|" + item.itemId
}

/** What the adapter needs to know from the screen that owns it. */
interface BrowseCallbacks {
    fun onClick(entry: Entry)
    fun onLongClick(entry: Entry)
    fun isSelecting(): Boolean
    fun isSelected(entry: Entry): Boolean
    /** True when a row cannot be chosen right now (a file while a destination folder is being picked). */
    fun isDimmed(entry: Entry): Boolean
    fun viewMode(): ViewMode
    /** True when pictures and videos are shown as an edge-to-edge grid of thumbnails without names (the Gallery). */
    fun mediaGrid(): Boolean
    /** True while the folders of Music are shown: each one is a row with a shuffle button of its own. */
    fun albumRows(): Boolean
    /** The shuffle button of a Music folder row. */
    fun onShuffle(entry: Entry)
    /** The heading that starts at each of [entries] (null for none), or null when the list is not grouped. Used for the dates of the Gallery. */
    fun headings(entries: List<Entry>): List<String?>?
    /** True for the song of Music that plays now: its name is drawn in the accent colour with a note at the end of the row. */
    fun isNowPlaying(entry: Entry): Boolean
}

/** Square view whose height follows its width, for grid thumbnails. */
class SquareFrame(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)
}

class BrowseAdapter(
    private val context: Context,
    private val services: AppServices,
    private val callbacks: BrowseCallbacks
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var entries: List<Entry> = emptyList()
    private val p = UvPalette.from(context)

    /** The heading that starts at each entry (null: none) while the list is grouped by day; null when it is not. */
    private var headings: List<String?>? = null
    /** Which row holds which entry or heading while the list is grouped; null when it is not. */
    private var grouped: HeadedRows? = null

    fun submit(list: List<Entry>) {
        val heads = callbacks.headings(list)?.takeIf { h -> h.any { it != null } }
        val same = entries.size == list.size && headings == heads && entries.indices.all { i -> same(entries[i], list[i]) }
        entries = list
        headings = heads
        // Home, resume and a finished sync all reload the folder: when nothing in it changed the rows are left alone (no flicker, no rebinding).
        if (same) return
        grouped = heads?.let { HeadedRows(list.size, it) }
        notifyDataSetChanged()
    }

    private fun same(a: Entry, b: Entry) =
        a.item == b.item && a.subtitle == b.subtitle && a.disabled == b.disabled && a.unavailable == b.unavailable && a.storageKind == b.storageKind && a.album?.cover == b.album?.cover && a.album?.count == b.album?.count && a.title == b.title

    /** Rows whose second line was filled in after the list was shown (the number of items in a folder). */
    fun entriesChanged(changed: Collection<Entry>) {
        val set = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Entry, Boolean>())
        set.addAll(changed)
        for (i in entries.indices) if (entries[i] in set) notifyItemChanged(grouped?.rowOf(i) ?: i)
    }

    /** True for a day heading (only while the Gallery grid is grouped by day). */
    fun isHeader(position: Int): Boolean = grouped?.isHeading(position) == true
    private fun entryIndex(position: Int): Int = grouped?.entryAt(position) ?: position
    /** The entry shown at [position]; null for a heading or past the end. */
    fun entryAt(position: Int): Entry? = entryIndex(position).let { if (it >= 0) entries.getOrNull(it) else null }
    override fun getItemCount() = grouped?.count ?: entries.size
    override fun getItemViewType(position: Int) = when {
        isHeader(position) -> VIEW_HEADER
        entryAt(position)?.album != null -> if (callbacks.albumRows()) VIEW_FOLDER else VIEW_ALBUM
        callbacks.mediaGrid() -> VIEW_MEDIA
        callbacks.viewMode() == ViewMode.GRID -> VIEW_GRID
        else -> VIEW_LIST
    }

    private fun dp(v: Int) = ViewerUtils.dp(context, v)

    /** Rounded corners of a picture in the list and in the grid; one object each, shared by every row. */
    private fun rounded(radiusDp: Int): ViewOutlineProvider {
        val radius = dp(radiusDp).toFloat()
        return object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
        }
    }
    private val chevronColor = context.getColor(R.color.uv_chevron)
    private val outlineList = rounded(8)
    private val outlineGrid = rounded(12)

    // ---- Icons shared by every row ----------------------------------------------------------------------------
    // A row used to make its icon again each time it was bound (a page with three paints and two paths, a tinted vector for the arrow, a
    // ring), several hundred allocations while a list scrolls. The icons never change after they are made, so each kind is made once and
    // every row that shows it uses the same one (an ImageView only ever sets the same bounds on them). Main thread only.
    private val pageIcons = HashMap<IconSpec, Drawable>()
    private val folderIcons = HashMap<FolderIcon.Badge, Drawable>()
    private val tintedIcons = HashMap<Long, Drawable>()
    private val rings = HashMap<Int, Drawable>()
    private var iconDensity = 0f

    private fun pageIcon(name: String): Drawable {
        val spec = FileIcons.specFor(name)
        return pageIcons.getOrPut(spec) { FileIcons.page(context, spec) }
    }

    private fun folderIcon(name: String): Drawable = folderIcons.getOrPut(FileIcons.badgeFor(name)) { FolderIcon(context, FileIcons.badgeFor(name)) }

    private fun tinted(res: Int, color: Int): Drawable? {
        val key = (res.toLong() shl 32) or (color.toLong() and 0xFFFFFFFFL)
        tintedIcons[key]?.let { return it }
        return ViewerUi.icon(context, res, color)?.also { tintedIcons[key] = it }
    }

    private fun ringIcon(color: Int): Drawable = rings.getOrPut(color) { ring(color) }

    /** The window was drawn at another size (Display size in Settings): the icons are made again at the new one. */
    private fun checkIconDensity() {
        val density = context.resources.displayMetrics.density
        if (density == iconDensity) return
        iconDensity = density
        pageIcons.clear(); folderIcons.clear(); tintedIcons.clear(); rings.clear()
    }

    // ---- Holders ------------------------------------------------------------------------------------

    private class Holder(
        val root: View, val icon: ImageView, val name: TextView, val sub: TextView?, val trailing: ImageView, var boundKey: String? = null,
        val badge: ImageView? = null, val tile: View? = null, val duration: TextView? = null,
        /** The small "saved on this phone" mark on the icon or picture of a file that was saved offline. */
        val offline: ImageView? = null
    ) : RecyclerView.ViewHolder(root) {
        var lastSelected = false; var entry: Entry? = null
        /** Whether the row is drawn as the song that plays, and the typeface its name had before that (put back when the song changes). */
        var live = false; val nameFace: android.graphics.Typeface? = name.typeface
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = when (viewType) {
        VIEW_GRID -> createGrid()
        VIEW_MEDIA -> createMedia()
        VIEW_ALBUM -> createAlbum()
        VIEW_FOLDER -> createFolderRow()
        VIEW_HEADER -> createHeader()
        else -> createList()
    }

    private class HeaderHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    /** The day above a group of pictures in the Gallery: Today, Yesterday, a weekday or a date. */
    private fun createHeader(): RecyclerView.ViewHolder {
        val text = TextView(context).apply {
            textSize = 15f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = com.personalserver.app.UvFont.medium
            setPadding(dp(12), dp(18), dp(12), dp(8))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }
        return HeaderHolder(text)
    }

    /** A Music folder: an orange music tile, the folder name over how many songs it holds, and a shuffle button that plays the folder in random order. */
    private fun createFolderRow(): Holder {
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(ViewerUi.icon(context, R.drawable.ic_cat_audio, 0xFFFFFFFF.toInt()))
        }
        val tile = FrameLayout(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(context.getColor(R.color.uv_cat_audio)) }
            addView(icon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        val name = TextView(context).apply { textSize = 15.5f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val sub = TextView(context).apply { textSize = 12.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(name, LinearLayout.LayoutParams(-1, -2))
            addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        }
        val shuffle = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setImageDrawable(ViewerUi.icon(context, R.drawable.ic_shuffle, p.secondary))
            background = ViewerUi.ripple(context, null, 22, p.ripple)
            isClickable = true; isFocusable = true
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(6), dp(6), dp(6))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            background = ViewerUi.ripple(context, null, 0, p.ripple)
            isClickable = true; isFocusable = true
            addView(tile, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            addView(shuffle, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4) })
        }
        return wire(Holder(row, icon, name, sub, shuffle), shuffle = true)
    }

    /**
     * Click handlers are set once, when a row view is made, and read the entry the row shows at that moment: binding a row no longer
     * allocates four listeners and sets them again, which is what a list does a hundred times a second while it is flung.
     */
    private fun wire(h: Holder, shuffle: Boolean = false): Holder {
        h.root.setOnClickListener { h.entry?.let { callbacks.onClick(it) } }
        h.root.setOnLongClickListener { h.entry?.let { callbacks.onLongClick(it) }; true }
        h.tile?.setOnClickListener { h.entry?.let { callbacks.onClick(it) } }
        h.tile?.setOnLongClickListener { h.entry?.let { callbacks.onLongClick(it) }; true }
        if (shuffle) h.trailing.setOnClickListener { h.entry?.let { callbacks.onShuffle(it) } }
        return h
    }

    private fun bindFolderRow(h: Holder, entry: Entry) {
        h.entry = entry
        h.boundKey = entry.key
        h.name.text = entry.item.name
        h.sub?.text = entry.subtitle
        h.root.alpha = 1f
        h.root.contentDescription = "${entry.item.name}, ${entry.subtitle}"
        h.trailing.contentDescription = "Shuffle ${entry.item.name}"
    }

    /** A Gallery album: a rounded square cover picture, the folder name under it and how many pictures it holds. */
    private fun createAlbum(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val radius = dp(18).toFloat()
        val cover = SquareFrame(context).apply {
            background = GradientDrawable().apply { cornerRadius = radius; setColor(p.surfaceRaised) }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
            }
            clipToOutline = true
            addView(icon, FrameLayout.LayoutParams(-1, -1))
        }
        // A card that stands for a folder with folders inside (a group) wears a small "albums" mark in its corner.
        val groupMark = ImageView(context).apply {
            setImageDrawable(ViewerUi.icon(context, R.drawable.ic_albums, 0xFFFFFFFF.toInt()))
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        cover.addView(groupMark, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        val name = TextView(context).apply {
            textSize = 14.5f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = com.personalserver.app.UvFont.medium
        }
        val count = TextView(context).apply { textSize = 12.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(8))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            addView(cover, LinearLayout.LayoutParams(-1, -2))
            addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); marginStart = dp(2) })
            addView(count, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1); marginStart = dp(2) })
        }
        return wire(Holder(cell, icon, name, count, ImageView(context), badge = groupMark))
    }

    /**
     * The mark that says a file or folder of another device or of Drive is kept on this phone, drawn the way Google Drive does it: a green
     * circle with a check in the corner of its icon. A folder that has only some of its files kept gets the same circle as an outline.
     * Things that are not kept (the ordinary case, including everything on this phone) get no mark, so the marked ones stand out.
     */
    private fun offlineMark(sizeDp: Int): ImageView = ImageView(context).apply {
        val pad = dp(2)
        setPadding(pad, pad, pad, pad)
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.BOTTOM or Gravity.END)
    }

    private fun showOfflineMark(mark: ImageView, state: com.personalserver.app.storage.OfflineState) {
        val whole = state == com.personalserver.app.storage.OfflineState.PINNED
        if (!whole && state != com.personalserver.app.storage.OfflineState.PARTIAL) { mark.visibility = View.GONE; return }
        mark.setImageDrawable(tinted(R.drawable.ic_check, if (whole) android.graphics.Color.WHITE else OFFLINE_GREEN))
        mark.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (whole) { setColor(OFFLINE_GREEN); setStroke(dp(1), p.background) } else { setColor(p.background); setStroke(dp(2), OFFLINE_GREEN) }
        }
        mark.contentDescription = if (whole) "Available offline" else "Partly available offline"
        mark.visibility = View.VISIBLE
    }

    /** A square, edge-to-edge picture with a small play mark on videos and the selection circle in the corner. */
    private fun createMedia(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val badge = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val trailing = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        // The length of a video, white on the picture ("00:19"), as in the system galleries; the shadow keeps it readable on a bright frame.
        val duration = TextView(context).apply {
            textSize = 11.5f; setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; includeFontPadding = false
            typeface = com.personalserver.app.UvFont.medium
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0xCC000000.toInt())
            visibility = View.GONE
        }
        val tile = SquareFrame(context).apply {
            background = ColorDrawable(p.surfaceRaised)
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            addView(icon, FrameLayout.LayoutParams(-1, -1))
            addView(badge, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(5), 0, 0, dp(5)) })
            addView(duration, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(6), 0, 0, dp(6)) })
            addView(trailing, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(5), dp(5), 0) })
        }
        val offlineOnTile = offlineMark(20).also { m -> tile.addView(m, (m.layoutParams as FrameLayout.LayoutParams).apply { setMargins(0, 0, dp(5), dp(5)) }) }
        val frame = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            addView(tile, FrameLayout.LayoutParams(-1, -2))
        }
        return wire(Holder(frame, icon, TextView(context), null, trailing, badge = badge, tile = tile, duration = duration, offline = offlineOnTile))
    }

    private fun createList(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val iconBox = FrameLayout(context).apply { addView(icon, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)) }
        val offlineInRow = offlineMark(18).also { m -> iconBox.addView(m, (m.layoutParams as FrameLayout.LayoutParams).apply { setMargins(0, 0, -dp(3), -dp(2)) }) }
        val name = TextView(context).apply {
            textSize = 15.5f; setTextColor(p.foreground); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val sub = TextView(context).apply {
            textSize = 12.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(name, LinearLayout.LayoutParams(-1, -2))
            addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        }
        val trailing = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(6), dp(14), dp(6))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            background = ViewerUi.ripple(context, null, 0, p.ripple)
            isClickable = true; isFocusable = true
            addView(iconBox, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            addView(trailing, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(8) })
        }
        return wire(Holder(row, icon, name, sub, trailing, offline = offlineInRow))
    }

    private fun createGrid(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val thumb = SquareFrame(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(p.surfaceRaised) }
            addView(icon, FrameLayout.LayoutParams(-1, -1).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })
        }
        val trailing = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        thumb.addView(trailing, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(5), dp(5), 0) })
        val offlineInGrid = offlineMark(20).also { m -> thumb.addView(m, (m.layoutParams as FrameLayout.LayoutParams).apply { setMargins(0, 0, dp(6), dp(6)) }) }
        val name = TextView(context).apply {
            textSize = 12f; setTextColor(p.foreground); maxLines = 2; gravity = Gravity.CENTER_HORIZONTAL
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(6))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            addView(thumb, LinearLayout.LayoutParams(-1, -2))
            addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        return wire(Holder(cell, icon, name, null, trailing, offline = offlineInGrid))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is HeaderHolder) { holder.text.text = grouped?.headingAt(position).orEmpty(); return }
        val h = holder as Holder
        val entry = entryAt(position) ?: return
        if (entry.album != null) { if (h.itemViewType == VIEW_FOLDER) bindFolderRow(h, entry) else bindAlbum(h, entry, entry.album); return }
        val item = entry.item
        val media = callbacks.mediaGrid()
        val grid = media || callbacks.viewMode() == ViewMode.GRID
        checkIconDensity()
        h.entry = entry
        h.boundKey = entry.key
        val name = entry.title ?: item.name
        h.name.text = name
        h.sub?.text = entry.subtitle
        h.root.alpha = when { callbacks.isDimmed(entry) || entry.disabled -> 0.35f; entry.unavailable -> 0.5f; item.isHidden -> 0.55f; else -> 1f }

        val selecting = callbacks.isSelecting()
        val selected = selecting && callbacks.isSelected(entry)
        if (!grid && h.tile == null && selected != h.lastSelected) {
            // A new ripple only when the row really changes between selected and not (rebinding a row must not allocate or restart its ripple).
            h.lastSelected = selected
            h.root.background = if (selected) ViewerUi.ripple(context, ColorDrawable((p.accent and 0x00FFFFFF) or 0x24000000), 0, p.ripple) else ViewerUi.ripple(context, null, 0, p.ripple)
        }
        // The song that plays (Music): name in the accent colour and a note at the end of the row.
        val live = h.tile == null && !item.isDirectory && callbacks.isNowPlaying(entry)
        if (live != h.live) {
            h.live = live
            h.name.setTextColor(if (live) p.accent else p.foreground)
            h.name.typeface = if (live) com.personalserver.app.UvFont.medium else h.nameFace
        }
        h.root.contentDescription = when { selected -> "$name, selected"; live -> "$name, playing"; else -> name }
        bindTrailing(h, item, selecting, selected, grid, live)
        h.offline?.let { showOfflineMark(it, item.offlineState) }
        bindIcon(h, entry, grid)
        if (h.tile != null) h.icon.alpha = if (selected) 0.55f else 1f
    }

    private fun bindAlbum(h: Holder, entry: Entry, album: com.personalserver.app.storage.Album) {
        h.entry = entry
        h.boundKey = entry.key
        h.name.text = album.name
        h.sub?.text = entry.subtitle
        h.root.alpha = 1f
        h.root.contentDescription = "${album.name}, ${entry.subtitle}"
        h.icon.setImageDrawable(null)
        h.badge?.visibility = if (album.isGroup) View.VISIBLE else View.GONE
        val px = dp(144)
        val key = entry.key
        val apply: (Thumb) -> Unit = { t -> if (h.boundKey == key && t.bitmap != null) h.icon.setImageBitmap(t.bitmap) }
        services.thumbs.peek(album.cover, px)?.let { apply(it); return }
        services.thumbs.load(album.cover, px, { h.boundKey == key }, apply)
    }

    private fun bindTrailing(h: Holder, item: StorageItem, selecting: Boolean, selected: Boolean, grid: Boolean, live: Boolean = false) {
        h.badge?.let { b ->
            val video = !item.isDirectory && com.personalserver.app.FileClassifier.byName(item.name) == com.personalserver.app.FileType.VIDEO
            val length = if (video && item.durationMs > 0) com.personalserver.app.storage.DurationText.format(item.durationMs) else null
            // A video with a known length shows it; one without keeps the small play mark.
            h.duration?.let { d -> d.visibility = if (length != null) View.VISIBLE else View.GONE; d.text = length.orEmpty() }
            b.visibility = if (video && length == null) View.VISIBLE else View.GONE
            if (video) b.setImageDrawable(tinted(R.drawable.ic_play, 0xFFFFFFFF.toInt()))
        }
        when {
            selecting -> {
                h.trailing.visibility = View.VISIBLE
                h.trailing.setImageDrawable(if (selected) tinted(R.drawable.ic_check_circle, p.accent) else ringIcon(if (h.tile != null) 0xFFFFFFFF.toInt() else p.tertiary))
            }
            item.isDirectory && !grid -> {
                h.trailing.visibility = View.VISIBLE
                h.trailing.setImageDrawable(tinted(R.drawable.ic_chevron_right, chevronColor))
            }
            live && !grid -> {
                h.trailing.visibility = View.VISIBLE
                h.trailing.setImageDrawable(tinted(R.drawable.ic_music, p.accent))
            }
            else -> h.trailing.visibility = if (grid) View.GONE else View.INVISIBLE
        }
    }

    private fun ring(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x00000000); setStroke(dp(2), color); setSize(dp(22), dp(22)) }

    private fun bindIcon(h: Holder, entry: Entry, grid: Boolean) {
        val item = entry.item
        val media = h.tile != null
        h.icon.clipToOutline = false
        h.icon.background = null
        h.icon.setPadding(0, 0, 0, 0)
        h.icon.scaleType = if (media) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        (h.icon.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val m = if (grid && !media) dp(12) else 0
            if (lp.leftMargin != m) { lp.setMargins(m, m, m, m); h.icon.layoutParams = lp }
        }
        val kind = entry.storageKind
        if (kind != null) {
            // A storage of the storage list: its own symbol on a round, raised disc.
            h.icon.setImageDrawable(tinted(storageIcon(kind), p.accent))
            h.icon.setPadding(dp(10), dp(10), dp(10), dp(10))
            h.icon.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(p.surfaceRaised) }
            return
        }
        h.icon.setImageDrawable(when {
            media -> null
            item.isDirectory -> folderIcon(item.name)
            else -> pageIcon(item.name)
        })
        if (!services.thumbs.wantsThumb(item)) {
            if (media) h.icon.setImageDrawable(pageIcon(item.name).also { h.icon.scaleType = ImageView.ScaleType.CENTER_INSIDE })
            return
        }
        val px = dp(if (media) 112 else if (grid) 144 else 88)
        val key = entry.key
        val apply: (Thumb) -> Unit = { t ->
            if (h.boundKey == key && t.bitmap != null) {
                val isApk = t.appLabel != null || item.name.endsWith(".apk", true)
                h.icon.setImageBitmap(t.bitmap)
                h.icon.scaleType = if (isApk) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                if (!media) {
                    // A list or grid picture is a rounded, edge-to-edge square; in the media grid the tile itself is the square.
                    (h.icon.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> if (grid && lp.leftMargin != 0) { lp.setMargins(0, 0, 0, 0); h.icon.layoutParams = lp } }
                    h.icon.outlineProvider = if (grid) outlineGrid else outlineList
                    h.icon.clipToOutline = true
                }
                if (t.appLabel != null && h.sub != null) {
                    entry.subtitle = listOfNotNull(t.appLabel, PathUtil.formatSize(item.size).ifEmpty { null }, t.appVersion?.let { "Version: $it" }).joinToString(" | ")
                    h.sub.text = entry.subtitle
                }
            }
        }
        services.thumbs.peek(item, px)?.let { apply(it); return }
        services.thumbs.load(item, px, { h.boundKey == key }, apply)
    }

    private fun storageIcon(kind: com.personalserver.app.storage.LocationKind) = when (kind) {
        com.personalserver.app.storage.LocationKind.PHONE -> R.drawable.ic_phone
        com.personalserver.app.storage.LocationKind.REMOVABLE -> R.drawable.ic_sd_card
        com.personalserver.app.storage.LocationKind.COMMON -> R.drawable.ic_common
        com.personalserver.app.storage.LocationKind.DRIVE -> R.drawable.ic_cloud
        com.personalserver.app.storage.LocationKind.DEVICE -> R.drawable.ic_devices
        com.personalserver.app.storage.LocationKind.VAULT -> R.drawable.ic_lock
    }

    companion object {
        /** Google Drive's green for "available offline" (kept the same in the dark and light themes, where it reads on both). */
        private val OFFLINE_GREEN = 0xFF34A853.toInt()
        const val VIEW_LIST = 0
        const val VIEW_GRID = 1
        const val VIEW_MEDIA = 2
        const val VIEW_ALBUM = 3
        const val VIEW_FOLDER = 4
        const val VIEW_HEADER = 5
    }
}

/** The thin grey line under each row of the list, from the text edge to the right margin; none after the last row. */
class RowDividers(context: Context, private val listMode: () -> Boolean) : RecyclerView.ItemDecoration() {
    private val paint = Paint().apply { color = context.getColor(R.color.uv_divider); strokeWidth = 1f }
    private val left = ViewerUtils.dp(context, 70).toFloat()
    private val right = ViewerUtils.dp(context, 14).toFloat()

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (!listMode()) return
        val last = (parent.adapter?.itemCount ?: 0) - 1
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (parent.getChildAdapterPosition(child) >= last) continue
            val y = child.bottom + child.translationY
            c.drawLine(left, y, parent.width - right, y, paint)
        }
    }
}

/**
 * A heading above the first row of each group of a list ("1 MB–10 MB" while the list is sorted by size). It is drawn by the list itself,
 * so the entries, the selection and "N items in total" are untouched: [labelAt] gives a row's group, or null for no groups.
 */
class GroupHeaders(context: Context, private val labelAt: (Int) -> String?) : RecyclerView.ItemDecoration() {
    private val palette = UvPalette.from(context)
    private val height = ViewerUtils.dp(context, 44)
    private val left = ViewerUtils.dp(context, 16).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.foreground
        textSize = ViewerUtils.dp(context, 15).toFloat()
        typeface = com.personalserver.app.UvFont.medium
    }

    private fun startsGroup(position: Int): Boolean {
        val label = labelAt(position) ?: return false
        return position == 0 || labelAt(position - 1) != label
    }

    override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        if (position != RecyclerView.NO_POSITION && startsGroup(position)) outRect.top = height
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val position = parent.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION || !startsGroup(position)) continue
            val label = labelAt(position) ?: continue
            val baseline = child.top + child.translationY - height / 2f - (paint.ascent() + paint.descent()) / 2f
            c.drawText(label, parent.paddingLeft + left, baseline, paint)
        }
    }
}
