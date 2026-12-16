package com.example.universalviewer

import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/** A small pill that confirms a mode change ("Fit width") and fades away by itself. */
class HintPill(private val host: FrameLayout, private val bottomMarginDp: Int = 16) {
    private val handler = Handler(Looper.getMainLooper())
    private val ctx = host.context
    private val view = TextView(ctx).apply {
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(UvPalette.from(ctx).foreground)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = ViewerUi.overlayBackground(ctx, 22)
        setPadding(ViewerUtils.dp(ctx, 18), ViewerUtils.dp(ctx, 9), ViewerUtils.dp(ctx, 18), ViewerUtils.dp(ctx, 9))
        visibility = View.GONE
        elevation = ViewerUtils.dp(ctx, 4).toFloat()
    }
    private val hide = Runnable {
        view.animate().alpha(0f).setDuration(180).withEndAction { view.visibility = View.GONE }.start()
    }

    private val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = ViewerUtils.dp(ctx, bottomMarginDp) }

    init { host.addView(view, params) }

    fun show(text: String, durationMs: Long = 1300) {
        // Viewers rebuild their content area (removeAllViews) when the page changes; re-attach and stay above it.
        if (view.parent == null) host.addView(view, params)
        view.bringToFront()
        handler.removeCallbacks(hide)
        view.animate().cancel()
        view.text = text
        view.alpha = 1f
        view.visibility = View.VISIBLE
        handler.postDelayed(hide, durationMs)
    }

    fun release() = handler.removeCallbacksAndMessages(null)
}
