package com.example.universalviewer.office

import java.util.TreeMap

/** One worksheet, independent of the file format it came from. */
internal class SheetModel(val name: String) {
    class Cell(val text: String, val align: Char?, val css: Int, val link: String? = null)
    class Row(var heightPx: Double?, var hidden: Boolean) { val cells = TreeMap<Int, Cell>() }
    class Col(val widthPx: Double, val hidden: Boolean)
    class Extra(val html: String)

    val rows = TreeMap<Int, Row>()
    val cols = HashMap<Int, Col>()
    var defaultColPx = 64.0
    var defaultRowPx = 20.0
    val merges = ArrayList<IntArray>()          // r1, c1, r2, c2 (1-based, inclusive)
    val cssTable = ArrayList<String>()
    val extras = ArrayList<Extra>()             // pictures and charts placed under the grid
    var maxCol = 0
    var maxRow = 0
    var showGrid = true
    var truncated = false

    private val cssIndex = HashMap<String, Int>()
    fun css(css: String): Int = cssIndex.getOrPut(css) { cssTable.add(css); cssTable.size - 1 }

    fun put(r: Int, c: Int, cell: Cell) {
        rows.getOrPut(r) { Row(null, false) }.cells[c] = cell
        if (c > maxCol) maxCol = c
        if (r > maxRow) maxRow = r
    }

    fun row(r: Int): Row = rows.getOrPut(r) { Row(null, false) }.also { if (r > maxRow) maxRow = r }
}

/** SheetModel → one HTML table with Excel-style row and column headers. */
internal object SheetHtml {

    const val MAX_CELLS = 220_000
    const val MAX_COLS = 400

    fun colName(c: Int): String { var n = c; val sb = StringBuilder(); while (n > 0) { n--; sb.append('A' + n % 26); n /= 26 }; return sb.reverse().toString() }

    /** Total grid width in CSS px (row header + visible columns) so "fit to width" can size the viewport. */
    fun gridWidth(m: SheetModel): Int {
        var w = 46.0
        for (c in 1..m.maxCol.coerceAtMost(MAX_COLS)) { val ci = m.cols[c]; if (ci?.hidden == true) continue; w += ci?.widthPx ?: m.defaultColPx }
        return Math.ceil(w).toInt().coerceAtLeast(120)
    }

    fun render(m: SheetModel, theme: OfficeTheme, fit: Boolean, title: String): String {
        val lastCol = m.maxCol.coerceAtMost(MAX_COLS).coerceAtLeast(1)
        val lastRow = m.maxRow.coerceAtLeast(1)
        val covered = HashSet<Long>()
        val spans = HashMap<Long, IntArray>()
        for (g in m.merges) {
            val (r1, c1, r2, c2) = g.toList()
            if (r2 < r1 || c2 < c1) continue
            spans[r1.toLong() * 100000 + c1] = intArrayOf(r2 - r1 + 1, c2 - c1 + 1)
            for (r in r1..r2) for (c in c1..c2) if (r != r1 || c != c1) covered.add(r.toLong() * 100000 + c)
            if (covered.size > 400_000) break
        }
        val sb = StringBuilder(64 * 1024)
        sb.append("<table class=\"sh\"><colgroup><col style=\"width:46px\">")
        for (c in 1..lastCol) { val ci = m.cols[c]; if (ci?.hidden == true) continue; sb.append("<col style=\"width:${Html.px(ci?.widthPx ?: m.defaultColPx)}\">") }
        sb.append("</colgroup><thead><tr><th class=\"corner\"></th>")
        for (c in 1..lastCol) { if (m.cols[c]?.hidden == true) continue; sb.append("<th class=\"ch\">").append(colName(c)).append("</th>") }
        sb.append("</tr></thead><tbody>")
        var cells = 0
        var r = 0
        val rowKeys = m.rows.keys.toList()
        // Emit every row up to the last one with content, but only rows that exist or are visible gaps (cheap empty rows).
        val maxRender = lastRow.coerceAtMost(60_000)
        while (r < maxRender) {
            r++
            val row = m.rows[r]
            if (row?.hidden == true) continue
            val h = row?.heightPx ?: m.defaultRowPx
            sb.append("<tr style=\"height:${Html.px(h)}\"><th class=\"rh\">").append(r).append("</th>")
            var emptyRun = 0
            fun flush() { if (emptyRun > 0) { sb.append(if (emptyRun == 1) "<td></td>" else "<td colspan=\"$emptyRun\"></td>"); emptyRun = 0 } }
            for (c in 1..lastCol) {
                if (m.cols[c]?.hidden == true) continue
                val key = r.toLong() * 100000 + c
                if (key in covered) { flush(); continue }
                val cell = row?.cells?.get(c)
                val span = spans[key]
                if (cell == null && span == null) { emptyRun++; continue }
                flush()
                if (++cells > MAX_CELLS) { m.truncated = true; break }
                sb.append("<td")
                if (cell != null) sb.append(" class=\"x${cell.css}\"")
                if (span != null) { if (span[0] > 1) sb.append(" rowspan=\"${span[0]}\""); if (span[1] > 1) sb.append(" colspan=\"${span[1]}\"") }
                if (cell != null && cell.align != null && cell.align != 'l') sb.append(" data-a=\"${cell.align}\"")
                sb.append('>')
                if (cell != null) {
                    val t = Html.esc(cell.text)
                    if (cell.link != null) sb.append("<a href=\"").append(Html.esc(cell.link)).append("\">").append(t).append("</a>") else sb.append(t)
                }
                sb.append("</td>")
            }
            flush()
            sb.append("</tr>")
            if (m.truncated) break
        }
        sb.append("</tbody></table>")
        if (lastRow > maxRender || m.truncated) sb.append("<div class=\"cut\">This sheet is very large, so only the first part is shown.</div>")
        for (e in m.extras) sb.append(e.html)
        val css = StringBuilder(CSS)
        m.cssTable.forEachIndexed { i, s -> css.append(".sh td.x$i{").append(s).append('}') }
        if (!m.showGrid) css.append(".sh td{border-color:transparent}")
        return Html.page(title, theme, if (fit) gridWidth(m) + 8 else null, css.toString(), "<div class=\"wrap\">$sb</div>")
    }

    private val CSS = """
        .wrap{padding:0;background:#fff;color:#000;display:inline-block;min-width:100%}
        .sh{border-collapse:separate;border-spacing:0;table-layout:fixed;font:13px Roboto,Arial,sans-serif;background:#fff;color:#000}
        .sh td{border-right:1px solid #d8d8de;border-bottom:1px solid #d8d8de;padding:0 4px;overflow:hidden;white-space:nowrap;text-overflow:clip;vertical-align:bottom;background:#fff}
        .sh td[data-a=r]{text-align:right}.sh td[data-a=c]{text-align:center}.sh td[data-a=j]{text-align:justify}
        .sh th{background:#f1f1f4;color:#555;font-weight:500;font-size:12px;border-right:1px solid #cfcfd6;border-bottom:1px solid #cfcfd6;position:sticky;z-index:2;text-align:center;padding:0 4px}
        .sh thead th{top:0;height:22px}
        .sh th.rh{left:0;z-index:1}.sh th.corner{left:0;z-index:3}
        .sh a{color:#0B57A4}
        .cut{padding:14px;text-align:center;font:13px sans-serif;color:#555}
        .xo{padding:12px;background:#fff}.xo svg,.xo img{max-width:100%;height:auto;display:block;margin-bottom:12px}
    """.trimIndent().replace("\n", "")
}
