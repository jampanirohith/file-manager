package com.personalserver.app.fm

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.DrawableRes
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils

/** Full-area messages of the lists: loading, empty, no access, offline, error. One view whose content is swapped. */
class StateView(context: Context) : LinearLayout(context) {
    private val p = UvPalette.from(context)
    private val spinner = ProgressBar(context).apply { isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(p.accent) }
    private val icon = ImageView(context)
    private val title = TextView(context).apply { textSize = 18f; setTextColor(p.foreground); gravity = Gravity.CENTER }
    private val message = TextView(context).apply { textSize = 14.5f; setTextColor(p.secondary); gravity = Gravity.CENTER }
    private val actions = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        val pad = ViewerUtils.dp(context, 32)
        setPadding(pad, pad, pad, pad)
        addView(spinner, LayoutParams(ViewerUtils.dp(context, 36), ViewerUtils.dp(context, 36)))
        addView(icon, LayoutParams(ViewerUtils.dp(context, 56), ViewerUtils.dp(context, 56)).apply { bottomMargin = ViewerUtils.dp(context, 12) })
        addView(title, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(message, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ViewerUtils.dp(context, 6) })
        addView(actions, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ViewerUtils.dp(context, 18) })
        visibility = GONE
    }

    fun hide() { visibility = GONE }

    fun loading() { show(spinnerOn = true, null, "", "", emptyList()) }

    fun message(@DrawableRes iconRes: Int, titleText: String, text: String, vararg buttons: Pair<String, () -> Unit>) {
        show(spinnerOn = false, iconRes, titleText, text, buttons.toList())
    }

    private fun show(spinnerOn: Boolean, @DrawableRes iconRes: Int?, t: String, m: String, buttons: List<Pair<String, () -> Unit>>) {
        visibility = VISIBLE
        spinner.visibility = if (spinnerOn) VISIBLE else GONE
        icon.visibility = if (iconRes != null) VISIBLE else GONE
        if (iconRes != null) icon.setImageDrawable(ViewerUi.icon(context, iconRes, p.tertiary))
        title.visibility = if (t.isEmpty()) GONE else VISIBLE; title.text = t
        message.visibility = if (m.isEmpty()) GONE else VISIBLE; message.text = m
        actions.removeAllViews()
        buttons.forEachIndexed { i, (label, action) ->
            actions.addView(ViewerUi.pillButton(context, label, primary = i == 0) { action() },
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewerUtils.dp(context, 44)).apply { if (i > 0) topMargin = ViewerUtils.dp(context, 8) })
        }
    }
}
