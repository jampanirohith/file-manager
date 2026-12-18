package com.filemanager.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

/** The colours of the one appearance (Obsidian Glass). Built from the resource colours so XML and code can never disagree. */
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
    val quote: Int, val inlineCodeBg: Int, val codeGutter: Int, val tableHeader: Int, val tableHit: Int, val searchHit: Int,
    /** Glass: [glassFloat] over media, [glassPanel] for menus / sheets / dialogs, and the faint top sheen drawn over either. */
    val glassFloat: Int, val glassPanel: Int, val sheenTop: Int, val sheenBottom: Int
) {
    companion object {
        /** Used before any activity exists (services, notifications): the dark identity. */
        val FALLBACK_DARK = UvPalette(
            true,
            0xFF000000.toInt(),
            0xFF000000.toInt(),
            0xFF1A1A1A.toInt(),
            0xFF242424.toInt(),
            0xFF000000.toInt(),
            0xFF000000.toInt(),
            0xFF000000.toInt(),
            0xFFEDEDED.toInt(),
            0xFF9B9B9B.toInt(),
            0xFF7A7A7A.toInt(),
            0xFF0DDC96.toInt(),
            0xFF00281A.toInt(),
            0xFF0DDC96.toInt(),
            0xFF2FE6A8.toInt(),
            0x14FFFFFF.toInt(),
            0x14FFFFFF.toInt(),
            0x1AFFFFFF.toInt(),
            0x0FFFFFFF.toInt(),
            0x0FFFFFFF.toInt(),
            0x17FFFFFF.toInt(),
            0x17FFFFFF.toInt(),
            0x26FFFFFF.toInt(),
            0x26FFFFFF.toInt(),
            0xFF1A1A1A.toInt(),
            0x660DDC96.toInt(),
            0xFF0DDC96.toInt(),
            0xFF4FEBB8.toInt(),
            0x660DDC96.toInt(),
            0x260DDC96.toInt(),
            0xFF000000.toInt(),
            0xFF1A1A1A.toInt(),
            0xFF0F4A36.toInt(),
            0x66FFD54F.toInt(),
            0xE6101010.toInt(),
            0xFF1A1A1A.toInt(),
            0x00FFFFFF.toInt(),
            0x00FFFFFF.toInt()
        )

        fun from(context: Context): UvPalette {
            fun c(res: Int) = context.getColor(res)
            return UvPalette(
                true,
                c(R.color.uv_background), c(R.color.uv_surface), c(R.color.uv_surface_raised), c(R.color.uv_surface_high),
                c(R.color.uv_stage), c(R.color.uv_pdf_backdrop), c(R.color.uv_bar),
                c(R.color.uv_on_surface), c(R.color.uv_on_surface_variant), c(R.color.uv_on_surface_tertiary),
                c(R.color.uv_primary), c(R.color.uv_on_primary), c(R.color.uv_secondary), c(R.color.uv_link),
                c(R.color.uv_hairline), c(R.color.uv_glass_stroke), c(R.color.uv_glass_stroke_raised),
                c(R.color.uv_glass_top), c(R.color.uv_glass_bottom), c(R.color.uv_glass_top_raised), c(R.color.uv_glass_bottom_raised),
                c(R.color.uv_pill_fill), c(R.color.uv_ripple), c(R.color.uv_menu_surface), c(R.color.uv_selection),
                c(R.color.uv_gradient_start), c(R.color.uv_gradient_end),
                c(R.color.uv_quote), c(R.color.uv_inline_code_bg), c(R.color.uv_code_gutter), c(R.color.uv_table_header), c(R.color.uv_table_hit), c(R.color.uv_search_hit),
                c(R.color.uv_glass_float), c(R.color.uv_glass_panel), c(R.color.uv_glass_sheen_top), c(R.color.uv_glass_sheen_bottom)
            )
        }
    }
}

/**
 * The one theme. Obsidian Glass is the only appearance: there is no light variant, no "follow system" and nothing to switch, so every
 * screen, dialog, menu and notification looks the same. [palette] is the resolved colour set (kept for code that draws outside a
 * Context); [install] pins AppCompat to night so platform widgets (dialogs, text selection, scroll glow) resolve dark too.
 */
object UvTheme {
    @Volatile var palette: UvPalette = UvPalette.FALLBACK_DARK
        private set

    val dark: Boolean get() = true

    /**
     * True when the colours this install resolves are not the ones this version ships. That only happens when files of an older version
     * are still in the project (typically res/values-night from before 3.1, which the always-night app would pick up), so it is reported
     * in Diagnostics and the log rather than left to look like a design fault.
     */
    fun looksStale(context: Context): Boolean {
        val now = UvPalette.from(context); val shipped = UvPalette.FALLBACK_DARK
        return now.accent != shipped.accent || now.onAccent != shipped.onAccent || now.surfaceRaised != shipped.surfaceRaised || now.surface != shipped.surface
    }

    /** Re-reads the palette the activity's resources resolve to. Cheap; called on create and resume. */
    fun refresh(activity: Activity) {
        palette = UvPalette.from(activity)
    }

    fun install(app: Application) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // Before the activity inflates anything, so the text it builds is sized from the capped scale (API 29 and later; API 28 gets it in onActivityCreated).
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = FontScale.apply(activity)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) { FontScale.apply(activity); refresh(activity) }
            override fun onActivityResumed(activity: Activity) { FontScale.apply(activity); refresh(activity) }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}

/**
 * The system's "Font size" setting can go up to twice the normal size, which pushes the fixed-height rows, tiles and bars of this app
 * out of shape. Text follows the setting up to [MAX] times the normal size (the system's "Large" and a bit more) and no further, so every
 * screen keeps the same proportions on every phone and tablet.
 */
object FontScale {
    const val MAX = 1.2f
    const val MIN = 0.85f

    /** The scale text is drawn with for a system setting of [system]. */
    fun capped(system: Float): Float = if (system.isNaN()) 1f else system.coerceIn(MIN, MAX)

    fun apply(activity: Activity) {
        val resources = activity.resources
        val config = resources.configuration
        val wanted = capped(config.fontScale)
        if (wanted == config.fontScale) return
        val fixed = android.content.res.Configuration(config).also { it.fontScale = wanted }
        @Suppress("DEPRECATION")
        resources.updateConfiguration(fixed, resources.displayMetrics)
    }
}

class UvApp : Application() {
    /**
     * In a debuggable build, file, database and network work on the main thread is written to the log ("StrictMode"), so a screen that
     * freezes while a storage loads can be found from a logcat instead of guessed at. Does nothing in a release build.
     */
    private fun watchMainThread() {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        try {
            android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls().penaltyLog().build())
        } catch (_: Exception) { }
    }

    override fun onCreate() {
        super.onCreate()
        UvTheme.install(this)
        UvFont.install(this)
        watchMainThread()
        ViewerStateStore.init(this)
        if (UvTheme.looksStale(this)) com.filemanager.app.hub.Diag.log("theme", "the colours in use are not this version's: old files in res/values-night are overriding them")
    }
}
