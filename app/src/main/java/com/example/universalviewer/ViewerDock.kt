package com.example.universalviewer

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes

/**
 * The persistent bottom bar of a viewer, in the style of a system gallery app: one flat, full-width bar in the app's
 * surface colour, every action an icon with a small label underneath, evenly spaced. Each viewer fills it with what
 * makes sense for its format (page/slide status, zoom out / zoom in, layout, search, ...). On very narrow windows it
 * scrolls sideways instead of squeezing; every control has an accessible name and a tooltip.
 */
class ViewerDock(private val context: Context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    /** One action or status cell: icon (or value text) above a small caption. */
    class Cell internal constructor(context: Context) : LinearLayout(context) {
        internal val icon = ImageView(context)
        internal val value = TextView(context)
        internal val caption = TextView(context)
        internal var activeState = false

        /** Swap the icon (for toggles whose glyph shows the current mode). */
        fun setImageResource(@DrawableRes res: Int) { icon.setImageResource(res) }

        fun setCaption(text: String) { caption.text = text }

        fun setValue(text: String) { value.text = text }
    }

    private fun palette() = UvPalette.from(context)

    /** The row the cells live in. */
    val row: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /** The whole bar (solid surface, hairline on top, sideways scrolling). Add this to the screen. */
    val view: View = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        background = barBackground()
        addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun barBackground(): Drawable {
        val p = palette()
        val layers = LayerDrawable(arrayOf<Drawable>(ColorDrawable(p.bar), ColorDrawable(p.hairline)))
        layers.setLayerGravity(1, Gravity.TOP)
        layers.setLayerHeight(1, 1)
        return layers
    }

    private fun newCell(into: LinearLayout, description: String): Cell {
        val p = palette()
        val cell = Cell(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(50)
            background = ViewerUi.ripple(context, null, 14, p.ripple)
            isClickable = true
            isFocusable = true
            contentDescription = description
            tooltipText = description
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }
        into.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(dp(1), dp(2), dp(1), dp(2)) })
        return cell
    }

    private fun styleCaption(t: TextView, color: Int) {
        t.textSize = 10.5f
        t.setTextColor(color)
        t.gravity = Gravity.CENTER
        t.maxLines = 1
        t.ellipsize = TextUtils.TruncateAt.END
        t.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    /** Adds an action cell. [caption] defaults to [description]; keep it to one short word. */
    fun button(@DrawableRes iconRes: Int, description: String, into: LinearLayout = row, caption: String? = null, onClick: () -> Unit): Cell {
        val p = palette()
        val cell = newCell(into, description)
        cell.icon.setImageDrawable(ViewerUi.icon(context, iconRes, p.foreground))
        cell.icon.imageTintList = android.content.res.ColorStateList.valueOf(p.foreground)
        cell.icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        cell.addView(cell.icon, LinearLayout.LayoutParams(dp(24), dp(24)))
        styleCaption(cell.caption, p.secondary)
        cell.caption.text = caption ?: description
        cell.caption.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        cell.addView(cell.caption, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        cell.setOnClickListener { onClick() }
        return cell
    }

    /** A status cell: a value ("3 / 12", "125%") over a caption ("Page"). Tap behaviour is up to the caller. */
    fun label(minWidthDp: Int = 50, into: LinearLayout = row, caption: String = ""): Cell {
        val p = palette()
        val cell = newCell(into, caption)
        cell.minimumWidth = dp(minWidthDp)
        cell.value.apply {
            textSize = 15f
            setTextColor(p.foreground)
            gravity = Gravity.CENTER
            maxLines = 1
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        cell.addView(cell.value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)))
        styleCaption(cell.caption, p.secondary)
        cell.caption.text = caption
        cell.addView(cell.caption, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        cell.isClickable = false
        return cell
    }

    /** A sub-row that fills the bar; swap groups (normal controls <-> text-selection actions) by toggling visibility. */
    fun group(): LinearLayout {
        val g = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(g, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        return g
    }

    /** Kept for call-site clarity; cells already share the width evenly, so there is nothing to push. */
    @Suppress("UNUSED_PARAMETER")
    fun spacer(into: LinearLayout = row) {}

    /** No divider: a flat bar relies on spacing, not lines. */
    @Suppress("UNUSED_PARAMETER")
    fun divider(into: LinearLayout = row) {}

    /** Marks a toggle as on (accent icon and caption) or off (plain). */
    fun setActive(cell: Cell, active: Boolean) {
        val p = palette()
        cell.activeState = active
        val tint = if (active) p.accent else p.foreground
        cell.icon.imageTintList = android.content.res.ColorStateList.valueOf(tint)
        cell.caption.setTextColor(if (active) p.accent else p.secondary)
    }

    fun setEnabled(cell: View, enabled: Boolean) {
        cell.isEnabled = enabled
        cell.alpha = if (enabled) 1f else 0.35f
    }

    fun setVisible(cell: View, visible: Boolean) {
        cell.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** Adds the bar at the bottom of a vertical root; it spans the full width like a system bar. */
    fun attachTo(root: LinearLayout, heightDp: Int = 60) {
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)))
    }
}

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
