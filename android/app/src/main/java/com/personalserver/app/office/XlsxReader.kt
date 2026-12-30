package com.personalserver.app.office

import com.personalserver.app.xml.XmlPull

/** XLSX workbook: sheet list, shared strings and styles up front; each sheet is parsed on demand. */
internal class XlsxReader(private val pkg: OfficePackage, private val encoder: ImageEncoder) {

    class SheetRef(val name: String, val part: String, val hidden: Boolean)

    val sheets = ArrayList<SheetRef>()
    private var date1904 = false
    private val workbookPart = "xl/workbook.xml"
    private val wbRels = Rels.read(pkg, workbookPart)
    private val sharedStrings: Array<String> = loadSharedStrings()
    private val theme: DmlTheme = DmlTheme(wbRels.values.firstOrNull { it.type.endsWith("/theme") }?.target?.let { t -> pkg.bytes(t, 2L * 1024 * 1024)?.let { runCatching { XNode.parse(it) }.getOrNull() } })

    // styles
    private val numFmts = HashMap<Int, String>()
    private val fonts = ArrayList<XNode>()
    private val fills = ArrayList<XNode>()
    private val borders = ArrayList<XNode>()
    private class Xf(val numFmtId: Int, val fontId: Int, val fillId: Int, val borderId: Int, val align: XNode?)
    private val xfs = ArrayList<Xf>()
    private val formatCache = HashMap<Int, String>()

    val title: String = "Workbook"

    init {
        val wb = XNode.parse(pkg.bytes(workbookPart) ?: throw java.io.IOException("This XLSX has no workbook part."))
        date1904 = wb.child("workbookPr")?.a("date1904").let { it == "1" || it == "true" }
        wb.child("sheets")?.childs("sheet")?.forEach { s ->
            val rid = s.q("r:id") ?: s.a("id") ?: return@forEach
            val rel = wbRels[rid]?.takeIf { !it.external } ?: return@forEach
            sheets.add(SheetRef(s.a("name") ?: "Sheet${sheets.size + 1}", rel.target, s.a("state") == "hidden" || s.a("state") == "veryHidden"))
        }
        if (sheets.isEmpty()) throw java.io.IOException("This workbook has no sheets.")
        pkg.bytes("xl/styles.xml", 16L * 1024 * 1024)?.let { b ->
            val st = runCatching { XNode.parse(b) }.getOrNull()
            st?.child("numFmts")?.childs("numFmt")?.forEach { n -> n.a("numFmtId")?.toIntOrNull()?.let { id -> numFmts[id] = n.a("formatCode") ?: "General" } }
            st?.child("fonts")?.childs("font")?.let { fonts.addAll(it) }
            st?.child("fills")?.childs("fill")?.let { fills.addAll(it) }
            st?.child("borders")?.childs("border")?.let { borders.addAll(it) }
            st?.child("cellXfs")?.childs("xf")?.forEach { x ->
                xfs.add(Xf(x.a("numFmtId")?.toIntOrNull() ?: 0, x.a("fontId")?.toIntOrNull() ?: 0, x.a("fillId")?.toIntOrNull() ?: 0, x.a("borderId")?.toIntOrNull() ?: 0, x.child("alignment")))
            }
        }
    }

    private fun loadSharedStrings(): Array<String> {
        val part = wbRels.values.firstOrNull { it.type.endsWith("/sharedStrings") }?.target ?: "xl/sharedStrings.xml"
        val bytes = pkg.bytes(part, 64L * 1024 * 1024) ?: return emptyArray()
        val out = ArrayList<String>()
        val p = XmlPull.fromBytes(bytes)
        try {
            var inSi = false; var inT = false; var phonetic = 0
            val sb = StringBuilder()
            var total = 0L
            loop@ while (true) when (p.next()) {
                XmlPull.Event.START -> when (p.name.substringAfter(':')) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "t" -> if (inSi && phonetic == 0) inT = true
                    "rPh" -> phonetic++
                }
                XmlPull.Event.TEXT -> if (inT) sb.append(p.text)
                XmlPull.Event.END -> when (p.name.substringAfter(':')) {
                    "t" -> inT = false
                    "rPh" -> phonetic--
                    "si" -> { inSi = false; val s = sb.toString(); total += s.length; out.add(s); if (total > 80_000_000L) break@loop }
                }
                XmlPull.Event.EOF -> break@loop
            }
        } finally { p.close() }
        return out.toTypedArray()
    }

    // ------------------------------------------------------------------ styles → css / format

    private fun colorOf(n: XNode?): String? {
        n ?: return null
        n.a("rgb")?.let { Html.cssColor(it)?.let { c -> return c } }
        n.a("indexed")?.toIntOrNull()?.let { i -> INDEXED.getOrNull(i)?.let { return "#$it" } }
        n.a("theme")?.toIntOrNull()?.let { t ->
            val key = when (t) { 0 -> "lt1"; 1 -> "dk1"; 2 -> "lt2"; 3 -> "dk2"; 4 -> "accent1"; 5 -> "accent2"; 6 -> "accent3"; 7 -> "accent4"; 8 -> "accent5"; 9 -> "accent6"; 10 -> "hlink"; else -> "folHlink" }
            var hex = theme.colors[key] ?: when (key) { "lt1" -> "#FFFFFF"; "dk1" -> "#000000"; else -> "#000000" }
            val tint = n.a("tint")?.toDoubleOrNull()
            if (tint != null && tint != 0.0) {
                val (h, s, l) = DmlColors.toHsl(hex)
                val nl = if (tint > 0) l * (1 - tint) + tint else l * (1 + tint)
                hex = DmlColors.fromHsl(h, s, nl.coerceIn(0.0, 1.0))
            }
            return hex
        }
        return null
    }

    private fun edge(n: XNode?): String? {
        val style = n?.a("style") ?: return null
        val color = colorOf(n.child("color")) ?: "#000000"
        return when (style) {
            "thin", "hair" -> "1px solid $color"; "medium" -> "2px solid $color"; "thick" -> "3px solid $color"
            "dashed", "mediumDashed", "dashDot", "dashDotDot", "slantDashDot", "mediumDashDot", "mediumDashDotDot" -> "1px dashed $color"
            "dotted" -> "1px dotted $color"; "double" -> "3px double $color"; else -> "1px solid $color"
        }
    }

    private fun cssFor(xfIndex: Int): String {
        val xf = xfs.getOrNull(xfIndex) ?: return ""
        return formatCache.getOrPut(xfIndex) {
            val sb = StringBuilder()
            fonts.getOrNull(xf.fontId)?.let { f ->
                if (f.child("b")?.on() == true) sb.append("font-weight:700;")
                if (f.child("i")?.on() == true) sb.append("font-style:italic;")
                val deco = ArrayList<String>()
                f.child("u")?.let { if (it.a("val") != "none") deco.add("underline") }
                if (f.child("strike")?.on() == true) deco.add("line-through")
                if (deco.isNotEmpty()) sb.append("text-decoration:${deco.joinToString(" ")};")
                colorOf(f.child("color"))?.let { sb.append("color:$it;") }
                f.child("sz")?.a("val")?.toDoubleOrNull()?.let { if (Math.abs(it - 11.0) > 0.1) sb.append("font-size:${Html.px(it.coerceIn(4.0, 72.0) * SheetHtml.BASE_PX / 11.0)};") }
                Html.fontStack(f.child("name")?.a("val"))?.let { sb.append("font-family:$it;") }
            }
            fills.getOrNull(xf.fillId)?.child("patternFill")?.let { pf ->
                if (pf.a("patternType") == "solid") (colorOf(pf.child("fgColor")) ?: colorOf(pf.child("bgColor")))?.let { sb.append("background:$it;") }
            }
            borders.getOrNull(xf.borderId)?.let { b ->
                edge(b.child("left") ?: b.child("start"))?.let { sb.append("border-left:$it;") }
                edge(b.child("right") ?: b.child("end"))?.let { sb.append("border-right:$it;") }
                edge(b.child("top"))?.let { sb.append("border-top:$it;") }
                edge(b.child("bottom"))?.let { sb.append("border-bottom:$it;") }
            }
            xf.align?.let { a ->
                when (a.a("vertical")) { "top" -> sb.append("vertical-align:top!important;"); "center" -> sb.append("vertical-align:middle!important;") }
                if (a.a("wrapText").let { it == "1" || it == "true" }) sb.append("white-space:pre-wrap;overflow-wrap:break-word;text-overflow:clip;")
                a.a("indent")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { sb.append("padding-left:${Html.px(6 + it * 9)};") }
            }
            sb.toString()
        }
    }

    private fun formatCode(id: Int): String = numFmts[id] ?: NumFmt.BUILTIN[id] ?: "General"

    // ------------------------------------------------------------------ sheets

    fun sheet(index: Int): SheetModel {
        val ref = sheets[index]
        val m = SheetModel(ref.name)
        val bytes = pkg.bytes(ref.part, 64L * 1024 * 1024) ?: throw java.io.IOException("This sheet is too large to display.")
        val rels = Rels.read(pkg, ref.part)
        val p = XmlPull.fromBytes(bytes)
        val links = HashMap<String, String>()
        var drawingId: String? = null
        try {
            var rowNo = 0; var colNo = 0
            var cellT: String? = null; var cellS = 0; var cellRef: String? = null
            var v: StringBuilder? = null; var inV = false; var inIs = false; var inIsT = false
            var stored = 0
            val fmtResolved = HashMap<Int, Pair<String, Boolean>>()
            loop@ while (true) when (p.next()) {
                XmlPull.Event.START -> {
                    fun at(n: String): String? { for (i in 0 until p.attributeCount) { val an = p.attributeName(i); if (an == n || an.substringAfter(':') == n) return p.attributeValue(i) }; return null }
                    when (p.name.substringAfter(':')) {
                        "sheetFormatPr" -> {
                            at("defaultColWidth")?.toDoubleOrNull()?.let { m.defaultColPx = it * 7 + 5 } ?: at("baseColWidth")?.toDoubleOrNull()?.let { m.defaultColPx = (it + 0.43) * 7 + 5 }
                            at("defaultRowHeight")?.toDoubleOrNull()?.let { m.defaultRowPx = it * 4 / 3 }
                        }
                        "sheetView" -> if (at("showGridLines") == "0" || at("showGridLines") == "false") m.showGrid = false
                        "pane" -> if (at("state") == "frozen" || at("state") == "frozenSplit") {
                            m.freezeCols = at("xSplit")?.toDoubleOrNull()?.toInt()?.coerceIn(0, 50) ?: 0
                            m.freezeRows = at("ySplit")?.toDoubleOrNull()?.toInt()?.coerceIn(0, 200) ?: 0
                        }
                        "col" -> {
                            val mn = at("min")?.toIntOrNull() ?: 1; val mx = (at("max")?.toIntOrNull() ?: mn).coerceAtMost(SheetHtml.MAX_COLS)
                            val w = (at("width")?.toDoubleOrNull() ?: 0.0) * 7 + 5
                            val hid = at("hidden").let { it == "1" || it == "true" }
                            for (c in mn..mx) m.cols[c] = SheetModel.Col(if (w > 5) w else m.defaultColPx, hid)
                        }
                        "row" -> {
                            rowNo = at("r")?.toIntOrNull() ?: (rowNo + 1); colNo = 0
                            val hid = at("hidden").let { it == "1" || it == "true" }
                            val ht = at("ht")?.toDoubleOrNull()?.let { it * 4 / 3 }
                            if (hid || ht != null) m.row(rowNo).also { it.hidden = hid; it.heightPx = ht }
                        }
                        "c" -> {
                            cellRef = at("r"); cellT = at("t"); cellS = at("s")?.toIntOrNull() ?: 0
                            colNo = cellRef?.let { colIndex(it) } ?: (colNo + 1)
                            v = null
                        }
                        "v" -> { inV = true; v = StringBuilder() }
                        "is" -> { inIs = true; v = StringBuilder() }
                        "t" -> if (inIs) inIsT = true
                        "mergeCell" -> at("ref")?.let { r -> parseRange(r)?.let { m.merges.add(it) } }
                        "hyperlink" -> {
                            val r = at("ref"); val rid = at("id")
                            val target = rid?.let { rels[it] }?.takeIf { it.external }?.target
                            if (r != null) {
                                val first = r.substringBefore(':')
                                target?.let { t -> if (t.startsWith("http://", true) || t.startsWith("https://", true) || t.startsWith("mailto:", true)) links[first] = t }
                            }
                        }
                        "drawing" -> drawingId = at("id")
                    }
                }
                XmlPull.Event.TEXT -> { if ((inV || inIsT) && v != null) v!!.append(p.text) }
                XmlPull.Event.END -> when (p.name.substringAfter(':')) {
                    "v" -> inV = false
                    "t" -> inIsT = false
                    "is" -> inIs = false
                    "c" -> {
                        val raw = v?.toString()
                        if (raw != null && raw.isNotEmpty() && stored < SheetHtml.MAX_CELLS + 5000 && colNo in 1..SheetHtml.MAX_COLS && rowNo > 0) {
                            stored++
                            val xf = xfs.getOrNull(cellS)
                            val (code, isDate) = fmtResolved.getOrPut(cellS) { val c = formatCode(xf?.numFmtId ?: 0); c to NumFmt.isDate(c) }
                            var text: String; var kind = 's'
                            when (cellT) {
                                "s" -> text = raw.trim().toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: ""
                                "str", "inlineStr" -> text = raw
                                "b" -> { text = if (raw.trim() == "1") "TRUE" else "FALSE"; kind = 'b' }
                                "e" -> { text = raw; kind = 'b' }
                                "d" -> text = raw
                                else -> { val d = raw.trim().toDoubleOrNull(); if (d != null) { text = NumFmt.format(code, d, date1904); kind = 'n' } else text = raw }
                            }
                            val horizontal = xf?.align?.a("horizontal")
                            val align = when (horizontal) { "left" -> 'l'; "center", "centerContinuous" -> 'c'; "right" -> 'r'; "justify" -> 'j'; else -> if (kind == 'n') 'r' else if (kind == 'b') 'c' else 'l' }
                            val ref = cellRef
                            m.put(rowNo, colNo, SheetModel.Cell(text, align, m.css(cssFor(cellS)), ref?.let { links[it] }, numeric = kind == 'n'))
                        } else if (raw.isNullOrEmpty() && (cellS != 0) && colNo in 1..SheetHtml.MAX_COLS && rowNo > 0 && stored < SheetHtml.MAX_CELLS + 5000) {
                            // styled empty cell (fills / borders show)
                            val css = cssFor(cellS)
                            if (css.contains("background") || css.contains("border")) { stored++; m.put(rowNo, colNo, SheetModel.Cell("", 'l', m.css(css))) }
                        }
                        cellT = null; v = null
                    }
                }
                XmlPull.Event.EOF -> break@loop
            }
        } finally { p.close() }
        // hyperlinks arrive after sheetData: attach them now
        for ((ref, url) in links) {
            val (r, c) = cellPos(ref) ?: continue
            val cell = m.rows[r]?.cells?.get(c) ?: continue
            m.rows[r]!!.cells[c] = SheetModel.Cell(cell.text, cell.align, cell.css, url, cell.numeric)
        }
        drawingId?.let { rels[it]?.target }?.let { drawing(it, m) }
        return m
    }

    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) { if (ch in 'A'..'Z') n = n * 26 + (ch - 'A' + 1) else if (ch in 'a'..'z') n = n * 26 + (ch - 'a' + 1) else break }
        return n
    }

    private fun cellPos(ref: String): Pair<Int, Int>? {
        val c = colIndex(ref); val r = ref.dropWhile { it.isLetter() }.toIntOrNull() ?: return null
        return if (c > 0) r to c else null
    }

    private fun parseRange(ref: String): IntArray? {
        val a = cellPos(ref.substringBefore(':')) ?: return null
        val b = cellPos(ref.substringAfter(':')) ?: a
        return intArrayOf(a.first, a.second, b.first, b.second)
    }

    // ------------------------------------------------------------------ drawings (pictures, charts)

    private fun drawing(part: String, m: SheetModel) {
        val root = pkg.bytes(part, 8L * 1024 * 1024)?.let { runCatching { XNode.parse(it) }.getOrNull() } ?: return
        val rels = Rels.read(pkg, part)
        val budget = Budget(maxImageBytes = 12L * 1024 * 1024)
        val imgs = ImageCache(pkg, encoder, budget)
        var count = 0
        for (anchor in root.elements()) {
            if (count >= 24) break
            val pic = anchor.child("pic")
            val gf = anchor.child("graphicFrame")
            fun extent(n: XNode?, dw: Double, dh: Double): Pair<Double, Double> {
                val e = n?.find("ext")
                val cx = e?.a("cx")?.toDoubleOrNull(); val cy = e?.a("cy")?.toDoubleOrNull()
                return if (cx != null && cy != null && cx > 0 && cy > 0) (cx / 9525.0) to (cy / 9525.0) else dw to dh
            }
            if (pic != null) {
                val blip = pic.find("blip") ?: continue
                val src = imgs.src(rels[blip.q("r:embed") ?: blip.a("embed")]?.target) ?: continue
                val (w, _) = extent(pic.child("spPr"), 320.0, 200.0)
                m.extras.add(SheetModel.Extra("<div class=\"xo\"><img alt=\"\" src=\"$src\" style=\"width:${Html.px(w)}\"></div>")); count++
            } else if (gf != null) {
                val cn = gf.find("chart") ?: continue
                val cpart = rels[cn.q("r:id") ?: cn.a("id")]?.target ?: continue
                val (w, h) = extent(gf.child("xfrm"), 480.0, 300.0)
                val svg = ChartRenderer.render(pkg, cpart, w.coerceIn(200.0, 900.0), h.coerceIn(140.0, 600.0), theme.accents) ?: continue
                m.extras.add(SheetModel.Extra("<div class=\"xo\">$svg</div>")); count++
            }
        }
    }

    companion object {
        private val INDEXED = listOf(
            "000000", "FFFFFF", "FF0000", "00FF00", "0000FF", "FFFF00", "FF00FF", "00FFFF", "000000", "FFFFFF", "FF0000", "00FF00", "0000FF", "FFFF00", "FF00FF", "00FFFF",
            "800000", "008000", "000080", "808000", "800080", "008080", "C0C0C0", "808080", "9999FF", "993366", "FFFFCC", "CCFFFF", "660066", "FF8080", "0066CC", "CCCCFF",
            "000080", "FF00FF", "FFFF00", "00FFFF", "800080", "800000", "008080", "0000FF", "00CCFF", "CCFFFF", "CCFFCC", "FFFF99", "99CCFF", "FF99CC", "CC99FF", "FFCC99",
            "3366FF", "33CCCC", "99CC00", "FFCC00", "FF9900", "FF6600", "666699", "969696", "003366", "339966", "003300", "333300", "993300", "993366", "333399", "333333"
        )
    }
}
