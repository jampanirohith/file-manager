package com.personalserver.app.fm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.personalserver.app.UvPalette

/** The thin rounded capacity bar of a storage card: a grey track and the accent fill (the reference's green). */
class UsageBar(context: Context) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(com.personalserver.app.R.color.uv_progress_track) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = UvPalette.from(context).accent }
    private val rect = RectF()

    var fraction: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(rect, r, r, track)
        if (fraction > 0f) {
            // Never narrower than the bar is tall, so a nearly empty location still shows a dot of colour.
            rect.set(0f, 0f, maxOf(h, width * fraction), h)
            canvas.drawRoundRect(rect, r, r, fill)
        }
    }
}
