package com.personalserver.app.analyzer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/** A thin bar divided in coloured parts, each as wide as its share. The part not covered stays the track colour (free space). */
class StackedBar(context: Context, private val track: Int) : View(context) {
    class Part(val fraction: Float, val color: Int)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()
    private var parts: List<Part> = emptyList()

    fun set(list: List<Part>) { parts = list; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, w, h)
        clip.reset(); clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.save(); canvas.clipPath(clip)
        paint.color = track; canvas.drawRect(rect, paint)
        var x = 0f
        for (part in parts) {
            val pw = (part.fraction.coerceIn(0f, 1f) * w)
            if (pw <= 0f) continue
            paint.color = part.color
            canvas.drawRect(x, 0f, minOf(w, x + pw), h, paint)
            x += pw
            // A hairline between parts, in the track colour, so neighbours of similar colour can be told apart.
            paint.color = track; canvas.drawRect(minOf(w, x) - 1.5f, 0f, minOf(w, x), h, paint)
        }
        canvas.restore()
    }
}
