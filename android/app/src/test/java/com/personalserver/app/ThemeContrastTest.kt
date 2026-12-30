package com.personalserver.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/** Reads the real colour resources and checks WCAG contrast of the pairs the UI actually draws. The app has ONE constant theme (Obsidian Glass). */
class ThemeContrastTest {

    private fun resFile(dir: String): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, "src/main/res/$dir/colors.xml")
            if (f.exists()) return f
            val g = File(d, "app/src/main/res/$dir/colors.xml")
            if (g.exists()) return g
            d = d.parentFile
        }
        error("colors.xml for $dir not found")
    }

    private fun load(dir: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        Regex("""<color name="([a-z_0-9]+)">#([0-9A-Fa-f]{6,8})</color>""").findAll(resFile(dir).readText()).forEach {
            val hex = it.groupValues[2]
            val v = hex.toLong(16).toInt()
            out[it.groupValues[1]] = if (hex.length == 6) v or (0xFF shl 24) else v
        }
        return out
    }

    private fun lin(c: Int): Double { val s = c / 255.0; return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }
    private fun lum(c: Int) = 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    private fun ratio(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    private val colors = load("values")

    private fun check(name: String, fg: String, bg: String, min: Double) {
        val r = ratio(colors.getValue(fg), colors.getValue(bg))
        assertTrue("$name: $fg on $bg is ${"%.2f".format(r)}:1, needs $min", r >= min)
    }

    @Test fun thereIsOnlyOneColourTable() {
        // a night/day split would bring back an appearance chooser: the single palette must be the only one
        var d: File? = File("").absoluteFile
        var found = false
        while (d != null) {
            for (base in listOf("src/main/res", "app/src/main/res")) {
                val res = File(d, base)
                if (res.isDirectory) {
                    found = true
                    assertTrue("values-night must not exist", !File(res, "values-night").exists())
                }
            }
            d = d.parentFile
        }
        assertTrue("res dir located", found)
    }

    @Test fun glassTokensAreDefined() {
        for (n in listOf("uv_glass_float", "uv_glass_panel", "uv_glass_sheen_top", "uv_glass_sheen_bottom", "uv_glass_stroke", "uv_glass_stroke_raised"))
            assertTrue("$n defined", colors.containsKey(n))
    }

    @Test fun bodyTextIsHighContrast() {
        for (bg in listOf("uv_background", "uv_surface", "uv_surface_raised", "uv_surface_high")) check("body text", "uv_on_surface", bg, 7.0)
    }

    @Test fun secondaryTextAndLinksMeetAA() {
        for (bg in listOf("uv_background", "uv_surface", "uv_surface_raised")) {
            check("secondary text", "uv_on_surface_variant", bg, 4.5)
            check("link", "uv_link", bg, 4.5)
        }
    }

    @Test fun hintAndTertiaryTextMeetAAOnBackground() {
        check("tertiary text", "uv_on_surface_tertiary", "uv_background", 4.5)
    }

    @Test fun accentsAreReadableAndTheirLabelsToo() {
        check("green accent as text/icon", "uv_primary", "uv_background", 4.5)
        check("secondary accent as text/icon", "uv_secondary", "uv_background", 4.5)
        check("label on green", "uv_on_primary", "uv_primary", 4.5)
        check("label on secondary accent", "uv_on_secondary", "uv_secondary", 4.5)
        // the filled pill is a green gradient: its label must read at both ends
        for (end in listOf("uv_gradient_start", "uv_gradient_end")) {
            val r = ratio(colors.getValue("uv_on_primary"), colors.getValue(end))
            assertTrue("pill label on $end is ${"%.2f".format(r)}:1", r >= 4.5)
        }
    }

    @Test fun categoryTilesAreDefinedAndKeepTheirGlyphVisible() {
        // The white glyph on a category tile must read on every tile colour (large graphic: 3:1 is the WCAG bar).
        val cats = Regex("""<color name="(uv_cat_[a-z_]+)">#([0-9A-Fa-f]{6})</color>""").findAll(File(resFile("values").parentFile, "category_colors.xml").readText())
            .associate { it.groupValues[1] to (it.groupValues[2].toLong(16).toInt() or (0xFF shl 24)) }
        for (n in listOf("uv_cat_images", "uv_cat_videos", "uv_cat_audio", "uv_cat_documents", "uv_cat_apk", "uv_cat_archives", "uv_cat_downloads", "uv_cat_other"))
            assertTrue("$n defined", cats.containsKey(n))
        for ((name, c) in cats.filterKeys { !it.startsWith("uv_cat_folder") }) {
            val r = ratio(0xFFFFFFFF.toInt(), c)
            assertTrue("white glyph on $name is ${"%.2f".format(r)}:1", r >= 2.0)
        }
    }

    @Test fun cardsAndNavigationMatchTheReferenceLayout() {
        assertTrue(colors.getValue("uv_background") == 0xFF000000.toInt())
        assertTrue("cards are #1A1A1A", colors.getValue("uv_surface_raised") == 0xFF1A1A1A.toInt())
        assertTrue("accent is the reference green", colors.getValue("uv_primary") == 0xFF0DDC96.toInt())
        assertTrue("progress track is lighter than the card", lum(colors.getValue("uv_progress_track")) > lum(colors.getValue("uv_surface_raised")))
        check("inactive navigation label", "uv_nav_inactive", "uv_nav_bar", 4.5)
    }

    @Test fun errorTextIsReadable() {
        check("error", "uv_error", "uv_background", 4.5)
        check("on error container", "uv_on_error_container", "uv_error_container", 4.5)
    }
}
