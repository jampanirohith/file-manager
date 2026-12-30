package com.personalserver.app

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min

/**
 * A themed settings sheet drawn inside a screen (not a dialog), shared by the media viewers, built like the Settings screen of the
 * file manager: a black sheet, green section headings, and rows in raised cards with hairlines between them. On a compact window it
 * rises from the bottom; on a wide window (tablet, unfolded, desktop window) it is a side panel with a sensible maximum
 * width. It scrolls when the window is short, never covers the whole video, closes with Back, a tap outside, or Escape,
 * and re-reads its rows after every action so values stay truthful.
 *
 * It opens at its final size and position: the height limit is decided while the list is measured (not after it was shown), the space for
 * the status and navigation bars is applied before the first frame, a page that opens starts at its top, and the burst of track events a
 * video sends while it loads redraws the rows once, not once per event.
 */
class SheetPanel(private val activity: Activity, private val host: FrameLayout) {

    /** A scroll view that is never taller than [maxHeight] (asked at every measure, so each page and each rotation gets the right limit). */
    private class CappedScrollView(context: Context, private val maxHeight: () -> Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = maxHeight().coerceAtLeast(1)
            val size = View.MeasureSpec.getSize(heightMeasureSpec)
            val at = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) limit else min(size, limit)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(at, View.MeasureSpec.AT_MOST))
        }
    }

    sealed class Item {
        class Action(@DrawableRes val icon: Int, val label: String, val value: String? = null, val enabled: Boolean = true, val chevron: Boolean = false, val detail: String? = null, val onClick: () -> Unit) : Item()
        class Choice(val label: String, val selected: Boolean, val onClick: () -> Unit) : Item()
        class Stepper(val label: String, val value: () -> String, val onMinus: () -> Unit, val onPlus: () -> Unit, val onReset: (() -> Unit)? = null) : Item()
        class Note(val text: String) : Item()
        class Heading(val text: String) : Item()
        /** A row with a switch, styled like the file manager's Settings. */
        class Toggle(val label: String, val detail: String?, val checked: () -> Boolean, val onChange: (Boolean) -> Unit) : Item()
    }

    class Page(val title: String, val items: () -> List<Item>)

    private val stack = ArrayList<Page>()
    private var container: FrameLayout? = null
    private var list: LinearLayout? = null
    private var titleView: TextView? = null
    private var backButton: View? = null
    private var scrollView: ScrollView? = null
    /** Where each page below the one on screen was scrolled to, so Back returns to the same place. */
    private val scrollStack = ArrayList<Int>()
    /** What the rows on screen say (see [refreshSoon]). */
    private var shownSignature: String? = null
    private val refreshSoonRunnable = Runnable { if (isShowing) renderIfChanged() }

    val isShowing: Boolean get() = container != null

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    fun show(root: Page) {
        dismiss()
        stack.clear(); stack.add(root); scrollStack.clear()
        build()
        render()
    }

    /** Opens a page inside the sheet. It starts at its top; Back returns to where the page below was scrolled to. */
    fun push(page: Page) {
        scrollStack.add(scrollView?.scrollY ?: 0)
        stack.add(page)
        render()
        scrollView?.scrollTo(0, 0)
    }

    fun pop() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            render()
            val back = scrollStack.removeLastOrNull() ?: 0
            scrollView?.let { sv -> sv.scrollTo(0, back); sv.post { sv.scrollTo(0, back) } }
        } else dismiss()
    }

    /** Closes the sheet. State is cleared at once (so [isShowing] is truthful); the glass slides and fades out on its own. */
    fun dismiss() {
        val old = container
        host.removeCallbacks(refreshSoonRunnable)
        container = null; list = null; titleView = null; backButton = null; scrollView = null; shownSignature = null
        stack.clear(); scrollStack.clear()
        if (old == null) return
        old.setOnClickListener(null)
        old.isClickable = false
        old.isEnabled = false
        (old.getChildAt(0))?.animate()?.translationY(dp(36).toFloat())?.setDuration(160)?.start()
        old.animate().alpha(0f).setDuration(150).withEndAction { (old.parent as? ViewGroup)?.removeView(old) }.start()
    }

    /** Re-reads the current page at once (call after an action that changed what the rows say). */
    fun refresh() { if (isShowing) { host.removeCallbacks(refreshSoonRunnable); render() } }

    /**
     * Re-reads the current page once things have settled: a video announces its audio and subtitle tracks one by one while it opens, and
     * drawing the rows again for each announcement made the sheet flicker. Rows that would come out exactly as they are now are left alone.
     */
    fun refreshSoon() {
        if (!isShowing) return
        host.removeCallbacks(refreshSoonRunnable)
        host.postDelayed(refreshSoonRunnable, 150)
    }

    private fun build() {
        val p = UvPalette.from(activity)
        val width = host.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val wide = width >= dp(600)

        val root = FrameLayout(activity).apply {
            setBackgroundColor(0x80000000.toInt())
            isClickable = true
            setOnClickListener { dismiss() }
            isFocusable = true
            isFocusableInTouchMode = true
            setOnKeyListener { _, key, ev ->
                if (ev.action == android.view.KeyEvent.ACTION_UP && (key == android.view.KeyEvent.KEYCODE_ESCAPE || key == android.view.KeyEvent.KEYCODE_BACK)) { pop(); true } else false
            }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // swallow taps so they don't dismiss
            background = sheetBackground(wide)
            elevation = dp(16).toFloat()
        }
        if (!wide) {
            // A small grab handle: the sheet is a pane that rises from the bottom edge.
            card.addView(View(activity).apply {
                background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(0x4DFFFFFF) }
            }, LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(8), dp(4))
        }
        val back = ViewerUi.iconButton(activity, R.drawable.ic_back, "Back", sizeDp = 44, iconDp = 22, tint = UvPalette.from(activity).foreground) { pop() }
        backButton = back
        header.addView(back)
        val title = TextView(activity).apply {
            textSize = 20f
            typeface = com.personalserver.app.UvFont.medium
            setTextColor(p.foreground)
            setPadding(dp(8), 0, dp(8), 0)
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }
        titleView = title
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ViewerUi.iconButton(activity, R.drawable.ic_close, "Close", sizeDp = 44, iconDp = 22, tint = UvPalette.from(activity).secondary) { dismiss() })
        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val items = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(2), dp(12), dp(16)) }
        list = items
        // Never taller than 72% of the window (less the header): the rest of the screen, the video, stays visible and the list scrolls.
        val scroll = CappedScrollView(activity) { ((host.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels) * 0.72f).toInt() - dp(64) }
            .apply { isVerticalScrollBarEnabled = false; addView(items) }
        scrollView = scroll
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val lp = if (wide) {
            FrameLayout.LayoutParams(min(dp(400), width - dp(32)), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                setMargins(dp(16), dp(16), dp(16), dp(16))
            }
        } else {
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        root.addView(card, lp)
        container = root
        host.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        ViewerUi.padForSystemBars(root, top = true, bottom = true)
        // The bars' insets reach a new view one layout later; applying what the window already knows now means the sheet is drawn in its
        // final place from the first frame instead of sliding into it.
        ViewCompat.getRootWindowInsets(host)?.let { insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        }
        card.alpha = 0f
        card.translationY = if (wide) 0f else dp(56).toFloat()
        card.translationX = if (wide) dp(56).toFloat() else 0f
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(160).start()
        card.animate().alpha(1f).translationY(0f).translationX(0f).setDuration(240)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        root.requestFocus()
    }

    /** The sheet itself: black like the file manager's screens (almost opaque so the picture behind stays a quiet shape), with the hairline edge. */
    private fun sheetBackground(wide: Boolean): android.graphics.drawable.Drawable {
        val p = UvPalette.from(activity)
        val r = dp(28).toFloat()
        val radii = if (wide) floatArrayOf(r, r, r, r, r, r, r, r) else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        return GradientDrawable().apply {
            cornerRadii = radii
            setColor((p.background and 0x00FFFFFF) or 0xF5000000.toInt())
            setStroke(dp(1).coerceAtLeast(1), p.glassStrokeRaised)
        }
    }

    /** What a list of rows says, in one string: two lists with the same signature look the same. */
    private fun signatureOf(page: Page, model: List<Item>): String = buildString {
        append(page.title).append('\u001e').append(stack.size)
        for (item in model) {
            append('\u001f')
            when (item) {
                is Item.Action -> append("A|${item.label}|${item.value}|${item.enabled}|${item.chevron}|${item.detail}|${item.icon}")
                is Item.Choice -> append("C|${item.label}|${item.selected}")
                is Item.Stepper -> append("S|${item.label}|${item.value()}")
                is Item.Note -> append("N|${item.text}")
                is Item.Heading -> append("H|${item.text}")
                is Item.Toggle -> append("T|${item.label}|${item.detail}|${item.checked()}")
            }
        }
    }

    /** Draws the page again only when its rows would come out differently from what is on screen. */
    private fun renderIfChanged() {
        val page = stack.lastOrNull() ?: return
        val model = page.items()
        if (signatureOf(page, model) == shownSignature) return
        render(model)
    }

    private fun render(model: List<Item>? = null) {
        val items = list ?: return
        val page = stack.lastOrNull() ?: return
        val p = UvPalette.from(activity)
        val rows = model ?: page.items()
        shownSignature = signatureOf(page, rows)
        titleView?.text = page.title
        backButton?.visibility = if (stack.size > 1) View.VISIBLE else View.GONE
        items.removeAllViews()
        // Consecutive rows share one rounded group with hairlines between them (the system's settings look); headings and notes sit outside.
        var group: LinearLayout? = null
        fun addToGroup(view: View) {
            var g = group
            if (g == null) {
                g = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ViewerUi.glass(activity, 16, ViewerUi.Glass.PANEL)
                    clipToOutline = true
                    outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
                }
                items.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(6) })
                group = g
            } else {
                g.addView(View(activity).apply { setBackgroundColor(p.hairline) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(16) })
            }
            g.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        for (item in rows) {
            when (item) {
                is Item.Heading -> { group = null; items.addView(TextView(activity).apply {
                    text = item.text
                    textSize = 13f
                    typeface = com.personalserver.app.UvFont.medium
                    setTextColor(p.accent)
                    setPadding(dp(8), dp(14), dp(8), dp(2))
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                }) }
                is Item.Note -> { group = null; items.addView(TextView(activity).apply {
                    text = item.text
                    textSize = 13f
                    setLineSpacing(0f, 1.15f)
                    setTextColor(p.secondary)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }) }
                is Item.Action -> addToGroup(row(item.label, item.value, item.icon, item.enabled, null, chevron = item.chevron, detail = item.detail) { if (item.enabled) item.onClick() })
                is Item.Choice -> addToGroup(row(item.label, null, 0, true, item.selected) { item.onClick() })
                is Item.Stepper -> addToGroup(stepper(item))
                is Item.Toggle -> addToGroup(toggle(item))
            }
        }
    }

    private fun row(label: String, value: String?, icon: Int, enabled: Boolean, selected: Boolean?, chevron: Boolean = false, detail: String? = null, onClick: () -> Unit): View {
        val p = UvPalette.from(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            background = ViewerUi.ripple(activity, null, 0, p.ripple)
            isFocusable = enabled
            isClickable = enabled
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setPadding(dp(16), dp(4), dp(14), dp(4))
            contentDescription = if (value != null) "$label, $value" else label
            setOnClickListener { onClick() }
            if (icon != 0) {
                addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, icon, p.secondary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply {
                text = label
                textSize = 16f
                setTextColor(p.foreground)
                maxLines = 2
            })
            if (detail != null) texts.addView(TextView(activity).apply {
                text = detail
                textSize = 12.5f
                setTextColor(p.secondary)
                maxLines = 2
            })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (detail != null) contentDescription = "$label, $detail"
            if (value != null) addView(TextView(activity).apply {
                text = value
                textSize = 14f
                setTextColor(p.secondary)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(170)
                setPadding(dp(8), 0, 0, 0)
            })
            if (chevron) addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) })
            if (selected != null) {
                // The chosen row carries a green check; the others stay clean.
                addView(ImageView(activity).apply {
                    setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_check, p.accent))
                    visibility = if (selected) View.VISIBLE else View.INVISIBLE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(12) })
                contentDescription = label + if (selected) ", selected" else ""
            }
        }
    }

    private fun toggle(item: Item.Toggle): View {
        val p = UvPalette.from(activity)
        val sw = androidx.appcompat.widget.SwitchCompat(activity).apply {
            isChecked = item.checked()
            thumbTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.secondary))
            trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf((p.accent and 0x00FFFFFF) or 0x66000000, activity.getColor(R.color.uv_progress_track)))
            setOnCheckedChangeListener { _, on -> item.onChange(on) }
        }
        return LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(4), dp(14), dp(4))
            background = ViewerUi.ripple(activity, null, 0, p.ripple)
            isClickable = true
            isFocusable = true
            setOnClickListener { sw.toggle() }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply { text = item.label; textSize = 16f; setTextColor(p.foreground) })
            if (item.detail != null) texts.addView(TextView(activity).apply { text = item.detail; textSize = 12.5f; setTextColor(p.secondary) })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
        }
    }

    private fun stepper(item: Item.Stepper): View {
        val p = UvPalette.from(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(16), dp(4), dp(10), dp(4))
            addView(TextView(activity).apply { text = item.label; textSize = 16f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ViewerUi.chip(activity, "−") { item.onMinus(); render() }.apply { contentDescription = "Decrease ${item.label}"; minWidth = dp(48); minHeight = dp(48) })
            addView(TextView(activity).apply {
                text = item.value()
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(p.foreground)
                minWidth = dp(72)
            })
            addView(ViewerUi.chip(activity, "+") { item.onPlus(); render() }.apply { contentDescription = "Increase ${item.label}"; minWidth = dp(48); minHeight = dp(48) })
            item.onReset?.let { reset ->
                addView(ViewerUi.chip(activity, "Reset") { reset(); render() }.apply { minHeight = dp(48) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            }
        }
    }
}
