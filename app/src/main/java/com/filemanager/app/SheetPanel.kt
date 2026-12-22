package com.filemanager.app

import android.app.Activity
import android.graphics.Color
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
import kotlin.math.min

/**
 * A themed settings sheet drawn inside a screen (not a dialog), shared by the media viewers, built like the Settings screen of the
 * file manager: a black sheet, green section headings, and rows in raised cards with hairlines between them. On a compact window it
 * rises from the bottom; on a wide window (tablet, unfolded, desktop window) it is a side panel with a sensible maximum
 * width. It scrolls when the window is short, never covers the whole video, closes with Back, a tap outside, or Escape,
 * and re-reads its rows after every action so values stay truthful.
 */
class SheetPanel(private val activity: Activity, private val host: FrameLayout) {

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

    val isShowing: Boolean get() = container != null

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    fun show(root: Page) {
        dismiss()
        stack.clear(); stack.add(root)
        build()
        render()
    }

    fun push(page: Page) { stack.add(page); render() }

    fun pop() { if (stack.size > 1) { stack.removeAt(stack.size - 1); render() } else dismiss() }

    /** Closes the sheet. State is cleared at once (so [isShowing] is truthful); the glass slides and fades out on its own. */
    fun dismiss() {
        val old = container
        container = null; list = null; titleView = null; backButton = null
        stack.clear()
        if (old == null) return
        old.setOnClickListener(null)
        old.isClickable = false
        old.isEnabled = false
        (old.getChildAt(0))?.animate()?.translationY(dp(36).toFloat())?.setDuration(160)?.start()
        old.animate().alpha(0f).setDuration(150).withEndAction { (old.parent as? ViewGroup)?.removeView(old) }.start()
    }

    /** Re-reads the current page (call when state changed outside the panel). */
    fun refresh() { if (isShowing) render() }

    private fun build() {
        val p = UvPalette.from(activity)
        val width = host.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val height = host.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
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
            typeface = com.filemanager.app.UvFont.medium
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
        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false; addView(items) }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val lp = if (wide) {
            FrameLayout.LayoutParams(min(dp(400), width - dp(32)), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                setMargins(dp(16), dp(16), dp(16), dp(16))
            }
        } else {
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        // never taller than 72% of the window: the rest of the screen (the video) stays visible and the list scrolls
        root.addView(card, lp)
        container = root
        host.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        ViewerUi.padForSystemBars(root, top = true, bottom = true)
        capHeight(scroll, (height * 0.72f).toInt() - dp(64))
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

    private fun capHeight(scroll: ScrollView, maxPx: Int) {
        scroll.post {
            val child = scroll.getChildAt(0) ?: return@post
            val lp = scroll.layoutParams
            lp.height = if (child.height > maxPx) maxPx else ViewGroup.LayoutParams.WRAP_CONTENT
            scroll.layoutParams = lp
        }
    }

    private fun render() {
        val items = list ?: return
        val page = stack.lastOrNull() ?: return
        val p = UvPalette.from(activity)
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
        for (item in page.items()) {
            when (item) {
                is Item.Heading -> { group = null; items.addView(TextView(activity).apply {
                    text = item.text
                    textSize = 13f
                    typeface = com.filemanager.app.UvFont.medium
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
