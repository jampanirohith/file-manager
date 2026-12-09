package com.example.universalviewer.office

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Draws a DrawingML chart part (bar / column, line / area, pie / doughnut) as inline SVG. Anything else returns null. */
internal object ChartRenderer {

    private val DEFAULT = listOf("#4472C4", "#ED7D31", "#A5A5A5", "#FFC000", "#5B9BD5", "#70AD47", "#264478", "#9E480E")

    private class Series(val name: String, val cats: List<String>, val vals: List<Double?>, val color: String?)

    fun render(pkg: OfficePackage, part: String, w: Double, h: Double, themeAccents: List<String>?): String? {
        val bytes = pkg.bytes(part, 8L * 1024 * 1024) ?: return null
        val root = runCatching { XNode.parse(bytes) }.getOrNull() ?: return null
        val chart = root.child("chart") ?: return null
        val plot = chart.child("plotArea") ?: return null
        val kinds = listOf("barChart", "bar3DChart", "lineChart", "line3DChart", "areaChart", "area3DChart", "pieChart", "pie3DChart", "doughnutChart")
        val node = plot.elements().firstOrNull { it.local in kinds } ?: return null
        val type = node.local.removeSuffix("3DChart").removeSuffix("Chart")
        val palette = themeAccents?.takeIf { it.size >= 6 } ?: DEFAULT
        val series = node.childs("ser").mapIndexed { i, s ->
            val cats = s.child("cat")?.findAll("pt")?.sortedBy { it.a("idx")?.toIntOrNull() ?: 0 }?.map { it.child("v")?.allText() ?: "" } ?: emptyList()
            val valNodes = s.child("val")?.findAll("pt") ?: emptyList()
            val count = ((s.child("val")?.find("ptCount")?.a("val")?.toIntOrNull()) ?: (valNodes.maxOfOrNull { (it.a("idx")?.toIntOrNull() ?: 0) + 1 } ?: 0)).coerceAtMost(300)
            val vals = MutableList<Double?>(count) { null }
            valNodes.forEach { pt -> val ix = pt.a("idx")?.toIntOrNull() ?: return@forEach; if (ix in 0 until count) vals[ix] = pt.child("v")?.allText()?.toDoubleOrNull() }
            val color = s.child("spPr")?.child("solidFill")?.child("srgbClr")?.a("val")?.let { Html.cssColor(it) }
            Series(s.child("tx")?.find("v")?.allText() ?: "Series ${i + 1}", cats, vals, color)
        }
        if (series.isEmpty() || series.all { it.vals.isEmpty() }) return null
        val title = if (chart.child("autoTitleDeleted")?.a("val") == "1") null else chart.child("title")?.findAll("t")?.joinToString("") { it.allText() }?.trim()?.takeIf { it.isNotEmpty() }
        val sb = StringBuilder()
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ${Html.num(w)} ${Html.num(h)}\" width=\"${Html.num(w)}\" height=\"${Html.num(h)}\" style=\"max-width:100%;height:auto;font-family:sans-serif\" role=\"img\">")
        var top = 8.0
        if (title != null) { sb.append("<text x=\"${Html.num(w / 2)}\" y=\"20\" text-anchor=\"middle\" font-size=\"14\" font-weight=\"600\" fill=\"#404040\">${Html.esc(title)}</text>"); top = 30.0 }
        val showLegend = chart.child("legend") != null && (series.size > 1 || type == "pie" || type == "doughnut")
        val legendH = if (showLegend) 22.0 else 0.0
        val colors = { i: Int -> series.getOrNull(i)?.color ?: palette[i % palette.size] }
        val areaTop = top; val areaBottom = h - legendH - 6
        if (type == "pie" || type == "doughnut") {
            val s = series[0]; val vs = s.vals.map { max(it ?: 0.0, 0.0) }; val total = vs.sum()
            if (total <= 0.0) return null
            val cx = w / 2; val cy = (areaTop + areaBottom) / 2; val r = min(w * 0.4, (areaBottom - areaTop) / 2 - 4).coerceAtLeast(20.0)
            var a0 = -PI / 2
            vs.forEachIndexed { i, v ->
                val a1 = a0 + v / total * 2 * PI
                val large = if (a1 - a0 > PI) 1 else 0
                val col = s.cats.size.let { palette[i % palette.size] }
                val inner = if (type == "doughnut") r * 0.55 else 0.0
                val x0 = cx + r * cos(a0); val y0 = cy + r * sin(a0); val x1 = cx + r * cos(a1); val y1 = cy + r * sin(a1)
                if (v / total > 0.9999) sb.append("<circle cx=\"${Html.num(cx)}\" cy=\"${Html.num(cy)}\" r=\"${Html.num(r)}\" fill=\"$col\"/>")
                else if (inner > 0) {
                    val xi0 = cx + inner * cos(a1); val yi0 = cy + inner * sin(a1); val xi1 = cx + inner * cos(a0); val yi1 = cy + inner * sin(a0)
                    sb.append("<path d=\"M${Html.num(x0)} ${Html.num(y0)} A${Html.num(r)} ${Html.num(r)} 0 $large 1 ${Html.num(x1)} ${Html.num(y1)} L${Html.num(xi0)} ${Html.num(yi0)} A${Html.num(inner)} ${Html.num(inner)} 0 $large 0 ${Html.num(xi1)} ${Html.num(yi1)} Z\" fill=\"$col\" stroke=\"#fff\" stroke-width=\"1\"/>")
                } else sb.append("<path d=\"M${Html.num(cx)} ${Html.num(cy)} L${Html.num(x0)} ${Html.num(y0)} A${Html.num(r)} ${Html.num(r)} 0 $large 1 ${Html.num(x1)} ${Html.num(y1)} Z\" fill=\"$col\" stroke=\"#fff\" stroke-width=\"1\"/>")
                if (v / total > 0.04) {
                    val am = (a0 + a1) / 2; val lr = if (inner > 0) (r + inner) / 2 else r * 0.65
                    sb.append("<text x=\"${Html.num(cx + lr * cos(am))}\" y=\"${Html.num(cy + lr * sin(am) + 4)}\" text-anchor=\"middle\" font-size=\"11\" fill=\"#fff\">${Math.round(v / total * 100)}%</text>")
                }
                a0 = a1
            }
            if (showLegend) legend(sb, s.cats.take(12).mapIndexed { i, c -> c to palette[i % palette.size] }, w, h)
            return sb.append("</svg>").toString()
        }

        val barDir = node.child("barDir")?.a("val") ?: "col"
        val grouping = node.child("grouping")?.a("val") ?: "clustered"
        val horizontal = type == "bar" && barDir == "bar"
        val cats = series.maxByOrNull { it.cats.size }?.cats ?: emptyList()
        val n = max(cats.size, series.maxOf { it.vals.size }).coerceIn(1, 300)
        val stacked = type == "bar" && (grouping == "stacked" || grouping == "percentStacked")
        val percent = grouping == "percentStacked"
        // value range
        var lo = 0.0; var hi = 0.0
        if (stacked) {
            for (i in 0 until n) { var pos = 0.0; var neg = 0.0; series.forEach { s -> val v = s.vals.getOrNull(i) ?: 0.0; if (v >= 0) pos += v else neg += v }; hi = max(hi, pos); lo = min(lo, neg) }
            if (percent) { lo = 0.0; hi = 1.0 }
        } else series.forEach { s -> s.vals.forEach { v -> if (v != null) { hi = max(hi, v); lo = min(lo, v) } } }
        if (hi == lo) hi = lo + 1
        val (tickLo, tickHi, step) = niceScale(lo, hi)
        val left = if (horizontal) 70.0 else 46.0; val right = 12.0; val bottom = areaBottom - (if (horizontal) 22.0 else 30.0)
        val pw = w - left - right; val ph = bottom - areaTop
        if (pw < 30 || ph < 30) return null
        fun yOf(v: Double) = bottom - (v - tickLo) / (tickHi - tickLo) * ph
        fun xOf(v: Double) = left + (v - tickLo) / (tickHi - tickLo) * pw
        var t = tickLo
        var guard = 0
        while (t <= tickHi + step / 1000 && guard++ < 12) {
            val lbl = fmtTick(if (percent) t * 100 else t) + if (percent) "%" else ""
            if (horizontal) { val x = xOf(t); sb.append("<line x1=\"${Html.num(x)}\" y1=\"${Html.num(areaTop)}\" x2=\"${Html.num(x)}\" y2=\"${Html.num(bottom)}\" stroke=\"#d9d9d9\"/><text x=\"${Html.num(x)}\" y=\"${Html.num(bottom + 14)}\" text-anchor=\"middle\" font-size=\"10\" fill=\"#595959\">$lbl</text>") }
            else { val y = yOf(t); sb.append("<line x1=\"${Html.num(left)}\" y1=\"${Html.num(y)}\" x2=\"${Html.num(left + pw)}\" y2=\"${Html.num(y)}\" stroke=\"#d9d9d9\"/><text x=\"${Html.num(left - 6)}\" y=\"${Html.num(y + 3.5)}\" text-anchor=\"end\" font-size=\"10\" fill=\"#595959\">$lbl</text>") }
            t += step
        }
        val slot = (if (horizontal) ph else pw) / n
        val labelEvery = max(1, Math.ceil(n * 36.0 / (if (horizontal) ph else pw)).toInt())
        for (i in 0 until n) if (i % labelEvery == 0) {
            val c = cats.getOrNull(i) ?: (i + 1).toString()
            val short = if (c.length > 14) c.take(13) + "…" else c
            if (horizontal) sb.append("<text x=\"${Html.num(left - 6)}\" y=\"${Html.num(areaTop + slot * (i + 0.5) + 3.5)}\" text-anchor=\"end\" font-size=\"10\" fill=\"#595959\">${Html.esc(short)}</text>")
            else sb.append("<text x=\"${Html.num(left + slot * (i + 0.5))}\" y=\"${Html.num(bottom + 14)}\" text-anchor=\"middle\" font-size=\"10\" fill=\"#595959\">${Html.esc(short)}</text>")
        }
        when (type) {
            "bar" -> {
                val groupW = slot * 0.7
                val barW = if (stacked) groupW else groupW / series.size
                for (i in 0 until n) {
                    var pos = 0.0; var neg = 0.0
                    val total = if (percent) series.sumOf { abs(it.vals.getOrNull(i) ?: 0.0) }.takeIf { it > 0 } ?: 1.0 else 1.0
                    series.forEachIndexed { si, s ->
                        val raw = s.vals.getOrNull(i) ?: return@forEachIndexed
                        val v = if (percent) abs(raw) / total else raw
                        val from: Double; val to: Double
                        if (stacked) { if (v >= 0) { from = pos; pos += v; to = pos } else { from = neg; neg += v; to = neg } } else { from = 0.0; to = v }
                        val off = if (stacked) 0.0 else si * barW
                        val c = colors(si)
                        if (horizontal) {
                            val y = areaTop + slot * i + (slot - groupW) / 2 + off
                            val x0 = xOf(min(from, to)); val x1 = xOf(max(from, to))
                            sb.append("<rect x=\"${Html.num(x0)}\" y=\"${Html.num(y)}\" width=\"${Html.num(max(x1 - x0, 0.5))}\" height=\"${Html.num(barW - 1)}\" fill=\"$c\"/>")
                        } else {
                            val x = left + slot * i + (slot - groupW) / 2 + off
                            val y0 = yOf(max(from, to)); val y1 = yOf(min(from, to))
                            sb.append("<rect x=\"${Html.num(x)}\" y=\"${Html.num(y0)}\" width=\"${Html.num(max(barW - 1, 1.0))}\" height=\"${Html.num(max(y1 - y0, 0.5))}\" fill=\"$c\"/>")
                        }
                    }
                }
            }
            else -> series.forEachIndexed { si, s ->
                val pts = (0 until n).mapNotNull { i -> s.vals.getOrNull(i)?.let { v -> (left + slot * (i + 0.5)) to yOf(v) } }
                if (pts.isEmpty()) return@forEachIndexed
                val c = colors(si)
                val path = pts.joinToString(" ") { "${Html.num(it.first)},${Html.num(it.second)}" }
                if (type == "area") sb.append("<polygon points=\"${Html.num(pts.first().first)},${Html.num(yOf(max(tickLo, 0.0)))} $path ${Html.num(pts.last().first)},${Html.num(yOf(max(tickLo, 0.0)))}\" fill=\"$c\" fill-opacity=\"0.45\"/>")
                sb.append("<polyline points=\"$path\" fill=\"none\" stroke=\"$c\" stroke-width=\"2.2\" stroke-linejoin=\"round\"/>")
                if (pts.size <= 40) pts.forEach { sb.append("<circle cx=\"${Html.num(it.first)}\" cy=\"${Html.num(it.second)}\" r=\"2.8\" fill=\"$c\"/>") }
            }
        }
        sb.append("<line x1=\"${Html.num(left)}\" y1=\"${Html.num(areaTop)}\" x2=\"${Html.num(left)}\" y2=\"${Html.num(bottom)}\" stroke=\"#8c8c8c\"/><line x1=\"${Html.num(left)}\" y1=\"${Html.num(bottom)}\" x2=\"${Html.num(left + pw)}\" y2=\"${Html.num(bottom)}\" stroke=\"#8c8c8c\"/>")
        if (showLegend) legend(sb, series.mapIndexed { i, s -> s.name to colors(i) }, w, h)
        return sb.append("</svg>").toString()
    }

    private fun legend(sb: StringBuilder, items: List<Pair<String, String>>, w: Double, h: Double) {
        val each = min(120.0, (w - 16) / max(items.size, 1))
        var x = (w - each * items.size) / 2
        for ((name, color) in items) {
            sb.append("<rect x=\"${Html.num(x)}\" y=\"${Html.num(h - 17)}\" width=\"10\" height=\"10\" fill=\"$color\"/><text x=\"${Html.num(x + 14)}\" y=\"${Html.num(h - 8)}\" font-size=\"10\" fill=\"#595959\">${Html.esc(if (name.length > 16) name.take(15) + "…" else name)}</text>")
            x += each
        }
    }

    private fun niceScale(lo: Double, hi: Double): Triple<Double, Double, Double> {
        val range = hi - lo
        val raw = range / 5.0
        val mag = Math.pow(10.0, Math.floor(Math.log10(raw)))
        val norm = raw / mag
        val step = (if (norm <= 1) 1.0 else if (norm <= 2) 2.0 else if (norm <= 5) 5.0 else 10.0) * mag
        return Triple(Math.floor(lo / step) * step, Math.ceil(hi / step) * step, step)
    }

    private fun fmtTick(v: Double): String =
        if (abs(v) >= 1_000_000) String.format(Locale.US, "%.1fM", v / 1_000_000).replace(".0M", "M")
        else if (abs(v) >= 10_000) String.format(Locale.US, "%.0fk", v / 1000)
        else Html.num(v)
}
