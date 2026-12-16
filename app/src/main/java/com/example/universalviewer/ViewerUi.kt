package com.example.universalviewer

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
import android.os.Build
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
 * Obsidian Glass: the one visual system shared by every viewer.
 *
 * Neutral obsidian black in dark, a matching neutral off-white in light, violet accent, no blue. All controls resolve
 * their colours from the hosting Activity's themed resources; shapes and widgets live here.
 */
object ViewerUi {

    private fun dp(context: Context, value: Int): Int = ViewerUtils.dp(context, value)

    // ---- Surfaces ------------------------------------------------------------------------

    fun root(context: Context, dark: Boolean): LinearLayout {
        // Resolve the per-activity light/dark resources before any palette-backed view is created.
        (context as? Activity)?.let { UvTheme.refresh(it) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = appBackground(context)
            clipToPadding = false
        }
    }

    /** The flat canvas of the active appearance: obsidian black in dark, neutral off-white in light. */
    fun appBackground(context: Context): GradientDrawable =
        GradientDrawable().apply { setColor(UvPalette.from(context).background) }

    /** A flat rounded panel in a solid surface colour (system-app style: no gradient, no outline). */
    fun glassBackground(context: Context, radiusDp: Int = 18, raised: Boolean = false): GradientDrawable {
        val p = UvPalette.from(context)
        return GradientDrawable().apply {
            setColor(if (raised) p.surfaceRaised else p.surface)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    /** Floating control surface that stays readable over media in both appearances. */
    fun overlayBackground(context: Context, radiusDp: Int = 24): GradientDrawable {
        val p = UvPalette.from(context)
        return GradientDrawable().apply {
            setColor(if (p.dark) 0xCC1C1C1E.toInt() else withAlpha(p.surface, 0xEE))
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    /** Fully rounded button/chip. Filled = violet-to-cyan accent (primary), otherwise glass. */
    fun pillBackground(context: Context, filled: Boolean): GradientDrawable {
        val p = UvPalette.from(context)
        return if (filled) {
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(p.gradientStart, p.gradientEnd)).apply {
                cornerRadius = dp(context, 100).toFloat()
            }
        } else {
            GradientDrawable().apply {
                cornerRadius = dp(context, 100).toFloat()
                setColor(p.pillFill)
            }
        }
    }

    /** Top bar: one solid colour, no divider, like a system app. */
    private fun barBackground(context: Context): Drawable = ColorDrawable(UvPalette.from(context).bar)

    /** Theme-matched fade used behind floating toolbars over images and video. */
    fun scrimBackground(context: Context): GradientDrawable {
        val bg = UvPalette.from(context).background
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(withAlpha(bg, 0xF0), withAlpha(bg, 0x00))
        )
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
        // Dark icons on the light appearance, light icons on the dark one, so the clock and gesture bar stay legible.
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !UvTheme.dark
        controller.isAppearanceLightNavigationBars = !UvTheme.dark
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

        val fileActions = buildList {
            // Fixed order everywhere: Share, Save to Downloads, Open with another app, File information.
            if (onShare != null) add(MenuAction("share", "Share", R.drawable.ic_share, MenuGroup.FILE, onClick = onShare))
            if (onSaveToDownloads != null) add(MenuAction("save", "Save to Downloads", R.drawable.ic_download, MenuGroup.FILE, onClick = onSaveToDownloads))
            if (onOpenWith != null) add(MenuAction("open_with", "Open with another app", R.drawable.ic_open, MenuGroup.FILE, onClick = onOpenWith))
            if (onInfo != null) add(MenuAction("info", "File information", R.drawable.ic_info, MenuGroup.FILE, onClick = onInfo))
        }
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

    fun addAction(toolbar: Toolbar, title: String, @DrawableRes iconRes: Int, action: () -> Unit) {
        val item = toolbar.menu.add(title)
        icon(toolbar.context, iconRes)?.let { item.setIcon(it) }
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        item.setOnMenuItemClickListener { action(); true }
    }

    // ---- Overflow menu -------------------------------------------------------------------------------

    /**
     * The one overflow menu every viewer uses: a compact obsidian glass panel with an icon on every row, a stable icon
     * gutter, and three groups in a fixed order (file actions, viewer-specific actions, appearance). Its size is measured
     * for real (never estimated), it is kept inside the actual window after insets (split screen, floating window,
     * landscape phone) and it flips above the anchor or scrolls when there is not enough room.
     */
    private fun showMoreMenu(context: Context, anchor: View, all: List<MenuAction>) {
        (context as? Activity)?.let { UvTheme.refresh(it) }
        val p = UvPalette.from(context)
        val activity = context as? Activity
        val groups = ArrayList<List<MenuAction>>()
        val seen = HashSet<String>()
        fun unique(list: List<MenuAction>) = list.filter { seen.add(it.id) }
        groups += unique(all.filter { it.group == MenuGroup.FILE })
        groups += unique(all.filter { it.group == MenuGroup.VIEWER })
        val appearance = if (activity != null) listOf(
            MenuAction("appearance", "Appearance", R.drawable.ic_moon, MenuGroup.APPEARANCE,
                subtitle = UvTheme.modeLabel(UvTheme.mode(context))) { UvTheme.showChooser(activity) }
        ) else emptyList()
        groups += appearance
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
        card.elevation = dp(context, 10).toFloat()

        val popup = PopupWindow(host, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        popup.isClippingEnabled = true

        var busy = false
        fun addRow(action: MenuAction) {
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ripple(context, null, 0, p.ripple)
                isFocusable = action.enabled
                isClickable = action.enabled
                isEnabled = action.enabled
                alpha = if (action.enabled) 1f else 0.42f
                minimumHeight = dp(context, 48)
                setPadding(dp(context, 14), dp(context, 6), dp(context, 18), dp(context, 6))
                contentDescription = if (action.subtitle != null) "${action.title}, ${action.subtitle}" else action.title
                if (action.enabled) setOnClickListener {
                    if (busy) return@setOnClickListener
                    busy = true
                    popup.dismiss()
                    action.onClick()
                }
            }
            // Stable 32dp slot for the icon: labels line up on every row.
            val chip = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                }
            }
            chip.addView(ImageView(context).apply {
                setImageDrawable(icon(context, action.iconRes, p.foreground))
            }, FrameLayout.LayoutParams(dp(context, 18), dp(context, 18), Gravity.CENTER))
            line.addView(chip, LinearLayout.LayoutParams(dp(context, 32), dp(context, 32)).apply { marginEnd = dp(context, 14) })

            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(context).apply {
                text = action.title
                textSize = 15f
                setTextColor(p.foreground)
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
            val divider = View(context).apply { setBackgroundColor(p.hairline) }
            panel.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                setMargins(dp(context, 62), dp(context, 4), dp(context, 16), dp(context, 4))
            })
        }

        visibleGroups.forEachIndexed { index, group ->
            if (index > 0) addDivider()
            group.forEach { addRow(it) }
        }

        // ---- real measurement and placement inside the actual window ----
        val root = anchor.rootView
        val windowW = root.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val windowH = root.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val margin = dp(context, 8)
        val maxW = (windowW - 2 * margin).coerceAtLeast(dp(context, 120))
        val desired = dp(context, 264) + 2 * shadowPad
        val popupW = minOf(desired, maxW)
        val anchorLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        val insetBottom = bottomInset(anchor)
        val belowY = anchorLoc[1] + anchor.height - dp(context, 6)
        val spaceBelow = windowH - insetBottom - belowY - margin
        val spaceAbove = anchorLoc[1] - margin
        // Measure at the final width with an unbounded height to learn the true content height.
        host.measure(
            View.MeasureSpec.makeMeasureSpec(popupW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val contentH = host.measuredHeight
        val placeAbove = contentH > spaceBelow && spaceAbove > spaceBelow
        val room = if (placeAbove) spaceAbove else spaceBelow
        val popupH = minOf(contentH, room.coerceAtLeast(dp(context, 96)))
        popup.width = popupW
        popup.height = popupH
        val rightEdge = anchorLoc[0] + anchor.width + dp(context, 4) + shadowPad
        val x = (rightEdge - popupW).coerceIn(0, (windowW - popupW).coerceAtLeast(0))
        val y = if (placeAbove) (anchorLoc[1] - popupH + dp(context, 6)).coerceAtLeast(0) else belowY
        host.alpha = 0f
        host.scaleX = 0.92f
        host.scaleY = 0.92f
        host.pivotX = popupW.toFloat()
        host.pivotY = if (placeAbove) popupH.toFloat() else 0f
        popup.showAtLocation(root, Gravity.NO_GRAVITY, x, y)
        host.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(130).start()
    }

    private fun menuCardBackground(context: Context, p: UvPalette): GradientDrawable =
        GradientDrawable().apply {
            setColor(p.menuSurface)
            cornerRadius = dp(context, 16).toFloat()
        }

    private fun bottomInset(view: View): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = view.rootWindowInsets ?: return 0
            return insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime()).bottom
        }
        @Suppress("DEPRECATION")
        return view.rootWindowInsets?.systemWindowInsetBottom ?: 0
    }

    // ---- Choice dialog ---------------------------------------------------------------------------------

    class ChoiceOption(val label: String, @DrawableRes val iconRes: Int = 0, val detail: String? = null)

    /** A themed single-choice dialog: icon chip, label, optional detail and a radio marker. Picking closes it. */
    fun showChoiceDialog(activity: Activity, title: String, options: List<ChoiceOption>, selected: Int, onPick: (Int) -> Unit) {
        val p = UvPalette.from(activity)
        lateinit var dialog: android.app.AlertDialog
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
        }
        options.forEachIndexed { index, option ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 56)
                setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 14), dp(activity, 6))
                background = ripple(activity, if (index == selected) GradientDrawable().apply {
                    setColor(p.pillFill); cornerRadius = dp(activity, 14).toFloat()
                } else null, 14, p.ripple)
                isClickable = true
                isFocusable = true
                contentDescription = option.label + if (index == selected) ", selected" else ""
                setOnClickListener { dialog.dismiss(); onPick(index) }
            }
            if (option.iconRes != 0) {
                val chip = FrameLayout(activity).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) }
                }
                chip.addView(ImageView(activity).apply { setImageDrawable(icon(activity, option.iconRes, p.foreground)) },
                    FrameLayout.LayoutParams(dp(activity, 20), dp(activity, 20), Gravity.CENTER))
                row.addView(chip, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)).apply { marginEnd = dp(activity, 14) })
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply { text = option.label; textSize = 16f; setTextColor(p.foreground) })
            if (option.detail != null) texts.addView(TextView(activity).apply { text = option.detail; textSize = 12.5f; setTextColor(p.secondary) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (index == selected) setColor(p.accent) else { setColor(Color.TRANSPARENT); setStroke(dp(activity, 2), p.tertiary) }
                }
            }, LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18)))
            column.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(column) })
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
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
                minimumHeight = dp(activity, 56)
                setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 14), dp(activity, 6))
                background = ripple(activity, null, 14, p.ripple)
                isClickable = true
                isFocusable = true
                contentDescription = row.label + (row.checked?.let { if (it) ", on" else ", off" } ?: "")
                setOnClickListener { dialog.dismiss(); row.onClick() }
            }
            if (row.iconRes != 0) {
                val chip = FrameLayout(activity).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) } }
                chip.addView(ImageView(activity).apply { setImageDrawable(icon(activity, row.iconRes, p.foreground)) },
                    FrameLayout.LayoutParams(dp(activity, 20), dp(activity, 20), Gravity.CENTER))
                line.addView(chip, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)).apply { marginEnd = dp(activity, 14) })
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply { text = row.label; textSize = 16f; setTextColor(p.foreground) })
            if (row.detail != null) texts.addView(TextView(activity).apply { text = row.detail; textSize = 12.5f; setTextColor(p.secondary) })
            line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.checked?.let { on ->
                // A small switch: pill track with a round knob.
                val track = FrameLayout(activity).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(activity, 12).toFloat()
                        if (on) setColor(p.accent) else { setColor(Color.TRANSPARENT); setStroke(dp(activity, 2), p.tertiary) }
                    }
                }
                track.addView(View(activity).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) p.onAccent else p.tertiary) }
                }, FrameLayout.LayoutParams(dp(activity, 14), dp(activity, 14), (if (on) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL).apply {
                    setMargins(dp(activity, 4), 0, dp(activity, 4), 0)
                })
                line.addView(track, LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 24)).apply { marginStart = dp(activity, 8) })
            }
            column.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(column) })
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setTextColor(if (primary) p.onAccent else p.foreground)
            background = ripple(context, pillBackground(context, primary), 100, if (primary) 0x33000000 else p.ripple)
            setPadding(dp(context, 24), dp(context, 14), dp(context, 24), dp(context, 14))
            setOnClickListener { onClick() }
        }
    }

    /** Small glass chip with centred text, e.g. the playback speed. */
    fun chip(context: Context, label: String, onClick: () -> Unit): TextView {
        val p = UvPalette.from(context)
        return TextView(context).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(p.foreground)
            background = ripple(context, pillBackground(context, false), 100, p.ripple)
            setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
            setOnClickListener { onClick() }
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
        }
    }
}
