package com.example.universalviewer.office

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A DrawingML theme: colour scheme and the two font families. */
internal class DmlTheme(root: XNode?) {
    val colors = HashMap<String, String>()
    var major: String? = null
    var minor: String? = null

    init {
        val scheme = root?.find("clrScheme")
        scheme?.elements()?.forEach { c ->
            val v = c.elements().firstOrNull() ?: return@forEach
            val hex = when (v.local) {
                "srgbClr" -> v.a("val")
                "sysClr" -> v.a("lastClr") ?: if (v.a("val") == "window") "FFFFFF" else "000000"
                else -> null
            }
            Html.cssColor(hex)?.let { colors[c.local] = it }
        }
        val fonts = root?.find("fontScheme")
        major = fonts?.child("majorFont")?.child("latin")?.a("typeface")
        minor = fonts?.child("minorFont")?.child("latin")?.a("typeface")
    }

    val accents: List<String> get() = (1..6).map { colors["accent$it"] ?: "#4472C4" }

    fun font(face: String?): String? = when (face) { "+mj-lt", "+mj-ea", "+mj-cs" -> major; "+mn-lt", "+mn-ea", "+mn-cs" -> minor; else -> face }
}

/** Resolves a:srgbClr / a:schemeClr / ... children (with lumMod, lumOff, tint, shade, alpha) to a CSS colour. */
internal class DmlColors(private val theme: DmlTheme, private val clrMap: Map<String, String>) {

    class Rgba(val hex: String, val alpha: Double)

    fun resolve(parent: XNode?): Rgba? {
        val c = parent?.elements()?.firstOrNull { it.local in COLOR_NODES } ?: return null
        var hex: String = when (c.local) {
            "srgbClr" -> Html.cssColor(c.a("val"))
            "sysClr" -> Html.cssColor(c.a("lastClr")) ?: if (c.a("val") == "window") "#FFFFFF" else "#000000"
            "schemeClr" -> scheme(c.a("val"))
            "prstClr" -> PRESET[c.a("val")] ?: "#000000"
            "scrgbClr" -> {
                fun ch(k: String) = ((c.a(k)?.toDoubleOrNull() ?: 0.0) / 100000.0 * 255).toInt().coerceIn(0, 255)
                String.format("#%02X%02X%02X", ch("r"), ch("g"), ch("b"))
            }
            else -> null
        } ?: return null
        var alpha = 1.0
        val hsl0 = toHsl(hex)
        val h = hsl0.first; var s = hsl0.second; var l = hsl0.third
        var hslChanged = false
        for (t in c.elements()) {
            val v = (t.a("val")?.toDoubleOrNull() ?: continue) / 100000.0
            when (t.local) {
                "alpha" -> alpha = v
                "lumMod" -> { l *= v; hslChanged = true }
                "lumOff" -> { l += v; hslChanged = true }
                "satMod" -> { s *= v; hslChanged = true }
                "satOff" -> { s += v; hslChanged = true }
                "tint" -> { l = l * v + (1 - v); hslChanged = true }
                "shade" -> { l *= v; hslChanged = true }
            }
        }
        if (hslChanged) hex = fromHsl(h, s.coerceIn(0.0, 1.0), l.coerceIn(0.0, 1.0))
        return Rgba(hex, alpha)
    }

    fun schemeHex(name: String): String? = scheme(name)

    private fun scheme(name: String?): String? {
        if (name == null) return null
        val mapped = clrMap[name] ?: name
        return theme.colors[mapped] ?: when (mapped) { "lt1", "bg1" -> "#FFFFFF"; "dk1", "tx1" -> "#000000"; "phClr" -> null; else -> theme.colors[name] }
    }

    companion object {
        private val COLOR_NODES = setOf("srgbClr", "schemeClr", "sysClr", "prstClr", "scrgbClr", "hslClr")
        private val PRESET = mapOf("black" to "#000000", "white" to "#FFFFFF", "red" to "#FF0000", "green" to "#008000", "blue" to "#0000FF", "yellow" to "#FFFF00", "gray" to "#808080", "grey" to "#808080")

        fun toHsl(hex: String): Triple<Double, Double, Double> {
            val r = hex.substring(1, 3).toInt(16) / 255.0; val g = hex.substring(3, 5).toInt(16) / 255.0; val b = hex.substring(5, 7).toInt(16) / 255.0
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val l = (mx + mn) / 2
            if (mx == mn) return Triple(0.0, 0.0, l)
            val d = mx - mn
            val s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
            val h = when (mx) { r -> (g - b) / d + (if (g < b) 6 else 0); g -> (b - r) / d + 2; else -> (r - g) / d + 4 } / 6
            return Triple(h, s, l)
        }

        fun fromHsl(h: Double, s: Double, l: Double): String {
            fun hue(p: Double, q: Double, tt: Double): Double {
                var t = tt; if (t < 0) t += 1; if (t > 1) t -= 1
                return when { t < 1.0 / 6 -> p + (q - p) * 6 * t; t < 0.5 -> q; t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6; else -> p }
            }
            val r: Double; val g: Double; val b: Double
            if (s == 0.0) { r = l; g = l; b = l } else {
                val q = if (l < 0.5) l * (1 + s) else l + s - l * s; val p = 2 * l - q
                r = hue(p, q, h + 1.0 / 3); g = hue(p, q, h); b = hue(p, q, h - 1.0 / 3)
            }
            return String.format("#%02X%02X%02X", (r * 255 + 0.5).toInt().coerceIn(0, 255), (g * 255 + 0.5).toInt().coerceIn(0, 255), (b * 255 + 0.5).toInt().coerceIn(0, 255))
        }
    }
}

/** What fills or strokes a shape, ready to emit as SVG attributes or CSS. */
internal class Paint(val svg: String, val css: String?, val defs: String = "")

internal object Dml {

    /** Fill element (solid / gradient / none) inside a:spPr or a:bgPr → SVG paint. [gid] makes gradient ids unique. */
    fun fillSvg(spPr: XNode?, colors: DmlColors, gid: String, w: Double, h: Double): Paint? {
        val f = spPr?.elements()?.firstOrNull { it.local in setOf("solidFill", "gradFill", "noFill", "pattFill", "blipFill") } ?: return null
        return when (f.local) {
            "noFill" -> Paint("fill=\"none\"", null)
            "solidFill" -> colors.resolve(f)?.let { Paint("fill=\"${it.hex}\"" + (if (it.alpha < 0.999) " fill-opacity=\"${Html.num(it.alpha)}\"" else ""), Html.rgba(it.hex, it.alpha)) }
            "pattFill" -> (colors.resolve(f.child("fgClr")) ?: colors.resolve(f.child("bgClr")))?.let { Paint("fill=\"${it.hex}\" fill-opacity=\"0.5\"", Html.rgba(it.hex, 0.5)) }
            "gradFill" -> {
                val stops = f.child("gsLst")?.childs("gs")?.mapNotNull { gs ->
                    val c = colors.resolve(gs) ?: return@mapNotNull null
                    Triple((gs.a("pos")?.toDoubleOrNull() ?: 0.0) / 1000.0, c.hex, c.alpha)
                }?.sortedBy { it.first } ?: return null
                if (stops.isEmpty()) return null
                if (stops.size == 1) return Paint("fill=\"${stops[0].second}\"", stops[0].second)
                val ang = (f.child("lin")?.a("ang")?.toDoubleOrNull() ?: 5400000.0) / 60000.0
                val rad = ang * PI / 180
                val x1 = 0.5 - 0.5 * cos(rad); val y1 = 0.5 - 0.5 * sin(rad); val x2 = 0.5 + 0.5 * cos(rad); val y2 = 0.5 + 0.5 * sin(rad)
                val stopSvg = stops.joinToString("") { "<stop offset=\"${Html.num(it.first)}%\" stop-color=\"${it.second}\"${if (it.third < 0.999) " stop-opacity=\"${Html.num(it.third)}\"" else ""}/>" }
                val defs = if (f.child("path") != null) "<radialGradient id=\"$gid\" cx=\"50%\" cy=\"50%\" r=\"70%\">$stopSvg</radialGradient>"
                else "<linearGradient id=\"$gid\" x1=\"${Html.num(x1)}\" y1=\"${Html.num(y1)}\" x2=\"${Html.num(x2)}\" y2=\"${Html.num(y2)}\">$stopSvg</linearGradient>"
                val cssStops = stops.joinToString(",") { "${Html.rgba(it.second, it.third)} ${Html.num(it.first)}%" }
                val css = if (f.child("path") != null) "radial-gradient(circle,$cssStops)" else "linear-gradient(${Html.num(ang + 90)}deg,$cssStops)"
                Paint("fill=\"url(#$gid)\"", css, defs)
            }
            else -> null
        }
    }

    /** Preset shape outline as an SVG path in a w × h box, or null to draw it as a plain rectangle. */
    fun presetPath(prst: String, w: Double, h: Double, adj: Map<String, Double>): String? {
        val ss = min(w, h)
        fun a(name: String, d: Double) = (adj[name] ?: d) / 100000.0
        fun n(v: Double) = Html.num(v)
        return when (prst) {
            "rect", "flowChartProcess", "flowChartAlternateProcess", "flowChartPredefinedProcess", "wedgeRectCallout", "snip1Rect", "snip2SameRect", "round1Rect", "frame" -> "M0 0H${n(w)}V${n(h)}H0Z"
            "roundRect", "wedgeRoundRectCallout", "flowChartTerminator" -> {
                val r = (if (prst == "flowChartTerminator") 0.5 else a("adj", 16667.0)).coerceIn(0.0, 0.5) * ss
                "M${n(r)} 0H${n(w - r)}A${n(r)} ${n(r)} 0 0 1 ${n(w)} ${n(r)}V${n(h - r)}A${n(r)} ${n(r)} 0 0 1 ${n(w - r)} ${n(h)}H${n(r)}A${n(r)} ${n(r)} 0 0 1 0 ${n(h - r)}V${n(r)}A${n(r)} ${n(r)} 0 0 1 ${n(r)} 0Z"
            }
            "ellipse", "flowChartConnector", "flowChartOr", "cloud", "heart", "sun", "moon", "smileyFace", "donut", "noSmoking" ->
                "M0 ${n(h / 2)}A${n(w / 2)} ${n(h / 2)} 0 1 1 ${n(w)} ${n(h / 2)}A${n(w / 2)} ${n(h / 2)} 0 1 1 0 ${n(h / 2)}Z"
            "triangle", "flowChartExtract" -> "M${n(w * a("adj", 50000.0))} 0L${n(w)} ${n(h)}L0 ${n(h)}Z"
            "rtTriangle" -> "M0 0L0 ${n(h)}L${n(w)} ${n(h)}Z"
            "diamond", "flowChartDecision" -> "M${n(w / 2)} 0L${n(w)} ${n(h / 2)}L${n(w / 2)} ${n(h)}L0 ${n(h / 2)}Z"
            "parallelogram", "flowChartInputOutput" -> { val o = ss * a("adj", 25000.0); "M${n(o)} 0L${n(w)} 0L${n(w - o)} ${n(h)}L0 ${n(h)}Z" }
            "trapezoid", "flowChartManualOperation" -> { val o = ss * a("adj", 25000.0); "M0 ${n(h)}L${n(o)} 0L${n(w - o)} 0L${n(w)} ${n(h)}Z" }
            "pentagon", "regularPentagon" -> poly(w, h, listOf(0.5 to 0.0, 1.0 to 0.382, 0.809 to 1.0, 0.191 to 1.0, 0.0 to 0.382))
            "hexagon", "flowChartPreparation" -> { val o = w * 0.25; "M${n(o)} 0L${n(w - o)} 0L${n(w)} ${n(h / 2)}L${n(w - o)} ${n(h)}L${n(o)} ${n(h)}L0 ${n(h / 2)}Z" }
            "octagon" -> { val o = ss * a("adj", 29289.0); "M${n(o)} 0L${n(w - o)} 0L${n(w)} ${n(o)}L${n(w)} ${n(h - o)}L${n(w - o)} ${n(h)}L${n(o)} ${n(h)}L0 ${n(h - o)}L0 ${n(o)}Z" }
            "plus", "mathPlus" -> { val o = ss * a("adj", 25000.0); "M${n(o)} 0H${n(w - o)}V${n(o)}H${n(w)}V${n(h - o)}H${n(w - o)}V${n(h)}H${n(o)}V${n(h - o)}H0V${n(o)}H${n(o)}Z" }
            "star5" -> star(w, h, 5)
            "star4" -> star(w, h, 4)
            "star6" -> star(w, h, 6)
            "chevron" -> { val o = ss * a("adj", 50000.0); "M0 0L${n(w - o)} 0L${n(w)} ${n(h / 2)}L${n(w - o)} ${n(h)}L0 ${n(h)}L${n(o)} ${n(h / 2)}Z" }
            "homePlate" -> { val o = ss * a("adj", 50000.0); "M0 0L${n(w - o)} 0L${n(w)} ${n(h / 2)}L${n(w - o)} ${n(h)}L0 ${n(h)}Z" }
            "rightArrow", "leftArrow", "upArrow", "downArrow" -> arrow(prst, w, h, a("adj1", 50000.0), a("adj2", 50000.0))
            "line", "straightConnector1", "bentConnector2", "bentConnector3", "curvedConnector3", "bentConnector4", "bentConnector5" -> "LINE"
            else -> null
        }
    }

    private fun poly(w: Double, h: Double, pts: List<Pair<Double, Double>>): String =
        pts.mapIndexed { i, p -> (if (i == 0) "M" else "L") + Html.num(p.first * w) + " " + Html.num(p.second * h) }.joinToString("") + "Z"

    private fun star(w: Double, h: Double, points: Int): String {
        val cx = w / 2; val cy = h / 2; val inner = 0.382
        val sb = StringBuilder()
        for (i in 0 until points * 2) {
            val ang = -PI / 2 + i * PI / points
            val r = if (i % 2 == 0) 1.0 else inner
            sb.append(if (i == 0) "M" else "L").append(Html.num(cx + cos(ang) * cx * r)).append(' ').append(Html.num(cy + sin(ang) * cy * r))
        }
        return sb.append('Z').toString()
    }

    private fun arrow(prst: String, w: Double, h: Double, shaft: Double, head: Double): String {
        fun n(v: Double) = Html.num(v)
        return when (prst) {
            "rightArrow" -> { val t = h * shaft; val hl = min(w, h) * head; val y0 = (h - t) / 2; "M0 ${n(y0)}L${n(w - hl)} ${n(y0)}L${n(w - hl)} 0L${n(w)} ${n(h / 2)}L${n(w - hl)} ${n(h)}L${n(w - hl)} ${n(y0 + t)}L0 ${n(y0 + t)}Z" }
            "leftArrow" -> { val t = h * shaft; val hl = min(w, h) * head; val y0 = (h - t) / 2; "M${n(w)} ${n(y0)}L${n(hl)} ${n(y0)}L${n(hl)} 0L0 ${n(h / 2)}L${n(hl)} ${n(h)}L${n(hl)} ${n(y0 + t)}L${n(w)} ${n(y0 + t)}Z" }
            "upArrow" -> { val t = w * shaft; val hl = min(w, h) * head; val x0 = (w - t) / 2; "M${n(x0)} ${n(h)}L${n(x0)} ${n(hl)}L0 ${n(hl)}L${n(w / 2)} 0L${n(w)} ${n(hl)}L${n(x0 + t)} ${n(hl)}L${n(x0 + t)} ${n(h)}Z" }
            else -> { val t = w * shaft; val hl = min(w, h) * head; val x0 = (w - t) / 2; "M${n(x0)} 0L${n(x0)} ${n(h - hl)}L0 ${n(h - hl)}L${n(w / 2)} ${n(h)}L${n(w)} ${n(h - hl)}L${n(x0 + t)} ${n(h - hl)}L${n(x0 + t)} 0Z" }
        }
    }

    /** a:custGeom → SVG path data scaled into the w × h box. */
    fun customPath(geom: XNode, w: Double, h: Double): String? {
        val sb = StringBuilder()
        for (path in geom.child("pathLst")?.childs("path") ?: return null) {
            val pw = path.a("w")?.toDoubleOrNull()?.takeIf { it > 0 } ?: w; val ph = path.a("h")?.toDoubleOrNull()?.takeIf { it > 0 } ?: h
            val sx = w / pw; val sy = h / ph
            fun pt(n: XNode?): String = if (n == null) "0 0" else Html.num((n.a("x")?.toDoubleOrNull() ?: 0.0) * sx) + " " + Html.num((n.a("y")?.toDoubleOrNull() ?: 0.0) * sy)
            for (cmd in path.elements()) when (cmd.local) {
                "moveTo" -> sb.append("M").append(pt(cmd.child("pt")))
                "lnTo" -> sb.append("L").append(pt(cmd.child("pt")))
                "cubicBezTo" -> sb.append("C").append(cmd.childs("pt").joinToString(" ") { pt(it) })
                "quadBezTo" -> sb.append("Q").append(cmd.childs("pt").joinToString(" ") { pt(it) })
                "close" -> sb.append("Z")
            }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }
}
