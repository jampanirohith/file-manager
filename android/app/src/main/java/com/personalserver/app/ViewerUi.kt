package com.personalserver.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** An icon action shown in the top bar, to the left of the overflow menu. */
class ToolbarAction(val title: String, @DrawableRes val iconRes: Int, val onClick: () -> Unit)

/** Where a row sits in the overflow menu. Groups always appear in this order. */
enum class MenuGroup { FILE, VIEWER, APPEARANCE }

/**
 * One row of the overflow menu. [id] is stable (tests, duplicate prevention). [subtitle] explains a non-obvious action or the
 * reason a disabled row is disabled. Every row has an icon so labels line up in one gutter.
 */
class MenuAction(
    val id: String,
    val title: String,
    @DrawableRes val iconRes: Int,
    val group: MenuGroup = MenuGroup.VIEWER,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

/**
 * Flat black: the one visual system shared by every screen (kept the name Glass for the surface kinds).
 *
 * True black canvas; floating things (menus, sheets, dialogs, chips, media controls) are flat panes: a solid or translucent
 * fill and a hairline edge, no sheen. One green accent, no blue, no light variant.
 * All colours resolve from the shared palette; every shape and widget is built here so the screens cannot drift apart.
 */
object ViewerUi {

    private fun dp(context: Context, value: Int): Int = ViewerUtils.dp(context, value)

    // ---- Surfaces ------------------------------------------------------------------------

    fun root(context: Context, dark: Boolean): LinearLayout {
        // Resolve the palette before any palette-backed view is created.
        (context as? Activity)?.let { UvTheme.refresh(it) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = appBackground(context)
            clipToPadding = false
        }
    }

    /** The canvas: true black. */
    fun appBackground(context: Context): GradientDrawable =
        GradientDrawable().apply { setColor(UvPalette.from(context).background) }

    /** How much of the picture behind shows through a pane of glass. */
    enum class Glass {
        /** Over pictures and video: clearly translucent, so the content stays alive behind it. */
        FLOAT,
        /** Menus, sheets, dialogs, banners: nearly opaque, still glass. */
        PANEL,
        /** A control sitting inside a panel (chip, field): a faint lift, no sheen. */
        FIELD
    }

    /**
     * A flat pane: a solid (or, over media, translucent) fill and a hairline edge, no sheen. [topOnly] rounds just the top
     * corners (a bottom sheet); [oval] makes it a disc (round buttons).
     */
    fun glass(context: Context, radiusDp: Int, kind: Glass = Glass.PANEL, topOnly: Boolean = false, oval: Boolean = false): Drawable {
        val p = UvPalette.from(context)
        val r = dp(context, radiusDp).toFloat()
        val radii = if (topOnly) floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) else floatArrayOf(r, r, r, r, r, r, r, r)
        fun shape(): GradientDrawable = GradientDrawable().apply {
            if (oval) shape = GradientDrawable.OVAL else cornerRadii = radii
        }
        val base = shape().apply { setColor(when (kind) { Glass.FLOAT -> p.glassFloat; Glass.PANEL -> p.glassPanel; Glass.FIELD -> p.pillFill }) }
        val edge = shape().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(context, 1).coerceAtLeast(1), if (kind == Glass.FIELD) p.glassStroke else p.glassStrokeRaised)
        }
        // Flat on purpose: a solid fill and a hairline, no gradient sheen, so every surface looks like a system one.
        return LayerDrawable(arrayOf(base, edge))
    }

    /** A rounded panel of glass for banners, cards and in-page panels. [raised] is kept for older call sites and means the same thing. */
    @Suppress("UNUSED_PARAMETER")
    fun glassBackground(context: Context, radiusDp: Int = 20, raised: Boolean = false): Drawable =
        glass(context, radiusDp, Glass.PANEL)

    /** Every in-viewer search bar: one rounded pill of glass, so Find looks the same in every viewer. */
    fun searchBarBackground(context: Context): Drawable = glass(context, 24, Glass.PANEL)

    /** Floating control surface over pictures and video. */
    fun overlayBackground(context: Context, radiusDp: Int = 24): Drawable =
        glass(context, radiusDp, Glass.FLOAT)

    /** A round pane of glass for icon buttons over media. */
    fun glassDisc(context: Context): Drawable = glass(context, 0, Glass.FLOAT, oval = true)

    /** Fully rounded button/chip. Filled = the green accent, otherwise a faint glass field. */
    fun pillBackground(context: Context, filled: Boolean): Drawable {
        val p = UvPalette.from(context)
        return if (filled) {
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(p.gradientStart, p.gradientEnd)).apply {
                cornerRadius = dp(context, 100).toFloat()
            }
        } else {
            glass(context, 100, Glass.FIELD)
        }
    }

    /** Top bar: the black canvas with a hairline along its lower edge, like a system app. */
    private fun barBackground(context: Context): Drawable {
        val p = UvPalette.from(context)
        val line = ColorDrawable(p.hairline)
        return LayerDrawable(arrayOf(ColorDrawable(p.bar), line)).apply {
            setLayerGravity(1, Gravity.BOTTOM)
            setLayerHeight(1, 1)
        }
    }

    /**
     * Fade used behind controls that float over pictures and video: black at the screen edge, eased out to nothing (three stops, so
     * there is no visible edge where it ends). [bottomUp] puts the dark end at the bottom.
     */
    fun scrimBackground(context: Context, alpha: Int = 0xCC, bottomUp: Boolean = false): GradientDrawable {
        val bg = UvPalette.from(context).background
        val colors = intArrayOf(withAlpha(bg, alpha), withAlpha(bg, alpha * 45 / 100), withAlpha(bg, 0x00))
        return GradientDrawable(if (bottomUp) GradientDrawable.Orientation.BOTTOM_TOP else GradientDrawable.Orientation.TOP_BOTTOM, colors)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    fun ripple(context: Context, content: Drawable?, radiusDp: Int = 0, color: Int = UvPalette.from(context).ripple): RippleDrawable {
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(ColorStateList.valueOf(color), content, mask)
    }

    /** A tinted copy of a vector icon (mutated, so tints never leak between uses). */
    fun icon(context: Context, @DrawableRes res: Int, tint: Int = UvPalette.from(context).foreground): Drawable? =
        ContextCompat.getDrawable(context, res)?.mutate()?.also { it.setTint(tint) }

    // ---- Motion ----------------------------------------------------------------------------

    /**
     * Fades [view] in or out and keeps its visibility truthful (GONE once it has faded out, so it never takes touches).
     * Safe to call repeatedly; the latest call wins. With [animate] false the change is immediate.
     */
    fun fade(view: View, show: Boolean, animate: Boolean = true, durationMs: Long = 160L) {
        view.animate().cancel()
        if (!animate) {
            view.alpha = 1f
            view.visibility = if (show) View.VISIBLE else View.GONE
            return
        }
        if (show) {
            if (view.visibility != View.VISIBLE) { view.alpha = 0f; view.visibility = View.VISIBLE }
            view.animate().alpha(1f).setDuration(durationMs).start()
        } else if (view.visibility == View.VISIBLE) {
            view.animate().alpha(0f).setDuration(durationMs).withEndAction {
                if (view.alpha == 0f) { view.visibility = View.GONE; view.alpha = 1f }
            }.start()
        }
    }

    // ---- Window insets ---------------------------------------------------------------------

    /** Draw behind the system bars. Pair with [padForSystemBars]. */
    fun edgeToEdge(activity: Activity) {
        UvTheme.refresh(activity)
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        // Dark appearance: a black canvas, so the clock and gesture bar are light. Light appearance: dark icons on white.
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !UvTheme.palette.dark
        controller.isAppearanceLightNavigationBars = !UvTheme.palette.dark
        // A file opened from the private vault keeps its picture out of screenshots and the recent-apps screen.
        val opened = activity.intent?.data
        if (opened != null && opened.pathSegments?.firstOrNull() == "vault_open") activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    /**
     * Pads [view] by the status bar, navigation bar, display cutout and keyboard, on top of whatever
     * padding it already has. Children receive consumed insets, so nothing is padded twice.
     */
    fun padForSystemBars(view: View, top: Boolean = true, bottom: Boolean = true) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val topPad = if (top) bars.top else 0
            val bottomPad = if (bottom) maxOf(bars.bottom, ime.bottom) else 0
            v.setPadding(baseLeft + bars.left, baseTop + topPad, baseRight + bars.right, baseBottom + bottomPad)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(view)
    }

    /** The simplest viewers have no transient layers: Back closes them. Anything with layers calls [BackPolicy.install] itself. */
    fun installFinishOnBack(activity: ComponentActivity) = BackPolicy.install(activity)

    // ---- Top bar -------------------------------------------------------------------------------------

    fun toolbar(
        context: Context,
        title: String,
        dark: Boolean,
        onBack: (() -> Unit)? = null,
        onShare: (() -> Unit)? = null,
        onInfo: (() -> Unit)? = null,
        onOpenWith: (() -> Unit)? = null,
        onSaveToDownloads: (() -> Unit)? = null,
        menu: List<MenuAction> = emptyList(),
        /** Evaluated each time the menu opens, for rows that depend on what has loaded since the screen was built. */
        menuProvider: (() -> List<MenuAction>)? = null,
        subtitle: String? = null,
        actions: List<ToolbarAction> = emptyList(),
        transparent: Boolean = false
    ): Toolbar {
        (context as? Activity)?.let { UvTheme.refresh(it) }
        val toolbar = Toolbar(context).apply {
            background = if (transparent) ColorDrawable(Color.TRANSPARENT) else barBackground(context)
            this.title = title
            if (!subtitle.isNullOrBlank()) this.subtitle = subtitle
            setTitleTextAppearance(context, R.style.TextAppearance_Uv_ToolbarTitle)
            setSubtitleTextAppearance(context, R.style.TextAppearance_Uv_ToolbarSubtitle)
            setTitleTextColor(UvPalette.from(context).foreground)
            setSubtitleTextColor(UvPalette.from(context).secondary)
            setContentInsetsRelative(dp(context, 4), dp(context, 4))
        }

        onBack?.let { callback ->
            icon(context, R.drawable.ic_back)?.let { toolbar.setNavigationIcon(it) }
            toolbar.setNavigationContentDescription("Back")
            toolbar.setNavigationOnClickListener { callback() }
        }

        for (action in actions) addAction(toolbar, action.title, action.iconRes, action.onClick)

        val fileActions = fileActions(onShare, onSaveToDownloads, onOpenWith, onInfo)
        if (menu.isNotEmpty() || menuProvider != null || fileActions.isNotEmpty()) {
            val more = toolbar.menu.add(0, R.id.uv_more_button, 0, "More options")
            icon(context, R.drawable.ic_more)?.let { more.setIcon(it) }
            more.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            more.setOnMenuItemClickListener {
                val anchor = toolbar.findViewById<View>(R.id.uv_more_button) ?: toolbar
                showMoreMenu(context, anchor, fileActions + menu + (menuProvider?.invoke() ?: emptyList()))
                true
            }
        }
        return toolbar
    }

    /** The file rows every overflow menu starts with, in the one fixed order: Share, Save to Downloads, Open with another app, File information. */
    fun fileActions(
        onShare: (() -> Unit)?,
        onSaveToDownloads: (() -> Unit)?,
        onOpenWith: (() -> Unit)?,
        onInfo: (() -> Unit)?
    ): List<MenuAction> = buildList {
        if (onShare != null) add(MenuAction("share", "Share", R.drawable.ic_share, MenuGroup.FILE, onClick = onShare))
        if (onSaveToDownloads != null) add(MenuAction("save", "Save to Downloads", R.drawable.ic_download, MenuGroup.FILE, onClick = onSaveToDownloads))
        if (onOpenWith != null) add(MenuAction("open_with", "Open with another app", R.drawable.ic_open, MenuGroup.FILE, onClick = onOpenWith))
        if (onInfo != null) add(MenuAction("info", "File information", R.drawable.ic_info, MenuGroup.FILE, onClick = onInfo))
    }

    /** Opens the shared overflow menu under [anchor], for screens whose own button is not a toolbar item. */
    fun showMenu(context: Context, anchor: View, actions: List<MenuAction>, clear: View? = null) = showMoreMenu(context, anchor, actions, clear)

    fun addAction(toolbar: Toolbar, title: String, @DrawableRes iconRes: Int, action: () -> Unit) {
        val item = toolbar.menu.add(title)
        icon(toolbar.context, iconRes)?.let { item.setIcon(it) }
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        item.setOnMenuItemClickListener { action(); true }
    }

    // ---- Overflow menu -------------------------------------------------------------------------------

    /**
     * The one overflow menu every viewer uses: a compact flat panel of text rows (no icons, like the system's own menus) with groups in
     * a fixed order (file actions, viewer-specific actions), separated by a hairline. Its size is measured
     * for real (never estimated), it is kept inside the actual window after insets (split screen, floating window,
     * landscape phone) and it flips above the anchor or scrolls when there is not enough room.
     */
    private fun showMoreMenu(context: Context, anchor: View, all: List<MenuAction>, clear: View? = null) {
        (context as? Activity)?.let { UvTheme.refresh(it) }
        val p = UvPalette.from(context)
        val groups = ArrayList<List<MenuAction>>()
        val seen = HashSet<String>()
        fun unique(list: List<MenuAction>) = list.filter { seen.add(it.id) }
        groups += unique(all.filter { it.group == MenuGroup.FILE })
        groups += unique(all.filter { it.group == MenuGroup.VIEWER })
        groups += unique(all.filter { it.group == MenuGroup.APPEARANCE })
        val visibleGroups = groups.filter { it.isNotEmpty() }
        if (visibleGroups.isEmpty()) return

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 6), 0, dp(context, 6))
        }
        val card = FrameLayout(context).apply {
            background = menuCardBackground(context, p)
            clipToOutline = true
            addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // Outer padding so the elevation shadow is not clipped by the popup bounds.
        val shadowPad = dp(context, 10)
        val host = FrameLayout(context).apply {
            setPadding(shadowPad, shadowPad / 2, shadowPad, shadowPad * 3 / 2)
            clipToPadding = false
            clipChildren = false
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        card.elevation = dp(context, 8).toFloat()

        val popup = PopupWindow(host, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        popup.isClippingEnabled = true

        var busy = false
        fun addRow(action: MenuAction) {
            val tone = if (action.destructive) context.getColor(R.color.uv_error) else p.foreground
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ripple(context, null, 0, p.ripple)
                isFocusable = action.enabled
                isClickable = action.enabled
                isEnabled = action.enabled
                alpha = if (action.enabled) 1f else 0.42f
                minimumHeight = dp(context, 48)
                setPadding(dp(context, 20), dp(context, 6), dp(context, 20), dp(context, 6))
                contentDescription = if (action.subtitle != null) "${action.title}, ${action.subtitle}" else action.title
                if (action.enabled) setOnClickListener {
                    if (busy) return@setOnClickListener
                    busy = true
                    popup.dismiss()
                    action.onClick()
                }
            }
            // Text only, like the system's own menus: the label carries the meaning, so there is no icon column to scan past.
            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(context).apply {
                text = action.title
                textSize = 15.5f
                setTextColor(tone)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (action.subtitle != null) texts.addView(TextView(context).apply {
                text = action.subtitle
                textSize = 12f
                setTextColor(p.secondary)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            panel.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun addDivider() {
            // Groups are separated by a full-width hairline with air around it, like the system's own menus.
            val divider = View(context).apply { setBackgroundColor(p.hairline) }
            panel.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                setMargins(0, dp(context, 4), 0, dp(context, 4))
            })
        }

        visibleGroups.forEachIndexed { index, group ->
            if (index > 0) addDivider()
            group.forEach { addRow(it) }
        }

        // ---- measurement and placement ----
        // The menu hangs from the three-dot button (the system anchors it, so window offsets, cut-outs and hidden bars cannot throw it
        // off) and always opens *below* it, never over the buttons beside it. If it is taller than the room below it scrolls.
        val visible = android.graphics.Rect()
        anchor.getWindowVisibleDisplayFrame(visible)
        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        val margin = dp(context, 8)
        val maxW = (visible.width() - 2 * margin).coerceAtLeast(dp(context, 120))
        val popupW = minOf(dp(context, 236) + 2 * shadowPad, maxW)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(popupW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        // A button in a toolbar opens the card *below* the toolbar (never over the icons beside the button). A button at the bottom of the
        // screen (the More button of the selection bar) opens it *above* the bar, so the card is not pushed off the screen or over the
        // gesture area. Which of the two is decided by where the button is, not by who asked.
        var barBottom = anchorLoc[1] + anchor.height
        var inToolbar = false
        var up: android.view.ViewParent? = anchor.parent
        while (up != null) {
            if (up is Toolbar) {
                val barLoc = IntArray(2)
                up.getLocationOnScreen(barLoc)
                barBottom = maxOf(barBottom, barLoc[1] + up.height)
                inToolbar = true
                break
            }
            up = up.parent
        }
        val above = !inToolbar && (anchorLoc[1] + anchor.height / 2) > (visible.top + visible.bottom) / 2
        val anchorRight = anchorLoc[0] + anchor.width
        // The card's right edge lines up with the button's, but is never closer to the screen edge than the margin.
        val cardRight = minOf(anchorRight - dp(context, 4), visible.right - margin)
        val xOffset = cardRight - anchorRight + shadowPad
        val placed = if (above) {
            val clearLoc = IntArray(2)
            (clear ?: anchor).getLocationOnScreen(clearLoc)
            MenuPlacement.placeAbove(
                anchorBottom = anchorLoc[1] + anchor.height,
                clearTop = clearLoc[1],
                visibleTop = visible.top,
                measuredHeight = host.measuredHeight,
                bottomPad = shadowPad * 3 / 2,
                gap = dp(context, 6),
                margin = margin,
                minHeight = dp(context, 160)
            )
        } else MenuPlacement.place(
            anchorBottom = anchorLoc[1] + anchor.height,
            barBottom = barBottom,
            visibleBottom = visible.bottom,
            measuredHeight = host.measuredHeight,
            topPad = shadowPad / 2,
            gap = dp(context, 4),
            margin = margin,
            minHeight = dp(context, 160)
        )
        popup.width = popupW
        popup.height = placed.popupHeight
        popup.animationStyle = 0
        host.alpha = 0f
        host.scaleX = 0.96f
        host.scaleY = 0.96f
        host.pivotX = popupW.toFloat() - shadowPad
        host.pivotY = if (above) placed.popupHeight.toFloat() else 0f
        popup.showAsDropDown(anchor, xOffset, placed.yOffsetFromAnchorBottom, Gravity.END)
        // Grows out of the three-dot button it came from: quick, with a soft landing.
        host.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun menuCardBackground(context: Context, p: UvPalette): Drawable = glass(context, 16, Glass.PANEL)

    // ---- Choice dialog ---------------------------------------------------------------------------------

    class ChoiceOption(val label: String, @DrawableRes val iconRes: Int = 0, val detail: String? = null)

    /** Dialog buttons in the accent colour whatever the platform theme resolved to, so a button can never be dark on dark. Call after show(). */
    fun tintButtons(dialog: android.app.AlertDialog) {
        val accent = UvPalette.from(dialog.context).accent
        for (which in intArrayOf(android.app.AlertDialog.BUTTON_POSITIVE, android.app.AlertDialog.BUTTON_NEGATIVE, android.app.AlertDialog.BUTTON_NEUTRAL)) dialog.getButton(which)?.setTextColor(accent)
    }

    /** A themed single-choice dialog: label, optional detail and a check on the chosen one. Picking closes it. */
    fun showChoiceDialog(activity: Activity, title: String, options: List<ChoiceOption>, selected: Int, onPick: (Int) -> Unit) {
        val p = UvPalette.from(activity)
        lateinit var dialog: android.app.AlertDialog
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
        }
        options.forEachIndexed { index, option ->
            val chosen = index == selected
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 54)
                setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 14), dp(activity, 6))
                background = ripple(activity, null, 16, p.ripple)
                isClickable = true
                isFocusable = true
                contentDescription = option.label + if (chosen) ", selected" else ""
                setOnClickListener { dialog.dismiss(); onPick(index) }
            }
            if (option.iconRes != 0) {
                row.addView(ImageView(activity).apply { setImageDrawable(icon(activity, option.iconRes, p.secondary)) },
                    LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply { marginEnd = dp(activity, 16) })
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply { text = option.label; textSize = 16f; setTextColor(p.foreground) })
            if (option.detail != null) texts.addView(TextView(activity).apply { text = option.detail; textSize = 12.5f; setTextColor(p.secondary) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(ImageView(activity).apply {
                setImageDrawable(icon(activity, R.drawable.ic_check, p.accent))
                // A list that is only a menu of actions (nothing selected) has no tick column, so the rows don't end in empty space.
                visibility = if (chosen) View.VISIBLE else if (selected >= 0) View.INVISIBLE else View.GONE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply { marginStart = dp(activity, 12) })
            column.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(column) })
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        tintButtons(dialog)
    }

    class OptionRow(
        val label: String,
        val detail: String? = null,
        @DrawableRes val iconRes: Int = 0,
        /** null = a plain action; true/false = a switch showing its current state. */
        val checked: Boolean? = null,
        val onClick: () -> Unit
    )

    /** A themed list of actions and switches in one dialog. Choosing a row runs it and closes the dialog. */
    fun showOptionsDialog(activity: Activity, title: String, rows: List<OptionRow>) {
        val p = UvPalette.from(activity)
        lateinit var dialog: android.app.AlertDialog
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
        }
        for (row in rows) {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 54)
                setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 14), dp(activity, 6))
                background = ripple(activity, null, 16, p.ripple)
                isClickable = true
                isFocusable = true
                contentDescription = row.label + (row.checked?.let { if (it) ", on" else ", off" } ?: "")
                setOnClickListener { dialog.dismiss(); row.onClick() }
            }
            if (row.iconRes != 0) {
                line.addView(ImageView(activity).apply { setImageDrawable(icon(activity, row.iconRes, p.secondary)) },
                    LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply { marginEnd = dp(activity, 16) })
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply { text = row.label; textSize = 16f; setTextColor(p.foreground) })
            if (row.detail != null) texts.addView(TextView(activity).apply { text = row.detail; textSize = 12.5f; setTextColor(p.secondary) })
            line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.checked?.let { on -> line.addView(switchView(activity, on), LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 28)).apply { marginStart = dp(activity, 12) }) }
            column.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(column) })
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
        tintButtons(dialog)
    }

    /** A display-only switch: a 48x28 pill track with a round knob. On = green track and a dark knob; off = outlined track. */
    fun switchView(context: Context, on: Boolean): View {
        val p = UvPalette.from(context)
        val track = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                if (on) setColor(p.accent) else { setColor(p.pillFill); setStroke(dp(context, 2), p.tertiary) }
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val knob = if (on) 20 else 14
        track.addView(View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) p.onAccent else p.secondary) }
        }, FrameLayout.LayoutParams(dp(context, knob), dp(context, knob), (if (on) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL).apply {
            setMargins(dp(context, if (on) 4 else 6), 0, dp(context, if (on) 4 else 6), 0)
        })
        return track
    }

    // ---- Controls ------------------------------------------------------------------------

    /** Round icon button with a circular ripple. */
    fun iconButton(
        context: Context,
        @DrawableRes iconRes: Int,
        description: String,
        sizeDp: Int = 48,
        iconDp: Int = 24,
        tint: Int = UvPalette.from(context).foreground,
        onClick: () -> Unit
    ): ImageButton {
        return ImageButton(context).apply {
            background = ripple(context, null, sizeDp / 2)
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(tint)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(context, (sizeDp - iconDp) / 2)
            setPadding(pad, pad, pad, pad)
            contentDescription = description
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        }
    }

    /**
     * A round pane of glass with a white glyph, for controls that float over pictures and video (transport buttons, previous / next).
     * It stays legible on any content because the glass carries its own dark fill, and it presses in slightly while touched.
     */
    fun glassIconButton(
        context: Context,
        @DrawableRes iconRes: Int,
        description: String,
        sizeDp: Int = 48,
        iconDp: Int = 24,
        tint: Int = UvPalette.from(context).foreground,
        onClick: () -> Unit
    ): ImageButton = iconButton(context, iconRes, description, sizeDp, iconDp, tint, onClick).apply {
        background = ripple(context, glassDisc(context), sizeDp / 2)
        pressFeedback(this)
    }

    /** A soft press: the control shrinks a touch while a finger is on it and springs back, so glass buttons feel physical, not rigid. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun pressFeedback(view: View, pressedScale: Float = 0.92f) {
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(pressedScale).scaleY(pressedScale).setDuration(90).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
            }
            false
        }
    }

    /** The one filled control: a white disc with a black glyph (play / pause). */
    fun filledRoundButton(
        context: Context,
        @DrawableRes iconRes: Int,
        description: String,
        sizeDp: Int = 68,
        iconDp: Int = 30,
        onClick: () -> Unit
    ): ImageButton {
        return ImageButton(context).apply {
            val p = UvPalette.from(context)
            val disc = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(p.gradientStart, p.gradientEnd)).apply {
                shape = GradientDrawable.OVAL
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            background = RippleDrawable(ColorStateList.valueOf(0x33000000), disc, mask)
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(p.onAccent)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(context, (sizeDp - iconDp) / 2)
            setPadding(pad, pad, pad, pad)
            contentDescription = description
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        }
    }

    /** Text button. primary = white pill with black text; otherwise a glass pill. */
    fun pillButton(context: Context, label: String, primary: Boolean, onClick: () -> Unit): Button {
        val p = UvPalette.from(context)
        return Button(context).apply {
            text = label
            setAllCaps(false)
            textSize = 15f
            typeface = com.personalserver.app.UvFont.medium
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setTextColor(if (primary) p.onAccent else p.foreground)
            background = ripple(context, pillBackground(context, primary), 100, if (primary) 0x33000000 else p.ripple)
            setPadding(dp(context, 24), dp(context, 14), dp(context, 24), dp(context, 14))
            setOnClickListener { onClick() }
            pressFeedback(this, 0.97f)
        }
    }

    /** Small glass chip with centred text, e.g. the playback speed. */
    fun chip(context: Context, label: String, onClick: () -> Unit): TextView {
        val p = UvPalette.from(context)
        return TextView(context).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = com.personalserver.app.UvFont.medium
            setTextColor(p.foreground)
            background = ripple(context, pillBackground(context, false), 100, p.ripple)
            setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
            setOnClickListener { onClick() }
            pressFeedback(this, 0.95f)
        }
    }

    /** Thin white seek bar: 3dp rail, small round thumb. */
    fun styleSeekBar(bar: SeekBar) {
        ContextCompat.getDrawable(bar.context, R.drawable.uv_seek_track)?.let { bar.progressDrawable = it }
        ContextCompat.getDrawable(bar.context, R.drawable.uv_seek_thumb)?.let { bar.thumb = it }
        bar.splitTrack = false
    }

    fun messageView(context: Context, text: String, dark: Boolean): TextView {
        val p = UvPalette.from(context)
        return TextView(context).apply {
            this.text = text
            textSize = 16f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setTextColor(p.secondary)
            setPadding(dp(context, 32), dp(context, 32), dp(context, 32), dp(context, 32))
            background = appBackground(context)
        }
    }

    /** Centered explanation with an optional "Open with another app" way out. */
    fun errorScreen(context: Context, message: String, onOpenWith: (() -> Unit)? = null): View {
        val p = UvPalette.from(context)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = appBackground(context)
            setPadding(dp(context, 32), dp(context, 32), dp(context, 32), dp(context, 32))
        }
        column.addView(TextView(context).apply {
            text = message
            textSize = 16f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setTextColor(p.secondary)
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (onOpenWith != null) {
            column.addView(pillButton(context, "Open with another app", primary = true) { onOpenWith() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 24)
                })
        }
        return column
    }

    /** Spinner with a label, for work that takes more than a moment. */
    fun loadingScreen(context: Context, label: String): View {
        val p = UvPalette.from(context)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = appBackground(context)
        }
        column.addView(android.widget.ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(p.accent)
        }, LinearLayout.LayoutParams(dp(context, 40), dp(context, 40)))
        column.addView(TextView(context).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(p.secondary)
            setPadding(0, dp(context, 14), 0, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return column
    }

    // ---- Problem screen ------------------------------------------------------------------------------

    /** One button on a [problemScreen]. */
    class ProblemAction(val label: String, val primary: Boolean = false, val onClick: () -> Unit)

    /** A quiet text-only button with a 48dp touch target (secondary actions such as "Details"). */
    fun textButton(context: Context, label: String, onClick: () -> Unit): TextView {
        val p = UvPalette.from(context)
        return TextView(context).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            typeface = com.personalserver.app.UvFont.medium
            setTextColor(p.link)
            minHeight = dp(context, 48)
            minimumHeight = dp(context, 48)
            background = ripple(context, null, 24, p.ripple)
            setPadding(dp(context, 16), 0, dp(context, 16), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * The one failure screen: an icon, a plain-language title and explanation, the ways out as buttons (the first primary one is the
     * recommended next step) and, only on request, technical [details]. Never shows a stack trace. [details] must already be redacted.
     */
    fun problemScreen(
        context: Context,
        title: String,
        message: String,
        actions: List<ProblemAction>,
        details: String? = null,
        @DrawableRes iconRes: Int = R.drawable.ic_info
    ): View {
        val p = UvPalette.from(context)
        val buttonWidth = minOf(dp(context, 360), context.resources.displayMetrics.widthPixels - dp(context, 48))
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 24))
        }
        column.addView(ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(p.secondary)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(p.surfaceRaised) }
            setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(context, 64), dp(context, 64)).apply { bottomMargin = dp(context, 20) })
        column.addView(TextView(context).apply {
            text = title
            textSize = 20f
            gravity = Gravity.CENTER
            typeface = com.personalserver.app.UvFont.medium
            setTextColor(p.foreground)
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(buttonWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(TextView(context).apply {
            text = message
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setTextColor(p.secondary)
        }, LinearLayout.LayoutParams(buttonWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 8) })
        for (action in actions) {
            column.addView(pillButton(context, action.label, action.primary) { action.onClick() },
                LinearLayout.LayoutParams(buttonWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 12) })
        }
        if (!details.isNullOrBlank()) {
            val detailView = TextView(context).apply {
                text = details
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(p.secondary)
                setTextIsSelectable(true)
                background = glassBackground(context, 12)
                setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
                visibility = View.GONE
            }
            lateinit var toggle: TextView
            toggle = textButton(context, "Show details") {
                val show = detailView.visibility != View.VISIBLE
                detailView.visibility = if (show) View.VISIBLE else View.GONE
                toggle.text = if (show) "Hide details" else "Show details"
            }
            column.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 8) })
            column.addView(detailView, LinearLayout.LayoutParams(buttonWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 4) })
        }
        return ScrollView(context).apply {
            isFillViewport = true
            background = appBackground(context)
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // The text and buttons are as wide as the window allows (not the screen), so a floating or split window never clips them.
            addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val width = minOf(dp(context, 360), right - left - dp(context, 48)).coerceAtLeast(dp(context, 160))
                for (i in 0 until column.childCount) {
                    val child = column.getChildAt(i)
                    val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
                    if (lp.width > 0 && lp.width != width && lp.width != dp(context, 64)) { lp.width = width; child.layoutParams = lp }
                }
            }
        }
    }
}
