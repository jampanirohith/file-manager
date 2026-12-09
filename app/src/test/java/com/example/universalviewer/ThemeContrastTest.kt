package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/** Reads the real colour resources and checks WCAG contrast of the pairs the UI actually draws, in both appearances. */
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

    private val light = load("values")
    private val dark = load("values-night")

    private fun check(name: String, fg: String, bg: String, min: Double) {
        for ((label, m) in listOf("light" to light, "dark" to dark)) {
            val r = ratio(m.getValue(fg), m.getValue(bg))
            assertTrue("$name ($label): $fg on $bg is ${"%.2f".format(r)}:1, needs $min", r >= min)
        }
    }

    @Test fun bothAppearancesDefineExactlyTheSameColourNames() {
        assertEquals(light.keys, dark.keys)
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
        check("violet accent as text/icon", "uv_primary", "uv_background", 4.5)
        check("cyan accent as text/icon", "uv_secondary", "uv_background", 4.5)
        check("label on violet", "uv_on_primary", "uv_primary", 4.5)
        check("label on cyan", "uv_on_secondary", "uv_secondary", 4.5)
        // the filled pill is a violet-to-cyan gradient: its label must read at both ends
        for ((label, m) in listOf("light" to light, "dark" to dark)) {
            for (end in listOf("uv_gradient_start", "uv_gradient_end")) {
                val r = ratio(m.getValue("uv_on_primary"), m.getValue(end))
                assertTrue("pill label ($label) on $end is ${"%.2f".format(r)}:1", r >= 4.5)
            }
        }
    }

    @Test fun errorTextIsReadable() {
        check("error", "uv_error", "uv_background", 4.5)
        check("on error container", "uv_on_error_container", "uv_error_container", 4.5)
    }
}
