package com.example.universalviewer

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** The theme has no blue: no UI colour may fall in the blue / sky-blue hue range unless it is nearly grey. */
class NoBlueThemeTest {

    private fun resDir(): File {
        val candidates = listOfNotNull(System.getProperty("uv.res"), "src/main/res", "app/src/main/res")
        return candidates.map { File(it) }.firstOrNull { File(it, "values/colors.xml").exists() } ?: error("res dir not found")
    }

    private fun hsl(argb: Long): Triple<Double, Double, Double> {
        val r = ((argb shr 16) and 0xFF) / 255.0; val g = ((argb shr 8) and 0xFF) / 255.0; val b = (argb and 0xFF) / 255.0
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b); val l = (mx + mn) / 2
        if (mx == mn) return Triple(0.0, 0.0, l)
        val d = mx - mn
        val s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        val h = when (mx) { r -> (g - b) / d + (if (g < b) 6 else 0); g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
        return Triple(h, s, l)
    }

    @Test fun noColourIsBlue() {
        val bad = ArrayList<String>()
        for (file in listOf("values/colors.xml", "values-night/colors.xml")) {
            val text = File(resDir(), file).readText()
            Regex("<color name=\"([^\"]+)\">#([0-9A-Fa-f]{6,8})</color>").findAll(text).forEach { m ->
                val hex = m.groupValues[2]
                val argb = hex.toLong(16)
                val alpha = if (hex.length == 8) ((argb shr 24) and 0xFF) else 0xFF
                if (alpha < 0x08) return@forEach
                val (h, s, l) = hsl(argb and 0xFFFFFF)
                // blue and sky-blue/cyan-blue: hue 190..262 with real saturation and not near black/white
                if (h in 190.0..262.0 && s >= 0.20 && l in 0.08..0.95) bad.add("$file ${m.groupValues[1]} #$hex (hue ${h.toInt()})")
            }
        }
        if (bad.isNotEmpty()) fail("Blue-ish theme colours: $bad")
    }

    @Test fun darkSurfacesAreNeutralBlack() {
        val text = File(resDir(), "values-night/colors.xml").readText()
        fun color(n: String) = Regex("name=\"$n\">#([0-9A-Fa-f]{6,8})<").find(text)!!.groupValues[1].takeLast(6).toLong(16)
        assertTrue("background is true black", color("uv_background") == 0x000000L)
        for (n in listOf("uv_surface", "uv_surface_raised", "uv_surface_high", "uv_bar")) {
            val c = color(n); val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            assertTrue("$n is neutral grey", maxOf(r, g, b) - minOf(r, g, b) <= 2)
        }
    }
}
