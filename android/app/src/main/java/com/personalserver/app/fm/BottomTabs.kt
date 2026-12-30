package com.personalserver.app.fm

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import com.personalserver.app.R
import com.personalserver.app.UvFont
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils

/**
 * A bar of destinations along the bottom edge, drawn exactly like the Home / Browse bar: an icon in a soft pill that marks the open one, and
 * its name under it. The Gallery uses it for Photos and Albums, so the switch sits under the thumb instead of at the top of the screen.
 *
 * The bar carries the gesture-bar inset itself ([setBottomInset]) so the pictures scroll behind a bar that already clears it. On a wide
 * window the items stay a readable width in the middle (see [WidthCap]).
 */
class BottomTabs(private val activity: Activity, private val items: List<Item>, private val onPick: (Int) -> Unit) {
    class Item(val label: String, @param:DrawableRes val icon: Int)

    private class Slot(val root: LinearLayout, val icon: ImageView, val label: TextView, val pill: View)

    private val p = UvPalette.from(activity)
    private fun dp(v: Int) = ViewerUtils.dp(activity, v)
    private val slots = items.mapIndexed { index, item -> slot(item, index) }
    private var selected = -1

    /** The bar itself; add it at the bottom of a vertical layout. */
    val view: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(activity.getColor(R.color.uv_nav_bar))
        visibility = View.GONE
        slots.forEach { addView(it.root, LinearLayout.LayoutParams(0, dp(HEIGHT_DP), 1f)) }
    }

    private fun slot(item: Item, index: Int): Slot {
        val image = ImageView(activity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val text = TextView(activity).apply { text = item.label; textSize = 12f; gravity = Gravity.CENTER; maxLines = 1 }
        val pill = FrameLayout(activity).apply { addView(image, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)) }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true; isFocusable = true
            contentDescription = item.label
            background = ViewerUi.ripple(activity, null, 0)
            setOnClickListener { onPick(index) }
            addView(pill, LinearLayout.LayoutParams(dp(56), dp(30)))
            addView(text, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
        }
        return Slot(box, image, text, pill)
    }

    /** Marks [index] as the open destination (the pill behind its icon, its name bold). */
    fun select(index: Int) {
        if (index == selected) return
        selected = index
        slots.forEachIndexed { i, s ->
            val active = i == index
            val ink = if (active) p.foreground else activity.getColor(R.color.uv_nav_inactive)
            s.icon.setImageDrawable(ViewerUi.icon(activity, items[i].icon, ink))
            s.label.setTextColor(ink)
            s.label.typeface = if (active) UvFont.semibold else UvFont.medium
            s.pill.background = if (active) GradientDrawable().apply {
                cornerRadius = dp(15).toFloat()
                setColor(ColorUtils.setAlphaComponent(p.foreground, 0x26))
            } else null
            s.root.isSelected = active
            s.root.contentDescription = items[i].label + if (active) ", selected" else ""
        }
    }

    /** Room under the icons for the system gesture bar. */
    fun setBottomInset(px: Int) { view.setPadding(view.paddingLeft, 0, view.paddingRight, px) }

    var visible: Boolean
        get() = view.visibility == View.VISIBLE
        set(value) { view.visibility = if (value) View.VISIBLE else View.GONE }

    companion object {
        const val HEIGHT_DP = 64
    }
}
