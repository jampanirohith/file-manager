package com.example.universalviewer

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
 * A themed settings sheet drawn inside a screen (not a dialog), shared by the media viewers. On a compact window it
 * rises from the bottom; on a wide window (tablet, unfolded, desktop window) it is a side panel with a sensible maximum
 * width. It scrolls when the window is short, never covers the whole video, closes with Back, a tap outside, or Escape,
 * and re-reads its rows after every action so values stay truthful.
 */
class SheetPanel(private val activity: Activity, private val host: FrameLayout) {

    sealed class Item {
        class Action(@DrawableRes val icon: Int, val label: String, val value: String? = null, val enabled: Boolean = true, val onClick: () -> Unit) : Item()
        class Choice(val label: String, val selected: Boolean, val onClick: () -> Unit) : Item()
        class Stepper(val label: String, val value: () -> String, val onMinus: () -> Unit, val onPlus: () -> Unit, val onReset: (() -> Unit)? = null) : Item()
        class Note(val text: String) : Item()
        class Heading(val text: String) : Item()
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

    fun dismiss() {
        container?.let { (it.parent as? ViewGroup)?.removeView(it) }
        container = null; list = null; titleView = null; backButton = null
        stack.clear()
    }

    /** Re-reads the current page (call when state changed outside the panel). */
    fun refresh() { if (isShowing) render() }

    private fun build() {
        val p = UvPalette.from(activity)
        val width = host.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val height = host.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
        val wide = width >= dp(600)

        val root = FrameLayout(activity).apply {
            setBackgroundColor(0x66000000)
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
            val r = dp(24).toFloat()
            background = GradientDrawable().apply {
                setColor(p.menuSurface)
                cornerRadii = if (wide) floatArrayOf(r, r, r, r, r, r, r, r) else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), p.glassStroke)
            }
            elevation = dp(16).toFloat()
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val back = ViewerUi.iconButton(activity, R.drawable.ic_back, "Back", sizeDp = 44, iconDp = 22, tint = UvPalette.from(activity).foreground) { pop() }
        backButton = back
        header.addView(back)
        val title = TextView(activity).apply {
            textSize = 17f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(p.foreground)
            setPadding(dp(4), 0, dp(8), 0)
        }
        titleView = title
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ViewerUi.iconButton(activity, R.drawable.ic_more, "Close settings", sizeDp = 44, iconDp = 22, tint = UvPalette.from(activity).foreground) { dismiss() }.apply {
            rotation = 90f
        })
        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(View(activity).apply { setBackgroundColor(p.hairline) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        val items = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(8)) }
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
        capHeight(scroll, (height * 0.72f).toInt() - dp(60))
        card.alpha = 0f
        card.translationY = if (wide) 0f else dp(48).toFloat()
        card.translationX = if (wide) dp(48).toFloat() else 0f
        card.animate().alpha(1f).translationY(0f).translationX(0f).setDuration(160).start()
        root.requestFocus()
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
        for (item in page.items()) {
            when (item) {
                is Item.Heading -> items.addView(TextView(activity).apply {
                    text = item.text.uppercase()
                    textSize = 11f
                    letterSpacing = 0.08f
                    setTextColor(p.tertiary)
                    setPadding(dp(20), dp(14), dp(20), dp(4))
                })
                is Item.Note -> items.addView(TextView(activity).apply {
                    text = item.text
                    textSize = 13f
                    setLineSpacing(0f, 1.15f)
                    setTextColor(p.secondary)
                    setPadding(dp(20), dp(8), dp(20), dp(8))
                })
                is Item.Action -> items.addView(row(item.label, item.value, item.icon, item.enabled, null) { if (item.enabled) item.onClick() })
                is Item.Choice -> items.addView(row(item.label, null, 0, true, item.selected) { item.onClick() })
                is Item.Stepper -> items.addView(stepper(item))
            }
        }
    }

    private fun row(label: String, value: String?, icon: Int, enabled: Boolean, selected: Boolean?, onClick: () -> Unit): View {
        val p = UvPalette.from(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            background = ViewerUi.ripple(activity, null, 0, UvPalette.from(activity).ripple)
            isFocusable = enabled
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setPadding(dp(20), 0, dp(16), 0)
            contentDescription = if (value != null) "$label, $value" else label
            setOnClickListener { onClick() }
            if (icon != 0) {
                addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, icon, p.accent)) },
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })
            }
            if (selected != null) {
                // radio-style marker
                addView(View(activity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        if (selected) setColor(p.accent) else { setColor(Color.TRANSPARENT); setStroke(dp(2), p.tertiary) }
                    }
                }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(16) })
            }
            addView(TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(p.foreground)
                maxLines = 2
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (value != null) addView(TextView(activity).apply {
                text = value
                textSize = 14f
                setTextColor(p.secondary)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(160)
                setPadding(dp(8), 0, 0, 0)
            })
        }
    }

    private fun stepper(item: Item.Stepper): View {
        val p = UvPalette.from(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(20), 0, dp(8), 0)
            addView(TextView(activity).apply { text = item.label; textSize = 15f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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
