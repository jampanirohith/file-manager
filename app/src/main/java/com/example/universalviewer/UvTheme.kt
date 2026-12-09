package com.example.universalviewer

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

/** The colours of one appearance. Built from the resource colours so XML and code can never disagree. */
class UvPalette(
    val dark: Boolean,
    val background: Int, val surface: Int, val surfaceRaised: Int, val surfaceHigh: Int,
    val stage: Int, val pdfBackdrop: Int, val bar: Int,
    val foreground: Int, val secondary: Int, val tertiary: Int,
    val accent: Int, val onAccent: Int, val accentAlt: Int, val link: Int,
    val hairline: Int, val glassStroke: Int, val glassStrokeRaised: Int,
    val glassTop: Int, val glassBottom: Int, val glassTopRaised: Int, val glassBottomRaised: Int,
    val pillFill: Int, val ripple: Int, val menuSurface: Int, val selection: Int,
    val gradientStart: Int, val gradientEnd: Int,
    val quote: Int, val inlineCodeBg: Int, val codeGutter: Int, val tableHeader: Int, val tableHit: Int, val searchHit: Int
) {
    companion object {
        /** Used before any activity exists (services, notifications): the dark identity. */
        val FALLBACK_DARK = UvPalette(
            true,
            0xFF000000.toInt(),
            0xFF0B0B0B.toInt(),
            0xFF161616.toInt(),
            0xFF212121.toInt(),
            0xFF000000.toInt(),
            0xFF0B0B0B.toInt(),
            0xFF000000.toInt(),
            0xFFEDEDED.toInt(),
            0xFFA8A8A8.toInt(),
            0xFF7C7C7C.toInt(),
            0xFFBB86FC.toInt(),
            0xFF1F0A3D.toInt(),
            0xFF5EEAD4.toInt(),
            0xFF8FE9D8.toInt(),
            0x14FFFFFF.toInt(),
            0x14FFFFFF.toInt(),
            0x1FFFFFFF.toInt(),
            0x0FFFFFFF.toInt(),
            0x0FFFFFFF.toInt(),
            0x17FFFFFF.toInt(),
            0x17FFFFFF.toInt(),
            0x1AFFFFFF.toInt(),
            0x26FFFFFF.toInt(),
            0xFF1C1C1E.toInt(),
            0x66BB86FC.toInt(),
            0xFFBB86FC.toInt(),
            0xFFBB86FC.toInt(),
            0x66BB86FC.toInt(),
            0x26BB86FC.toInt(),
            0xFF0B0B0B.toInt(),
            0xFF161616.toInt(),
            0xFF38244F.toInt(),
            0x66FFD54F.toInt()
        )

        fun from(context: Context): UvPalette {
            fun c(res: Int) = context.getColor(res)
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            return UvPalette(
                night,
                c(R.color.uv_background), c(R.color.uv_surface), c(R.color.uv_surface_raised), c(R.color.uv_surface_high),
                c(R.color.uv_stage), c(R.color.uv_pdf_backdrop), c(R.color.uv_bar),
                c(R.color.uv_on_surface), c(R.color.uv_on_surface_variant), c(R.color.uv_on_surface_tertiary),
                c(R.color.uv_primary), c(R.color.uv_on_primary), c(R.color.uv_secondary), c(R.color.uv_link),
                c(R.color.uv_hairline), c(R.color.uv_glass_stroke), c(R.color.uv_glass_stroke_raised),
                c(R.color.uv_glass_top), c(R.color.uv_glass_bottom), c(R.color.uv_glass_top_raised), c(R.color.uv_glass_bottom_raised),
                c(R.color.uv_pill_fill), c(R.color.uv_ripple), c(R.color.uv_menu_surface), c(R.color.uv_selection),
                c(R.color.uv_gradient_start), c(R.color.uv_gradient_end),
                c(R.color.uv_quote), c(R.color.uv_inline_code_bg), c(R.color.uv_code_gutter), c(R.color.uv_table_header), c(R.color.uv_table_hit), c(R.color.uv_search_hit)
            )
        }
    }
}

/**
 * Appearance: Dark (Obsidian Glass), Light (its neutral companion) or Follow system. The choice is stored privately and applied
 * through AppCompatDelegate, so resources, dialogs and system bars all resolve consistently. Changing it recreates open
 * screens, which restore their own reading position; nothing about the open document is reset.
 *
 * Image and video content surfaces may remain black where that improves media presentation, but all app chrome
 * resolves from the user's active appearance. [refresh] reads the palette resolved by each activity's resources.
 */
object UvTheme {
    const val MODE_SYSTEM = 0
    const val MODE_LIGHT = 1
    const val MODE_DARK = 2

    private const val PREFS = "universal_viewer_state_v1"
    private const val KEY = "theme_mode"

    @Volatile var palette: UvPalette = UvPalette.FALLBACK_DARK
        private set

    val dark: Boolean get() = palette.dark

    fun mode(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, MODE_SYSTEM).coerceIn(MODE_SYSTEM, MODE_DARK)

    fun nightModeFor(mode: Int): Int = when (mode) {
        MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    fun applySaved(context: Context) {
        AppCompatDelegate.setDefaultNightMode(nightModeFor(mode(context)))
    }

    fun setMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, mode.coerceIn(MODE_SYSTEM, MODE_DARK)).apply()
        AppCompatDelegate.setDefaultNightMode(nightModeFor(mode))
    }

    /** Re-reads the palette the activity's resources resolve to. Cheap; called on create and resume. */
    fun refresh(activity: Activity) {
        palette = UvPalette.from(activity)
    }

    fun modeLabel(mode: Int): String = when (mode) {
        MODE_LIGHT -> "Light"
        MODE_DARK -> "Dark"
        else -> "Follow system"
    }

    fun showChooser(activity: Activity) {
        val current = mode(activity)
        ViewerUi.showChoiceDialog(
            activity, "Appearance",
            listOf(
                ViewerUi.ChoiceOption("Follow system", R.drawable.ic_settings, "Matches your device"),
                ViewerUi.ChoiceOption("Light", R.drawable.ic_image, "Neutral off-white"),
                ViewerUi.ChoiceOption("Dark", R.drawable.ic_moon, "Obsidian black")
            ),
            current
        ) { which -> if (which != mode(activity)) setMode(activity, which) }
    }

    fun install(app: Application) {
        applySaved(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = refresh(activity)
            override fun onActivityResumed(activity: Activity) = refresh(activity)
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}

class UvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        UvTheme.install(this)
        ViewerStateStore.init(this)
    }
}
