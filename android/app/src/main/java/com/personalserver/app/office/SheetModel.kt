package com.personalserver.app.office

import java.util.TreeMap

/** One worksheet, independent of the file format it came from. */
internal class SheetModel(val name: String) {
    class Cell(val text: String, val align: Char?, val css: Int, val link: String? = null, val numeric: Boolean = false)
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
    /** Panes frozen at the top / left of the sheet (rows, columns), 0 when none. */
    var freezeRows = 0
    var freezeCols = 0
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

    /** The grid's text size and the smallest row: big enough to read and to touch on a phone. Cell fonts are scaled from Excel's 11 pt. */
    const val BASE_PX = 14.0
    const val MIN_ROW_PX = 24.0
    private const val HEADER_PX = 24.0
    private const val PAD_PX = 12.0

    fun colName(c: Int): String { var n = c; val sb = StringBuilder(); while (n > 0) { n--; sb.append('A' + n % 26); n /= 26 }; return sb.reverse().toString() }

    /** Width of the row-number column: only as wide as the largest row number needs. */
    fun rowHeaderPx(lastRow: Int): Double = (14.0 + 8.0 * lastRow.toString().length).coerceAtLeast(34.0)

    /** Total grid width in CSS px (row header + visible columns) so "fit to width" can size the viewport. */
    fun gridWidth(m: SheetModel): Int {
        var w = rowHeaderPx(m.maxRow)
        for (c in 1..m.maxCol.coerceAtMost(MAX_COLS)) { val ci = m.cols[c]; if (ci?.hidden == true) continue; w += ci?.widthPx ?: m.defaultColPx }
        return Math.ceil(w).toInt().coerceAtLeast(120)
    }

    /** A close-enough width of [text] in CSS px at [px] size (no font metrics are available here): narrow, average, wide and full-width glyphs. */
    fun textWidth(text: String, px: Double, bold: Boolean = false): Double {
        var em = 0.0
        for (ch in text) em += when {
            ch == ' ' -> 0.26
            ch in "ilj.,:;'|!`" -> 0.27
            ch in "frtI()[]{}/\\-" -> 0.36
            ch in "mwMW@%" -> 0.86
            ch in '0'..'9' -> 0.56
            ch.isUpperCase() -> 0.64
            ch.code >= 0x2E80 -> 1.0
            else -> 0.53
        }
        return em * px * (if (bold) 1.06 else 1.0)
    }

    private val FONT_PX = Regex("font-size:([0-9.]+)px")

    private class Metrics(val px: Double, val bold: Boolean, val wrap: Boolean, val fill: Boolean)

    private fun metrics(css: String): Metrics = Metrics(
        FONT_PX.find(css)?.groupValues?.get(1)?.toDoubleOrNull() ?: BASE_PX,
        css.contains("font-weight:700"), css.contains("pre-wrap"), css.contains("background"),
    )

    fun render(m: SheetModel, theme: OfficeTheme, fit: Boolean, title: String, screen: Fit? = null): String {
        var lastCol = m.maxCol.coerceAtMost(MAX_COLS).coerceAtLeast(1)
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
        val metricsOf = ArrayList<Metrics>(m.cssTable.size).also { l -> m.cssTable.forEach { l.add(metrics(it)) } }

        // A long text in the last used columns runs on past them, so the grid gets the empty columns that text needs (as Excel shows them).
        run {
            var extra = 0
            var seen = 0
            for ((r, row) in m.rows) {
                if (row.hidden) continue
                if (++seen > 5000) break
                val last = row.cells.descendingMap().entries.firstOrNull { it.value.text.isNotEmpty() } ?: continue
                val c0 = last.key
                val cell = last.value
                if (c0 > lastCol || cell.align != 'l' || cell.numeric || spans.containsKey(r.toLong() * 100000 + c0)) continue
                val mt = metricsOf[cell.css]
                if (mt.wrap) continue
                var have = 0.0
                for (c in c0..lastCol) { val ci = m.cols[c]; if (ci?.hidden != true) have += ci?.widthPx ?: m.defaultColPx }
                val want = textWidth(cell.text, mt.px, mt.bold) + PAD_PX
                if (want > have) extra = Math.max(extra, Math.min(30, Math.ceil((want - have) / m.defaultColPx).toInt()))
            }
            lastCol += extra
        }

        // Column widths: as the file says; a column the file does not size, or a number that would not fit, is widened so no text or
        // figure is cut off (a clipped number reads as a different number). Text that has empty cells beside it spills over them instead.
        val widths = DoubleArray(lastCol + 1)
        val sized = BooleanArray(lastCol + 1)
        for (c in 1..lastCol) {
            val ci = m.cols[c]
            widths[c] = if (ci?.hidden == true) 0.0 else ci?.widthPx ?: m.defaultColPx
            sized[c] = ci != null && Math.abs(ci.widthPx - m.defaultColPx) > 0.5
        }
        fun spillsOver(r: Int, c: Int, row: SheetModel.Row?): Boolean {
            val next = c + 1
            if (next > lastCol) return false
            val key = r.toLong() * 100000 + next
            if (key in covered || spans.containsKey(key)) return false
            return row?.cells?.get(next)?.text.isNullOrEmpty()
        }
        val need = DoubleArray(lastCol + 1)
        var scanned = 0
        for ((r, row) in m.rows) {
            if (row.hidden) continue
            if (++scanned > 5000) break
            for ((c, cell) in row.cells) {
                if (c > lastCol || widths[c] == 0.0 || cell.text.isEmpty()) continue
                if (spans[r.toLong() * 100000 + c]?.let { it[1] > 1 } == true) continue
                val mt = metricsOf[cell.css]
                if (mt.wrap) continue
                val wantsRoom = cell.numeric || (!sized[c] && !(cell.align == 'l' && spillsOver(r, c, row)))
                if (!wantsRoom) continue
                val w = textWidth(cell.text, mt.px, mt.bold) + PAD_PX
                if (w > need[c]) need[c] = w
            }
        }
        for (c in 1..lastCol) if (widths[c] > 0.0 && need[c] > widths[c]) widths[c] = Math.min(need[c], if (sized[c]) 240.0 else 300.0)

        // Frozen panes, kept only when they leave most of the screen for scrolling.
        val screenBox = screen ?: Fit(360, 640)
        val rhw = rowHeaderPx(lastRow)
        fun rowPx(r: Int): Double = Math.max(m.rows[r]?.heightPx ?: m.defaultRowPx, MIN_ROW_PX)
        var fr = m.freezeRows.coerceIn(0, 5).coerceAtMost(lastRow)
        var fc = m.freezeCols.coerceIn(0, 4).coerceAtMost(lastCol)
        if (fr > 0 && HEADER_PX + (1..fr).filter { m.rows[it]?.hidden != true }.sumOf { rowPx(it) } > screenBox.heightPx * 0.4) fr = 0
        // columns: as many of the frozen ones as leave room to scroll (a phone keeps the first, a tablet may keep several)
        while (fc > 0 && rhw + (1..fc).sumOf { widths[it] } > screenBox.widthPx * 0.5) fc--
        val topOf = DoubleArray(fr + 1)
        run { var y = HEADER_PX; for (r in 1..fr) { topOf[r] = y; if (m.rows[r]?.hidden != true) y += rowPx(r) } }
        val leftOf = DoubleArray(fc + 1)
        run { var x = rhw; for (c in 1..fc) { leftOf[c] = x; x += widths[c] } }
        val lastFrozenCol = (1..fc).lastOrNull { widths[it] > 0.0 } ?: 0
        val lastFrozenRow = (1..fr).lastOrNull { m.rows[it]?.hidden != true } ?: 0

        val sb = StringBuilder(64 * 1024)
        // The table has its exact width, so a wide sheet scrolls sideways at the file's own column widths instead of being squeezed to the screen.
        val gridPx = rhw + (1..lastCol).sumOf { widths[it] }
        sb.append("<table class=\"sh\" style=\"width:${Html.px(gridPx)}\"><colgroup><col style=\"width:${Html.px(rhw)}\">")
        for (c in 1..lastCol) if (widths[c] > 0.0) sb.append("<col style=\"width:${Html.px(widths[c])}\">")
        sb.append("</colgroup><thead><tr><th class=\"corner\"></th>")
        for (c in 1..lastCol) { if (widths[c] == 0.0) continue; sb.append("<th class=\"ch\"").append(if (c <= fc) " style=\"left:${Html.px(leftOf[c])}\"" else "").append('>').append(colName(c)).append("</th>") }
        sb.append("</tr></thead><tbody>")
        var cells = 0
        var r = 0
        // Emit every row up to the last one with content, but only rows that exist or are visible gaps (cheap empty rows).
        val maxRender = lastRow.coerceAtMost(60_000)
        while (r < maxRender) {
            r++
            val row = m.rows[r]
            if (row?.hidden == true) continue
            val h = rowPx(r)
            val frozenRow = r <= fr
            sb.append("<tr style=\"height:${Html.px(h)}\"").append(if (h > 34.0) " class=\"tall\"" else "").append("><th class=\"rh")
            if (frozenRow) sb.append(" f").append(if (r == lastFrozenRow) " fb" else "").append("\" style=\"top:${Html.px(topOf[r])}")
            sb.append("\">").append(r).append("</th>")
            var emptyRun = 0
            var emptyStart = 0
            fun stick(c: Int, base: StringBuilder) {
                if (!frozenRow && c > fc) return
                val both = frozenRow && c <= fc
                base.append(" f").append(if (both) " g" else "")
            }
            fun flush() {
                if (emptyRun > 0) {
                    sb.append("<td")
                    if (frozenRow || emptyStart <= fc) {
                        val cls = StringBuilder(); stick(emptyStart, cls)
                        sb.append(" class=\"").append(cls.toString().trim()).append(if (frozenRow && r == lastFrozenRow) " fb" else "").append('"')
                        sb.append(" style=\"").append(if (frozenRow) "top:${Html.px(topOf[r])};" else "").append(if (emptyStart <= fc) "left:${Html.px(leftOf[emptyStart])}" else "").append('"')
                    }
                    if (emptyRun > 1) sb.append(" colspan=\"$emptyRun\"")
                    sb.append("></td>")
                    emptyRun = 0
                }
            }
            var c = 1
            while (c <= lastCol) {
                if (widths[c] == 0.0) { c++; continue }
                val key = r.toLong() * 100000 + c
                if (key in covered) { flush(); c++; continue }
                val cell = row?.cells?.get(c)
                val span = spans[key]
                if (cell == null && span == null) {
                    // empty cells are joined into one, but never across the frozen-column edge
                    if (emptyRun > 0 && fc > 0 && c == fc + 1) flush()
                    if (emptyRun == 0) emptyStart = c
                    emptyRun++; c++; continue
                }
                flush()
                if (++cells > MAX_CELLS) { m.truncated = true; break }
                // text that is wider than its cell runs on over the empty cells beside it, as it does in Excel
                var colspan = span?.get(1) ?: 1
                var spillEnd = c
                if (cell != null && span == null && cell.align == 'l' && !cell.numeric && cell.text.isNotEmpty()) {
                    val mt = metricsOf[cell.css]
                    if (!mt.wrap) {
                        val want = textWidth(cell.text, mt.px, mt.bold) + PAD_PX
                        var have = widths[c]
                        var cc = c + 1
                        var used = 1
                        while (have < want && cc <= lastCol) {
                            if (widths[cc] == 0.0) { cc++; continue }
                            val k2 = r.toLong() * 100000 + cc
                            if (k2 in covered || spans.containsKey(k2)) break
                            if (!row?.cells?.get(cc)?.text.isNullOrEmpty()) break
                            have += widths[cc]; used++; cc++
                        }
                        if (used > 1) { colspan = used; spillEnd = cc - 1 }
                    }
                }
                sb.append("<td")
                val cls = StringBuilder()
                if (cell != null) cls.append('x').append(cell.css)
                stick(c, cls)
                if (frozenRow && r == lastFrozenRow) cls.append(" fb")
                if (c == lastFrozenCol && c <= fc) cls.append(" fe")
                if (cls.isNotEmpty()) sb.append(" class=\"").append(cls.toString().trim()).append('"')
                if (frozenRow || c <= fc) sb.append(" style=\"").append(if (frozenRow) "top:${Html.px(topOf[r])};" else "").append(if (c <= fc) "left:${Html.px(leftOf[c])}" else "").append('"')
                if (span != null && span[0] > 1) sb.append(" rowspan=\"${span[0]}\"")
                if (colspan > 1) sb.append(" colspan=\"$colspan\"")
                if (cell != null && cell.align != null && cell.align != 'l') sb.append(" data-a=\"${cell.align}\"")
                sb.append('>')
                if (cell != null) {
                    val t = Html.esc(cell.text)
                    if (cell.link != null) sb.append("<a href=\"").append(Html.esc(cell.link)).append("\">").append(t).append("</a>") else sb.append(t)
                }
                sb.append("</td>")
                c = if (colspan > 1 && span == null) spillEnd + 1 else c + 1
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
        .sh{border-collapse:separate;border-spacing:0;table-layout:fixed;font:${BASE_PX.toInt()}px/1.25 Roboto,Arial,sans-serif;background:#fff;color:#000}
        .sh td{border-right:1px solid #d8d8de;border-bottom:1px solid #d8d8de;padding:0 6px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;vertical-align:middle;background:#fff}
        .sh tr.tall td{vertical-align:bottom}
        .sh td[data-a=r]{text-align:right}.sh td[data-a=c]{text-align:center}.sh td[data-a=j]{text-align:justify}
        .sh th{background:#f1f1f4;color:#555;font-weight:500;font-size:12px;border-right:1px solid #cfcfd6;border-bottom:1px solid #cfcfd6;position:sticky;z-index:4;text-align:center;padding:0 4px;box-sizing:border-box}
        .sh thead th{top:0;height:${HEADER_PX.toInt()}px;z-index:5}
        .sh th.rh{left:0;z-index:4}.sh th.rh.f{z-index:5}.sh th.corner{left:0;z-index:6}
        .sh td.f{position:sticky;z-index:2}.sh td.g{z-index:3}
        .sh td.fb,.sh th.fb{border-bottom:2px solid #8d8d9a}
        .sh td.fe{border-right:2px solid #8d8d9a}
        .sh a{color:#0B57A4}
        .cut{padding:14px;text-align:center;font:13px sans-serif;color:#555}
        .xo{padding:12px;background:#fff}.xo svg,.xo img{max-width:100%;height:auto;display:block;margin-bottom:12px}
    """.trimIndent().replace("\n", "")
}
