package com.personalserver.app.analyzer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.personalserver.app.UvFont
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.PathUtil

/** One tile to draw: what it is called, how big it is, and its colour. [node] is what a tap opens (null for the "smaller items" tile). */
class TreemapTile(val node: ScanNode, val color: Int)

/** Draws a [Treemap] of the tiles: biggest at the top left, each labelled when it is large enough to read. Tap and long-press are reported. */
class TreemapView(context: Context) : View(context) {
    var onTap: (TreemapTile) -> Unit = {}
    var onLongPress: (TreemapTile) -> Unit = {}

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = sp(12.5f); typeface = UvFont.medium }
    private val size = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = sp(11f); typeface = UvFont.regular }
    private val pressedOverlay = Paint().apply { color = 0x33FFFFFF }
    /** Used to cut a long name to the width of its tile; kept so drawing does not make a new one for every tile every time. */
    private val ellipsisPaint = android.text.TextPaint()
    private val rect = RectF()
    private var tiles: List<TreemapTile> = emptyList()
    private var rects: List<Treemap.Rect> = emptyList()
    private var pressed = -1
    private val gap = ViewerUtils.dp(context, 2).toFloat()
    private val radius = ViewerUtils.dp(context, 6).toFloat()

    private fun sp(v: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun at(x: Float, y: Float): Int = rects.indexOfFirst { it.contains(x, y) && it.w > 0f && it.h > 0f }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { pressed = at(e.x, e.y); invalidate(); return pressed >= 0 }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val i = at(e.x, e.y); pressed = -1; invalidate()
            if (i >= 0) { performClick(); onTap(tiles[i]) }
            return i >= 0
        }
        override fun onLongPress(e: MotionEvent) {
            val i = at(e.x, e.y); pressed = -1; invalidate()
            if (i >= 0) { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); onLongPress(tiles[i]) }
        }
    })

    fun setTiles(list: List<TreemapTile>) {
        tiles = list
        rects = layoutFor(width, height)
        contentDescription = "Treemap of ${list.size} items. The same items are listed below."
        invalidate()
    }

    private fun layoutFor(w: Int, h: Int): List<Treemap.Rect> =
        if (w <= 0 || h <= 0) emptyList() else Treemap.layout(tiles.map { it.node.size }, 0f, 0f, w.toFloat(), h.toFloat())

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); rects = layoutFor(w, h) }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = detector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_UP) { pressed = -1; invalidate() }
        return handled || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        for (i in tiles.indices) {
            val r = rects.getOrNull(i) ?: continue
            if (r.w <= 0f || r.h <= 0f) continue
            rect.set(r.x + gap / 2, r.y + gap / 2, r.x + r.w - gap / 2, r.y + r.h - gap / 2)
            if (rect.width() < 2f || rect.height() < 2f) continue
            fill.color = tiles[i].color
            canvas.drawRoundRect(rect, radius, radius, fill)
            if (i == pressed) canvas.drawRoundRect(rect, radius, radius, pressedOverlay)
            val pad = ViewerUtils.dp(context, 6).toFloat()
            val room = rect.width() - pad * 2
            if (room < ViewerUtils.dp(context, 44) || rect.height() < ViewerUtils.dp(context, 34)) continue
            // White text on the dark and mid tiles, dark text on the light ones (yellow, orange), so every label reads.
            val light = androidx.core.graphics.ColorUtils.calculateLuminance(tiles[i].color) > 0.3
            name.color = if (light) 0xE6000000.toInt() else 0xFFFFFFFF.toInt()
            size.color = if (light) 0xB3000000.toInt() else 0xE6FFFFFF.toInt()
            val label = TextUtils.ellipsize(tiles[i].node.name, ellipsisPaint.also { it.set(name) }, room, TextUtils.TruncateAt.END).toString()
            canvas.drawText(label, rect.left + pad, rect.top + pad + name.textSize, name)
            if (rect.height() > ViewerUtils.dp(context, 50)) canvas.drawText(PathUtil.formatSize(tiles[i].node.size), rect.left + pad, rect.top + pad + name.textSize + size.textSize + ViewerUtils.dp(context, 3), size)
        }
    }
}
