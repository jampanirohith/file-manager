package com.filemanager.app.fm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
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
import com.filemanager.app.R
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.storage.LocalStorageProvider
import com.filemanager.app.storage.PathUtil
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.ViewMode

/**
 * One row of a list: the item and the second line under its name ("3 items | 16 December").
 * [storageKind] is set for the rows of the storage list (a storage, not a folder); [disabled] greys out a storage that cannot be chosen
 * as a destination; [unavailable] marks a file of a saved view whose contents are not on this phone.
 */
class Entry(
    val item: StorageItem, var subtitle: String,
    val storageKind: com.filemanager.app.storage.LocationKind? = null,
    val disabled: Boolean = false,
    val unavailable: Boolean = false,
    /** Set for a card of the Photos album grid (the folder, its cover picture and the number of pictures); null for a file or a folder. */
    val album: com.filemanager.app.storage.Album? = null
) {
    val key: String get() = item.storageId + "|" + item.itemId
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
    /** True when pictures and videos are shown as an edge-to-edge grid of thumbnails without names (Images and Videos on Home). */
    fun mediaGrid(): Boolean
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

    fun submit(list: List<Entry>) {
        val same = entries.size == list.size && entries.indices.all { i -> same(entries[i], list[i]) }
        entries = list
        // Home, resume and a finished sync all reload the folder: when nothing in it changed the rows are left alone (no flicker, no rebinding).
        if (!same) notifyDataSetChanged()
    }

    private fun same(a: Entry, b: Entry) =
        a.item == b.item && a.subtitle == b.subtitle && a.disabled == b.disabled && a.unavailable == b.unavailable && a.storageKind == b.storageKind && a.album?.cover == b.album?.cover && a.album?.count == b.album?.count

    /** Rows whose second line was filled in after the list was shown (the number of items in a folder). */
    fun entriesChanged(changed: Collection<Entry>) {
        val set = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Entry, Boolean>())
        set.addAll(changed)
        for (i in entries.indices) if (entries[i] in set) notifyItemChanged(i)
    }
    fun entryAt(position: Int): Entry? = entries.getOrNull(position)
    override fun getItemCount() = entries.size
    override fun getItemViewType(position: Int) = when {
        entries.getOrNull(position)?.album != null -> VIEW_ALBUM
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
    private val outlineList = rounded(8)
    private val outlineGrid = rounded(12)

    // ---- Holders ------------------------------------------------------------------------------------

    private class Holder(
        val root: View, val icon: ImageView, val name: TextView, val sub: TextView?, val trailing: ImageView, var boundKey: String? = null,
        val badge: ImageView? = null, val tile: View? = null, val duration: TextView? = null
    ) : RecyclerView.ViewHolder(root) { var lastSelected = false }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = when (viewType) {
        VIEW_GRID -> createGrid()
        VIEW_MEDIA -> createMedia()
        VIEW_ALBUM -> createAlbum()
        else -> createList()
    }

    /** A Photos album: a rounded square cover picture, the folder name under it and how many pictures it holds. */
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
        val name = TextView(context).apply {
            textSize = 14.5f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = com.filemanager.app.UvFont.medium
        }
        val count = TextView(context).apply { textSize = 12.5f; setTextColor(p.secondary); maxLines = 1 }
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(8))
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            isClickable = true; isFocusable = true
            addView(cover, LinearLayout.LayoutParams(-1, -2))
            addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); marginStart = dp(2) })
            addView(count, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1); marginStart = dp(2) })
        }
        return Holder(cell, icon, name, count, ImageView(context))
    }

    /** A square, edge-to-edge picture with a small play mark on videos and the selection circle in the corner. */
    private fun createMedia(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val badge = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val trailing = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        // The length of a video, white on the picture ("00:19"), as in the system galleries; the shadow keeps it readable on a bright frame.
        val duration = TextView(context).apply {
            textSize = 11.5f; setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; includeFontPadding = false
            typeface = com.filemanager.app.UvFont.medium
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
        val frame = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            addView(tile, FrameLayout.LayoutParams(-1, -2))
        }
        return Holder(frame, icon, TextView(context), null, trailing, badge = badge, tile = tile, duration = duration)
    }

    private fun createList(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val iconBox = FrameLayout(context).apply { addView(icon, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)) }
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
        return Holder(row, icon, name, sub, trailing)
    }

    private fun createGrid(): Holder {
        val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val thumb = SquareFrame(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(p.surfaceRaised) }
            addView(icon, FrameLayout.LayoutParams(-1, -1).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })
        }
        val trailing = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        thumb.addView(trailing, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(5), dp(5), 0) })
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
        return Holder(cell, icon, name, null, trailing)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val h = holder as Holder
        val entry = entries[position]
        if (entry.album != null) { bindAlbum(h, entry, entry.album); return }
        val item = entry.item
        val media = callbacks.mediaGrid()
        val grid = media || callbacks.viewMode() == ViewMode.GRID
        h.boundKey = entry.key
        h.name.text = item.name
        h.sub?.text = entry.subtitle
        h.root.alpha = when { callbacks.isDimmed(entry) || entry.disabled -> 0.35f; entry.unavailable -> 0.5f; item.isHidden -> 0.55f; else -> 1f }
        h.root.setOnClickListener { callbacks.onClick(entry) }
        h.root.setOnLongClickListener { callbacks.onLongClick(entry); true }
        if (h.tile != null) {
            h.tile.setOnClickListener { callbacks.onClick(entry) }
            h.tile.setOnLongClickListener { callbacks.onLongClick(entry); true }
        }

        val selecting = callbacks.isSelecting()
        val selected = selecting && callbacks.isSelected(entry)
        if (!grid && h.tile == null && selected != h.lastSelected) {
            // A new ripple only when the row really changes between selected and not (rebinding a row must not allocate or restart its ripple).
            h.lastSelected = selected
            h.root.background = if (selected) ViewerUi.ripple(context, ColorDrawable((p.accent and 0x00FFFFFF) or 0x24000000), 0, p.ripple) else ViewerUi.ripple(context, null, 0, p.ripple)
        }
        h.root.contentDescription = item.name + if (selected) ", selected" else ""
        bindTrailing(h, item, selecting, selected, grid)
        bindIcon(h, entry, grid)
        if (h.tile != null) h.icon.alpha = if (selected) 0.55f else 1f
    }

    private fun bindAlbum(h: Holder, entry: Entry, album: com.filemanager.app.storage.Album) {
        h.boundKey = entry.key
        h.name.text = album.name
        h.sub?.text = album.count.toString()
        h.root.alpha = 1f
        h.root.contentDescription = "${album.name}, ${album.count}"
        h.root.setOnClickListener { callbacks.onClick(entry) }
        h.root.setOnLongClickListener { callbacks.onLongClick(entry); true }
        h.icon.setImageDrawable(null)
        val px = dp(144)
        val key = entry.key
        val apply: (Thumb) -> Unit = { t -> if (h.boundKey == key && t.bitmap != null) h.icon.setImageBitmap(t.bitmap) }
        services.thumbs.peek(album.cover, px)?.let { apply(it); return }
        services.thumbs.load(album.cover, px, { h.boundKey == key }, apply)
    }

    private fun bindTrailing(h: Holder, item: StorageItem, selecting: Boolean, selected: Boolean, grid: Boolean) {
        h.badge?.let { b ->
            val video = !item.isDirectory && com.filemanager.app.FileClassifier.byName(item.name) == com.filemanager.app.FileType.VIDEO
            val length = if (video && item.durationMs > 0) com.filemanager.app.storage.DurationText.format(item.durationMs) else null
            // A video with a known length shows it; one without keeps the small play mark.
            h.duration?.let { d -> d.visibility = if (length != null) View.VISIBLE else View.GONE; d.text = length.orEmpty() }
            b.visibility = if (video && length == null) View.VISIBLE else View.GONE
            if (video) b.setImageDrawable(ViewerUi.icon(context, R.drawable.ic_play, 0xFFFFFFFF.toInt()))
        }
        when {
            selecting -> {
                h.trailing.visibility = View.VISIBLE
                h.trailing.setImageDrawable(if (selected) ViewerUi.icon(context, R.drawable.ic_check_circle, p.accent) else ring(if (h.tile != null) 0xFFFFFFFF.toInt() else p.tertiary))
            }
            item.isDirectory && !grid -> {
                h.trailing.visibility = View.VISIBLE
                h.trailing.setImageDrawable(ViewerUi.icon(context, R.drawable.ic_chevron_right, context.getColor(R.color.uv_chevron)))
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
            h.icon.setImageDrawable(ViewerUi.icon(context, storageIcon(kind), p.accent))
            h.icon.setPadding(dp(10), dp(10), dp(10), dp(10))
            h.icon.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(p.surfaceRaised) }
            return
        }
        h.icon.setImageDrawable(when {
            media -> null
            item.isDirectory -> FileIcons.folder(context, item.name)
            else -> FileIcons.page(context, item.name)
        })
        if (!services.thumbs.wantsThumb(item)) {
            if (media) h.icon.setImageDrawable(FileIcons.page(context, item.name).also { h.icon.scaleType = ImageView.ScaleType.CENTER_INSIDE })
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

    private fun storageIcon(kind: com.filemanager.app.storage.LocationKind) = when (kind) {
        com.filemanager.app.storage.LocationKind.PHONE -> R.drawable.ic_phone
        com.filemanager.app.storage.LocationKind.REMOVABLE -> R.drawable.ic_sd_card
        com.filemanager.app.storage.LocationKind.COMMON -> R.drawable.ic_common
        com.filemanager.app.storage.LocationKind.DRIVE -> R.drawable.ic_cloud
        com.filemanager.app.storage.LocationKind.DEVICE -> R.drawable.ic_devices
        com.filemanager.app.storage.LocationKind.VAULT -> R.drawable.ic_lock
    }

    companion object {
        const val VIEW_LIST = 0
        const val VIEW_GRID = 1
        const val VIEW_MEDIA = 2
        const val VIEW_ALBUM = 3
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
        typeface = com.filemanager.app.UvFont.medium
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
