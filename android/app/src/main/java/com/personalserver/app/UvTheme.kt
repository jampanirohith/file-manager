package com.personalserver.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate
import com.personalserver.app.storage.DisplaySize
import com.personalserver.app.storage.ThemeChoice

/** The colours of the appearance in use (Obsidian Glass, dark or light). Built from the resource colours so XML and code can never disagree. */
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
    val glassFloat: Int, val glassPanel: Int, val sheenTop: Int, val sheenBottom: Int,
    /** Text and icons that report a problem; darker on the light appearance so they read on white. */
    val error: Int = 0xFFFF8A80.toInt()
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

        /** The light appearance, as a constant for code that draws outside a Context. Must equal values-notnight/colors.xml (a unit test checks it). */
        val FALLBACK_LIGHT = UvPalette(
            false,
            0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFFF1F3F4.toInt(), 0xFFE6E9EB.toInt(),
            0xFFF7F8F9.toInt(), 0xFFE3E6E8.toInt(), 0xFFFFFFFF.toInt(),
            0xFF1A1C1B.toInt(), 0xFF5C605E.toInt(), 0xFF666A68.toInt(),
            0xFF007A52.toInt(), 0xFFFFFFFF.toInt(), 0xFF007A52.toInt(), 0xFF00704A.toInt(),
            0x14000000, 0x14000000, 0x1A000000,
            0x0A000000, 0x0A000000, 0x10000000, 0x10000000,
            0x14000000, 0x1F000000, 0xFFFFFFFF.toInt(), 0x3300875A,
            0xFF007A52.toInt(), 0xFF00875A.toInt(),
            0x6600875A, 0x1F00875A, 0xFFF1F3F4.toInt(), 0xFFF1F3F4.toInt(), 0xFFCFF5E6.toInt(), 0x66FFC107,
            0xF2FFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0x00FFFFFF, 0x00FFFFFF,
            0xFFB3261E.toInt()
        )

        /** Whether a context resolves day or night resources. An undefined mode resolves to values/ (the dark palette). */
        fun isDark(context: Context): Boolean =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO

        fun from(context: Context): UvPalette {
            fun c(res: Int) = context.getColor(res)
            return UvPalette(
                isDark(context),
                c(R.color.uv_background), c(R.color.uv_surface), c(R.color.uv_surface_raised), c(R.color.uv_surface_high),
                c(R.color.uv_stage), c(R.color.uv_pdf_backdrop), c(R.color.uv_bar),
                c(R.color.uv_on_surface), c(R.color.uv_on_surface_variant), c(R.color.uv_on_surface_tertiary),
                c(R.color.uv_primary), c(R.color.uv_on_primary), c(R.color.uv_secondary), c(R.color.uv_link),
                c(R.color.uv_hairline), c(R.color.uv_glass_stroke), c(R.color.uv_glass_stroke_raised),
                c(R.color.uv_glass_top), c(R.color.uv_glass_bottom), c(R.color.uv_glass_top_raised), c(R.color.uv_glass_bottom_raised),
                c(R.color.uv_pill_fill), c(R.color.uv_ripple), c(R.color.uv_menu_surface), c(R.color.uv_selection),
                c(R.color.uv_gradient_start), c(R.color.uv_gradient_end),
                c(R.color.uv_quote), c(R.color.uv_inline_code_bg), c(R.color.uv_code_gutter), c(R.color.uv_table_header), c(R.color.uv_table_hit), c(R.color.uv_search_hit),
                c(R.color.uv_glass_float), c(R.color.uv_glass_panel), c(R.color.uv_glass_sheen_top), c(R.color.uv_glass_sheen_bottom),
                c(R.color.uv_error)
            )
        }
    }
}

/**
 * The theme: Obsidian Glass in two appearances, dark (the default) and light, chosen in Settings, Appearance (Dark, Light or System).
 * AppCompat applies the choice to every screen, dialog and menu (day mode resolves values-notnight/colors.xml, night mode values/colors.xml)
 * and recreates the screens that are open when it changes. [palette] is the resolved colour set for code that draws without an activity at
 * hand; it is set from the stored choice before the first screen is built and refreshed with every activity.
 */
object UvTheme {
    @Volatile var palette: UvPalette = UvPalette.FALLBACK_DARK
        private set

    val dark: Boolean get() = palette.dark

    /** What AppCompat should do for [choice]. */
    fun nightMode(choice: ThemeChoice): Int = when (choice) {
        ThemeChoice.DARK -> AppCompatDelegate.MODE_NIGHT_YES
        ThemeChoice.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        ThemeChoice.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /** Whether the appearance for [choice] is dark, given whether the phone itself is in night mode. Pure; unit tested. */
    fun resolvesDark(choice: ThemeChoice, systemDark: Boolean): Boolean = when (choice) {
        ThemeChoice.DARK -> true
        ThemeChoice.LIGHT -> false
        ThemeChoice.SYSTEM -> systemDark
    }

    /**
     * True when the colours this install resolves are not the ones this version ships. That only happens when files of an older version
     * are still in the project (typically a res/values-night from an older project, which would override the real palette), so it is reported
     * in Diagnostics and the log rather than left to look like a design fault.
     */
    fun looksStale(context: Context): Boolean {
        val now = UvPalette.from(context); val shipped = if (now.dark) UvPalette.FALLBACK_DARK else UvPalette.FALLBACK_LIGHT
        return now.accent != shipped.accent || now.onAccent != shipped.onAccent || now.surfaceRaised != shipped.surfaceRaised || now.surface != shipped.surface
    }

    /** Re-reads the palette the activity's resources resolve to. Cheap; called on create and resume. */
    fun refresh(activity: Activity) {
        palette = UvPalette.from(activity)
    }

    /** The palette [choice] will resolve to, for the moment before an activity exists in that appearance. */
    private fun paletteFor(app: Context, choice: ThemeChoice): UvPalette {
        val systemDark = (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val config = Configuration(app.resources.configuration)
        val night = if (resolvesDark(choice, systemDark)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        return try { UvPalette.from(app.createConfigurationContext(config)) }
        catch (_: Exception) { if (night == Configuration.UI_MODE_NIGHT_YES) UvPalette.FALLBACK_DARK else UvPalette.FALLBACK_LIGHT }
    }

    /** The stored choice, read straight from the settings file so it is known before the services start. */
    fun storedChoice(app: Context): ThemeChoice =
        ThemeChoice.parse(app.getSharedPreferences("personal_server", Context.MODE_PRIVATE).getString(ThemeChoice.KEY, null))

    /** Applies [choice] now: every open screen is recreated in the new appearance. The caller stores it in the settings. */
    fun apply(app: Context, choice: ThemeChoice) {
        palette = paletteFor(app, choice)
        AppCompatDelegate.setDefaultNightMode(nightMode(choice))
    }

    fun install(app: Application) {
        FontScale.load(app)
        val choice = storedChoice(app)
        palette = paletteFor(app, choice)
        AppCompatDelegate.setDefaultNightMode(nightMode(choice))
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // Before the activity inflates anything, so the text it builds is sized from the capped scale and drawn in the right appearance
            // (API 29 and later; API 28 gets both in onActivityCreated, and the palette is already right from the stored choice).
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) { FontScale.apply(activity); refresh(activity) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                FontScale.remember(activity); FontScale.apply(activity); refresh(activity)
                // A turn of the screen or a resize hands the screen the phone's own density again: it is put back at once, before the screen lays itself out.
                activity.registerComponentCallbacks(object : android.content.ComponentCallbacks {
                    override fun onConfigurationChanged(newConfig: Configuration) { FontScale.apply(activity) }
                    @Deprecated("Not used") override fun onLowMemory() {}
                })
            }
            override fun onActivityResumed(activity: Activity) { FontScale.apply(activity); refresh(activity) }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) { FontScale.forget(activity) }
        })
    }
}

/**
 * What size the app is drawn at, in two parts.
 *
 * The system's "Font size" setting can go up to twice the normal size, which pushes the fixed-height rows, tiles and bars of this app
 * out of shape. Text follows the setting up to [MAX] times the normal size (the system's "Large" and a bit more) and no further, so every
 * screen keeps the same proportions on every phone and tablet.
 *
 * On top of that the person's "Display size" choice ([DisplaySize]) scales the whole screen, text included, relative to the density the
 * phone itself uses. It is worked out from the phone's own density every time, never from what was set before, so it never builds up.
 */
object FontScale {
    const val MAX = 1.2f
    const val MIN = 0.85f

    /** The choice in force. Loaded from the settings file when the app starts, and changed by [choose]. */
    @Volatile var size: DisplaySize = DisplaySize.DEFAULT
        private set

    private val live: MutableSet<Activity> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    /** The scale text is drawn with for a system setting of [system]. */
    fun capped(system: Float): Float = if (system.isNaN()) 1f else system.coerceIn(MIN, MAX)

    /** The screen density to draw at, given the phone's own [systemDpi] and the chosen [scale]. Never below 120 or above 640. */
    fun wantedDpi(systemDpi: Int, scale: Float): Int = Math.round(systemDpi * scale).coerceIn(120, 640)

    fun load(app: Context) { size = DisplaySize.parse(app.getSharedPreferences("personal_server", Context.MODE_PRIVATE).getString(DisplaySize.KEY, null)) }

    fun remember(activity: Activity) { synchronized(live) { live.add(activity) } }
    fun forget(activity: Activity) { synchronized(live) { live.remove(activity) } }

    /** A new choice: every open screen is recreated at the new size. The caller stores it in the settings. */
    fun choose(choice: DisplaySize) {
        if (choice == size) return
        size = choice
        val open = synchronized(live) { live.toList() }
        open.forEach { a -> if (!a.isFinishing && !a.isDestroyed) a.recreate() }
    }

    fun apply(activity: Activity) {
        val resources = activity.resources
        val config = resources.configuration
        val systemDpi = android.content.res.Resources.getSystem().configuration.densityDpi
        val scale = size.scale
        val wantedFont = capped(config.fontScale)
        val wantedDpi = if (scale == 1f) systemDpi else wantedDpi(systemDpi, scale)
        if (wantedFont == config.fontScale && config.densityDpi == wantedDpi) return
        val ratio = systemDpi.toFloat() / wantedDpi
        val fixed = android.content.res.Configuration(config).also {
            it.fontScale = wantedFont
            it.densityDpi = wantedDpi
            // The sizes in dp are what the screen holds at that density; code that asks for them (the side rail, the Office page fit) must see them.
            val system = android.content.res.Resources.getSystem().configuration
            it.screenWidthDp = Math.round(system.screenWidthDp * ratio)
            it.screenHeightDp = Math.round(system.screenHeightDp * ratio)
            it.smallestScreenWidthDp = Math.round(system.smallestScreenWidthDp * ratio)
        }
        @Suppress("DEPRECATION")
        resources.updateConfiguration(fixed, resources.displayMetrics)
    }
}

class UvApp : Application() {
    /**
     * File, database and network work on the main thread is written to the log ("StrictMode"), so a screen that freezes can be found from a
     * logcat instead of guessed at. It is off unless it is asked for ("adb shell setprop log.tag.UvStrictMode VERBOSE" before the app starts)
     * and only in a debuggable build: each entry it logs captures a stack trace, which made the list stutter in the build that was run from
     * Android Studio.
     */
    private fun watchMainThread() {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (!android.util.Log.isLoggable("UvStrictMode", android.util.Log.VERBOSE)) return
        try {
            android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls().penaltyLog().build())
        } catch (_: Exception) { }
    }

    /**
     * The shared services of the file manager (settings, the list of storages, thumbnails, Drive accounts) are made on a worker right away,
     * while Android is still creating the first screen. The screen asks for them in its own onCreate and used to build all of them itself,
     * on the main thread, before anything could be drawn; now it only waits for what is left.
     */
    private fun prepareServices() {
        Thread({
            try { com.personalserver.app.fm.AppServices.get(this) } catch (e: Throwable) { android.util.Log.w("PersonalServer", "preparing the services failed; the screen will try again", e) }
        }, "uv-boot").apply { isDaemon = true }.start()
    }

    override fun onCreate() {
        super.onCreate()
        UvTheme.install(this)
        UvFont.install(this)
        watchMainThread()
        ViewerStateStore.init(this)
        prepareServices()
        if (UvTheme.looksStale(this)) com.personalserver.app.hub.Diag.log("theme", "the colours in use are not this version's: old files in res/values-night are overriding them")
    }
}
