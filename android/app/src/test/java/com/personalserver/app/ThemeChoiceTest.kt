package com.personalserver.app

import com.personalserver.app.storage.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/** The light appearance, the choice between dark, light and system, and the two-finger turn of a picture. */
class ThemeChoiceTest {

    private fun resDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            for (base in listOf("src/main/res", "app/src/main/res")) File(d, base).takeIf { it.isDirectory }?.let { return it }
            d = d.parentFile
        }
        error("res not found")
    }

    private fun load(dir: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        Regex("""<color name="([a-z_0-9]+)">#([0-9A-Fa-f]{6,8})</color>""").findAll(File(resDir(), "$dir/colors.xml").readText()).forEach {
            val hex = it.groupValues[2]; val v = hex.toLong(16).toInt()
            out[it.groupValues[1]] = if (hex.length == 6) v or (0xFF shl 24) else v
        }
        return out
    }

    private val dark = load("values")
    private val light = load("values-notnight")

    private fun lin(c: Int): Double { val s = c / 255.0; return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }
    private fun lum(c: Int) = 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    private fun ratio(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    /** Colours drawn over a surface keep their transparency out of the way: the surface itself is opaque in both tables. */
    private fun check(name: String, fg: String, bg: String, min: Double) {
        val r = ratio(light.getValue(fg), light.getValue(bg))
        assertTrue("light $name: $fg on $bg is ${"%.2f".format(r)}:1, needs $min", r >= min)
    }

    // ---- The choice -----------------------------------------------------------------------------------------------

    @Test fun aStoredChoiceIsReadSafelyAndDarkIsTheDefault() {
        assertEquals(ThemeChoice.DARK, ThemeChoice.parse(null)); assertEquals(ThemeChoice.DARK, ThemeChoice.parse("")); assertEquals(ThemeChoice.DARK, ThemeChoice.parse("purple"))
        assertEquals(ThemeChoice.LIGHT, ThemeChoice.parse("LIGHT")); assertEquals(ThemeChoice.SYSTEM, ThemeChoice.parse("SYSTEM")); assertEquals(ThemeChoice.DARK, ThemeChoice.parse("light"))
    }

    @Test fun theSystemChoiceFollowsThePhoneAndTheOthersDoNot() {
        for (systemDark in listOf(true, false)) {
            assertTrue(UvTheme.resolvesDark(ThemeChoice.DARK, systemDark)); assertTrue(!UvTheme.resolvesDark(ThemeChoice.LIGHT, systemDark))
            assertEquals(systemDark, UvTheme.resolvesDark(ThemeChoice.SYSTEM, systemDark))
        }
    }

    @Test fun everyChoiceHasALabelAndANeutralDescription() {
        for (c in ThemeChoice.values()) { assertTrue(c.label.isNotBlank()); assertTrue(c.detail.isNotBlank()) }
        assertEquals(listOf("True black", "White surfaces", "Matches the phone"), ThemeChoice.values().map { it.detail })
    }

    // ---- The two tables ---------------------------------------------------------------------------------------------

    @Test fun theLightTableDefinesEveryNameTheDarkTableDoes() {
        val missing = dark.keys - light.keys
        assertTrue("missing in values-notnight: $missing", missing.isEmpty())
    }

    @Test fun theLightTableIsReallyLight() {
        for (n in listOf("uv_background", "uv_surface", "uv_surface_raised", "uv_surface_high")) assertTrue("$n is light", lum(light.getValue(n)) > 0.6)
        assertTrue("text is dark", lum(light.getValue("uv_on_surface")) < 0.05)
    }

    @Test fun theLightPaletteKeepsTheContrastTheDarkOneHas() {
        for (bg in listOf("uv_background", "uv_surface", "uv_surface_raised", "uv_surface_high")) check("body text", "uv_on_surface", bg, 7.0)
        for (bg in listOf("uv_background", "uv_surface", "uv_surface_raised")) {
            check("secondary text", "uv_on_surface_variant", bg, 4.5); check("link", "uv_link", bg, 4.5); check("tertiary text", "uv_on_surface_tertiary", bg, 4.5)
            check("accent as text or icon", "uv_primary", bg, 4.5); check("error", "uv_error", bg, 4.5)
        }
        check("label on the accent", "uv_on_primary", "uv_primary", 4.5)
        for (end in listOf("uv_gradient_start", "uv_gradient_end")) check("label on the pill's $end", "uv_on_primary", end, 4.5)
        check("on error container", "uv_on_error_container", "uv_error_container", 4.5)
    }

    @Test fun theColoursCodeUsesBeforeAnyScreenExistsEqualTheResources() {
        fun expect(tab: Map<String, Int>, p: UvPalette, label: String) {
            val pairs = listOf(
                p.background to "uv_background", p.surface to "uv_surface", p.surfaceRaised to "uv_surface_raised", p.surfaceHigh to "uv_surface_high",
                p.stage to "uv_stage", p.pdfBackdrop to "uv_pdf_backdrop", p.bar to "uv_bar",
                p.foreground to "uv_on_surface", p.secondary to "uv_on_surface_variant", p.tertiary to "uv_on_surface_tertiary",
                p.accent to "uv_primary", p.onAccent to "uv_on_primary", p.accentAlt to "uv_secondary", p.link to "uv_link",
                p.hairline to "uv_hairline", p.glassStroke to "uv_glass_stroke", p.glassStrokeRaised to "uv_glass_stroke_raised",
                p.glassTop to "uv_glass_top", p.glassBottom to "uv_glass_bottom", p.glassTopRaised to "uv_glass_top_raised", p.glassBottomRaised to "uv_glass_bottom_raised",
                p.pillFill to "uv_pill_fill", p.ripple to "uv_ripple", p.menuSurface to "uv_menu_surface", p.selection to "uv_selection",
                p.gradientStart to "uv_gradient_start", p.gradientEnd to "uv_gradient_end", p.quote to "uv_quote", p.inlineCodeBg to "uv_inline_code_bg",
                p.codeGutter to "uv_code_gutter", p.tableHeader to "uv_table_header", p.tableHit to "uv_table_hit", p.searchHit to "uv_search_hit",
                p.glassFloat to "uv_glass_float", p.glassPanel to "uv_glass_panel", p.sheenTop to "uv_glass_sheen_top", p.sheenBottom to "uv_glass_sheen_bottom",
                p.error to "uv_error"
            )
            for ((value, name) in pairs) assertEquals("$label $name", tab.getValue(name), value)
        }
        expect(light, UvPalette.FALLBACK_LIGHT, "light"); expect(dark, UvPalette.FALLBACK_DARK, "dark")
        assertTrue(UvPalette.FALLBACK_DARK.dark); assertTrue(!UvPalette.FALLBACK_LIGHT.dark)
    }

    @Test fun noScreenOrViewerPaintsAWholeSurfaceWithAFixedBlackOrWhiteOutsideThePalette() {
        // The app-wide surfaces come from the palette. Picture and video players are black, and the web-page canvas is white, on purpose; they are listed here so a new one is a decision.
        val java = File(resDir().parentFile, "java/com/personalserver/app")
        val allowed = setOf("HtmlViewerActivity.kt", "ImageViewerActivity.kt", "VideoViewerActivity.kt", "VideoChrome.kt", "ZoomImageView.kt", "UvTheme.kt", "ViewerUtils.kt", "ModelViewerActivity.kt", "CbzViewerActivity.kt", "ViewerUi.kt")
        val offenders = java.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in allowed && !it.path.contains("/office/") }
            .filter { Regex("""setBackgroundColor\(\s*(Color\.BLACK|0xFF000000|Color\.WHITE|0xFFFFFFFF)""").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertTrue("fixed backgrounds outside the palette: $offenders", offenders.isEmpty())
    }

    // ---- Turning a picture --------------------------------------------------------------------------------------------

    @Test fun theShortWayRoundIsAlwaysTaken() {
        assertEquals(20f, TwistMath.delta(350f, 10f), 0.001f); assertEquals(-20f, TwistMath.delta(10f, 350f), 0.001f)
        assertEquals(180f, TwistMath.delta(0f, 180f), 0.001f); assertEquals(180f, TwistMath.delta(0f, -180f), 0.001f)
        assertEquals(0f, TwistMath.delta(45f, 45f), 0f); assertEquals(30f, TwistMath.delta(0f, 390f), 0.001f)
    }

    @Test fun anglesAreKeptInOneTurn() {
        for (a in listOf(-1000f, -360f, -181f, -180f, 0f, 90f, 180f, 181f, 360f, 725f)) {
            val n = TwistMath.normalise(a)
            assertTrue("$a -> $n", n > -180f && n <= 180f)
            assertEquals(0f, TwistMath.delta(a, n), 0.01f)
        }
    }

    @Test fun aTwistTurnsThePictureOneQuarterAtATimeAndNeverFreely() {
        // nothing happens until the fingers have turned a real step, in either direction
        assertEquals(0, TwistMath.stepFor(0f)); assertEquals(0, TwistMath.stepFor(8f)); assertEquals(0, TwistMath.stepFor(-29.9f))
        assertEquals(1, TwistMath.stepFor(TwistMath.STEP_DEGREES)); assertEquals(1, TwistMath.stepFor(75f))
        assertEquals(-1, TwistMath.stepFor(-TwistMath.STEP_DEGREES)); assertEquals(-1, TwistMath.stepFor(-100f))
        // however far the fingers went at once, it is one quarter (the next turn starts counting from nothing)
        for (a in listOf(30f, 45f, 90f, 179f, -30f, -91f, -179f)) assertTrue("$a", TwistMath.stepFor(a) in -1..1)
    }

    @Test fun theTwistingCodeNeverFollowsTheFingersFreely() {
        val src = File(resDir().parentFile, "java/com/personalserver/app/ZoomImageView.kt").readText()
        // the picture is only ever turned through the quarter-turn animation, never by rotating the matrix with the finger angle
        assertFalse(src.contains("userMatrix.postRotate(d, fx, fy)"))
        assertTrue(src.contains("turnQuarters(step)"))
        assertTrue(src.contains("TwistMath.stepFor(twistTravelled)"))
        assertTrue(src.contains("rotationQuarter = (((rotationQuarter + Math.round(target)) % 360) + 360) % 360"))
    }
}
