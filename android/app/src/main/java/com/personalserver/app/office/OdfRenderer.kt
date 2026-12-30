package com.personalserver.app.office

import java.util.Locale

/** ODF named / automatic styles with parent chains, resolved to CSS fragments. */
internal class OdfStyles(vararg roots: XNode?) {
    class S(val name: String, val family: String, val parent: String?, val node: XNode, val listStyle: String?)

    private val byKey = HashMap<String, S>()      // "family|name"
    val listStyles = HashMap<String, XNode>()
    val pageLayouts = HashMap<String, XNode>()
    val masterPages = ArrayList<XNode>()
    val fillImages = HashMap<String, String>()

    init {
        for (root in roots) {
            root ?: continue
            for (holder in listOf("styles", "automatic-styles", "master-styles")) root.child(holder)?.let { h ->
                for (n in h.elements()) when (n.local) {
                    "style" -> n.a("name")?.let { byKey["${n.a("family") ?: ""}|$it"] = S(it, n.a("family") ?: "", n.a("parent-style-name"), n, n.a("list-style-name")) }
                    "default-style" -> n.a("family")?.let { byKey["${it}|#default"] = S("#default", it, null, n, null) }
                    "list-style" -> n.a("name")?.let { listStyles[it] = n }
                    "page-layout" -> n.a("name")?.let { pageLayouts[it] = n }
                    "master-page" -> masterPages.add(n)
                    "fill-image" -> n.a("name")?.let { nm -> n.a("href")?.let { href -> fillImages[nm] = href } }
                }
            }
        }
    }

    fun get(family: String, name: String?): S? = if (name == null) null else byKey["$family|$name"]

    /** Parent-most first; includes the family's default style. */
    fun chain(family: String, name: String?): List<S> {
        val out = ArrayList<S>()
        var cur = name; val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) { val s = get(family, cur) ?: break; out.add(0, s); cur = s.parent }
        byKey["$family|#default"]?.let { out.add(0, it) }
        return out
    }

    /** First value of an attribute found in the chain's property blocks (later overrides earlier). */
    fun prop(chain: List<S>, block: String, attr: String): String? {
        for (i in chain.indices.reversed()) chain[i].node.child(block)?.a(attr)?.let { return it }
        return null
    }

    fun blockNodes(chain: List<S>, block: String): List<XNode> = chain.mapNotNull { it.node.child(block) }
}

internal object Odf {
    /** Length with unit → points. */
    fun pt(v: String?): Double? {
        if (v == null) return null
        val s = v.trim()
        val n = s.takeWhile { it.isDigit() || it == '.' || it == '-' }.toDoubleOrNull() ?: return null
        return when (s.substring(s.indexOfFirst { it.isLetter() || it == '%' }.let { if (it < 0) s.length else it })) {
            "cm" -> n * 28.3465; "mm" -> n * 2.83465; "in" -> n * 72.0; "pt" -> n; "pc" -> n * 12.0; "px" -> n * 0.75; "" -> n; else -> null
        }
    }

    fun border(v: String?): String? {
        if (v == null || v == "none" || v == "0") return null
        val parts = v.trim().split(Regex("\\s+"))
        if (parts.size < 3) return null
        val w = pt(parts[0]) ?: return null
        val color = Html.cssColor(parts[2]) ?: "#000000"
        val style = when (parts[1]) { "double" -> "double"; "dotted" -> "dotted"; "dashed" -> "dashed"; else -> "solid" }
        return "${Html.pt(maxOf(w, 0.5))} $style $color"
    }

    /** Text properties of a style chain as CSS. */
    fun textCss(st: OdfStyles, chain: List<OdfStyles.S>, scalePt: Double = 1.0): String {
        val sb = StringBuilder()
        fun p(a: String) = st.prop(chain, "text-properties", a)
        if (p("font-weight") == "bold") sb.append("font-weight:700;") else if (p("font-weight") == "normal") sb.append("font-weight:400;")
        if (p("font-style") == "italic" || p("font-style") == "oblique") sb.append("font-style:italic;") else if (p("font-style") == "normal") sb.append("font-style:normal;")
        val deco = ArrayList<String>()
        p("text-underline-style")?.let { if (it != "none") deco.add("underline") }
        p("text-line-through-style")?.let { if (it != "none") deco.add("line-through") }
        if (deco.isNotEmpty()) sb.append("text-decoration:${deco.joinToString(" ")};")
        else if (p("text-underline-style") == "none" || p("text-line-through-style") == "none") sb.append("text-decoration:none;")
        Html.cssColor(p("color"))?.let { sb.append("color:$it;") }
        p("font-size")?.let { fs -> if (fs.endsWith("%")) fs.removeSuffix("%").toDoubleOrNull()?.let { sb.append("font-size:${Html.num(it)}%;") } else pt(fs)?.let { sb.append("font-size:${Html.pt(it * scalePt)};") } }
        Html.fontStack(p("font-name") ?: p("font-family"))?.let { sb.append("font-family:$it;") }
        p("background-color")?.let { if (it != "transparent") Html.cssColor(it)?.let { c -> sb.append("background:$c;") } }
        p("text-position")?.let { tp -> val first = tp.trim().split(' ').firstOrNull(); if (first == "super" || first?.startsWith("+") == true) sb.append("vertical-align:super;font-size:0.75em;") else if (first == "sub" || first?.startsWith("-") == true) sb.append("vertical-align:sub;font-size:0.75em;") }
        if (p("text-transform") == "uppercase") sb.append("text-transform:uppercase;")
        if (p("font-variant") == "small-caps") sb.append("font-variant:small-caps;")
        pt(p("letter-spacing"))?.let { sb.append("letter-spacing:${Html.pt(it * scalePt)};") }
        if (p("display") == "none") sb.append("display:none;")
        return sb.toString()
    }

    fun paraCss(st: OdfStyles, chain: List<OdfStyles.S>, scalePt: Double = 1.0): String {
        val sb = StringBuilder()
        fun p(a: String) = st.prop(chain, "paragraph-properties", a)
        p("text-align")?.let { sb.append("text-align:").append(when (it) { "end", "right" -> "end"; "center" -> "center"; "justify" -> "justify"; else -> "start" }).append(';') }
        pt(p("margin-left"))?.let { sb.append("margin-inline-start:${Html.pt(it * scalePt)};") }
        pt(p("margin-right"))?.let { sb.append("margin-inline-end:${Html.pt(it * scalePt)};") }
        pt(p("margin-top"))?.let { sb.append("margin-top:${Html.pt(it * scalePt)};") }
        pt(p("margin-bottom"))?.let { sb.append("margin-bottom:${Html.pt(it * scalePt)};") }
        pt(p("text-indent"))?.let { sb.append("text-indent:${Html.pt(it * scalePt)};") }
        p("line-height")?.let { lh -> if (lh.endsWith("%")) lh.removeSuffix("%").toDoubleOrNull()?.let { sb.append("line-height:${Html.num(it / 100.0 * 1.15)};") } else pt(lh)?.let { sb.append("line-height:${Html.pt(it * scalePt)};") } }
        p("background-color")?.let { if (it != "transparent") Html.cssColor(it)?.let { c -> sb.append("background:$c;") } }
        border(p("border"))?.let { sb.append("border:$it;padding:2pt;") }
        for (side in listOf("top", "bottom", "left", "right")) border(p("border-$side"))?.let { sb.append("border-$side:$it;") }
        return sb.toString()
    }
}

/** ODT → HTML. */
internal class OdtRenderer(private val pkg: OfficePackage, private val encoder: ImageEncoder) {
    private val content = XNode.parse(pkg.bytes("content.xml") ?: throw OfficeEngine.EmptyDocument("This file has no content part."))
    private val styles = OdfStyles(XNode.parse(pkg.bytes("styles.xml", 16L * 1024 * 1024) ?: "<x/>".toByteArray()), content)
    private val body = content.child("body")?.child("text") ?: throw OfficeEngine.UnsupportedFormat("This is not an OpenDocument text file.")
    val title: String = pkg.bytes("meta.xml", 1L * 1024 * 1024)?.let { b -> runCatching { XNode.parse(b).find("title")?.allText()?.trim() }.getOrNull() }?.takeIf { it.isNotBlank() } ?: "Document"

    private lateinit var budget: Budget
    private lateinit var imgs: ImageCache
    private var alt = false
    private val notes = ArrayList<XNode>()
    private var pageWidthPt = 595.0

    private fun chain(family: String, name: String?): List<OdfStyles.S> = styles.chain(family, name)
    private fun prop(c: List<OdfStyles.S>, block: String, attr: String) = styles.prop(c, block, attr)
    private fun lists(name: String?): XNode? = if (name == null) null else styles.listStyles[name]

    fun viewportWidth(): Int = Math.ceil(pageWidthPt * 4.0 / 3.0).toInt() + 20

    fun render(theme: OfficeTheme, altLayout: Boolean, fit: Fit? = null): String {
        alt = altLayout; budget = Budget(); imgs = ImageCache(pkg, encoder, budget); notes.clear()
        val master = styles.masterPages.firstOrNull()
        val layout = master?.a("page-layout-name")?.let { styles.pageLayouts[it] }?.child("page-layout-properties")
        val w = Odf.pt(layout?.a("page-width")) ?: 595.0
        val h = Odf.pt(layout?.a("page-height")) ?: 842.0
        pageWidthPt = w
        val mt = Odf.pt(layout?.a("margin-top")) ?: 56.0; val mb = Odf.pt(layout?.a("margin-bottom")) ?: 56.0
        val ml = Odf.pt(layout?.a("margin-left")) ?: 56.0; val mr = Odf.pt(layout?.a("margin-right")) ?: 56.0
        val sb = StringBuilder()
        blocks(body, sb, 0)
        if (notes.isNotEmpty()) {
            sb.append("<div class=\"notes\"><hr>")
            notes.forEachIndexed { i, n -> sb.append("<div class=\"note\" id=\"fn_${i + 1}\"><sup>${i + 1}</sup> "); n.child("note-body")?.let { blocks(it, sb, 0) }; sb.append("</div>") }
            sb.append("</div>")
        }
        if (budget.truncated) sb.append("<div class=\"cut\">This document is very large, so only the first part is shown.</div>")
        val style = if (alt) "padding:${Html.pt(24.0)} ${Html.pt(18.0)}" else "width:${Html.pt(w)};min-height:${Html.pt(h)};padding:${Html.pt(mt)} ${Html.pt(mr)} ${Html.pt(mb)} ${Html.pt(ml)}"
        val page = if (alt) "<div class=\"paper\" style=\"$style\">$sb</div>" else {
            val k = 4.0 / 3.0
            Pager.section(Pager.Box(w * k, h * k, mt * k, mr * k, mb * k, ml * k, 48.0, 48.0), 1, null, style, false, null, null, null, null, false, sb.toString())
        }
        return Html.page(title, theme, if (alt) null else viewportWidth(), if (alt) CSS else CSS + Pager.CSS, if (alt) "<div class=\"alt\">$page</div>" else "<div class=\"doc\">$page</div>", fit, paged = !alt)
    }

    private fun blocks(parent: XNode, out: StringBuilder, depth: Int) {
        for (el in parent.elements()) {
            if (budget.exhausted) return
            when (el.local) {
                "p", "h" -> paragraph(el, out)
                "list" -> list(el, out, 0)
                "table" -> table(el, out)
                "section", "index-body", "table-of-content", "alphabetical-index", "illustration-index", "index" -> blocks(el, out, depth + 1)
                "frame" -> frame(el, out)
            }
        }
    }

    private fun paragraph(p: XNode, out: StringBuilder, label: String? = null, extraCss: String = "") {
        if (!budget.charge(60)) return
        val c = chain("paragraph", p.a("style-name"))
        val sb = StringBuilder(Odf.paraCss(styles, c))
        sb.append(Odf.textCss(styles, c))
        if (p.local == "h") { val lvl = (p.a("outline-level")?.toIntOrNull() ?: 1).coerceIn(1, 6); if (!sb.contains("font-size")) sb.append("font-size:${Html.num(listOf(200.0, 150.0, 125.0, 110.0, 100.0, 95.0)[lvl - 1])}%;"); if (!sb.contains("font-weight")) sb.append("font-weight:700;") }
        if (prop(c, "paragraph-properties", "break-before") == "page") out.append("<div class=\"pgbrk\"></div>")
        out.append("<p style=\"").append(sb).append(extraCss).append("\">")
        label?.let { out.append("<span class=\"lbl\">").append(Html.esc(it)).append("</span>") }
        val before = out.length
        inline(p, out)
        if (out.length == before && label == null) out.append("<br>")
        out.append("</p>")
        budget.charge(out.length - before)
    }

    private fun inline(parent: XNode, out: StringBuilder) {
        for (n in parent.children) {
            if (budget.exhausted) return
            if (n.name == "#text") { out.append(Html.esc(n.text.replace(Regex("[ \\t\\r\\n]+"), " "))); continue }
            when (n.local) {
                "span" -> {
                    val css = Odf.textCss(styles, chain("text", n.a("style-name")))
                    if (css.isNotEmpty()) out.append("<span style=\"").append(css).append("\">")
                    inline(n, out)
                    if (css.isNotEmpty()) out.append("</span>")
                }
                "a" -> {
                    val href = n.a("href")
                    val safe = href?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("mailto:", true) }
                    val anchor = href?.takeIf { it.startsWith("#") }?.let { "#bm_" + it.removePrefix("#").replace(Regex("[^A-Za-z0-9_-]"), "_") }
                    val target = safe ?: anchor
                    if (target != null) out.append("<a href=\"").append(Html.esc(target)).append("\">")
                    inline(n, out)
                    if (target != null) out.append("</a>")
                }
                "s" -> out.append("&nbsp;".repeat((n.a("c")?.toIntOrNull() ?: 1).coerceIn(1, 200)))
                "tab" -> out.append("<span class=\"tab\"></span>")
                "line-break" -> out.append("<br>")
                "bookmark", "bookmark-start" -> n.a("name")?.let { out.append("<a id=\"bm_").append(it.replace(Regex("[^A-Za-z0-9_-]"), "_")).append("\"></a>") }
                "note" -> { notes.add(n); val k = notes.size; out.append("<sup><a href=\"#fn_$k\">$k</a></sup>") }
                "frame" -> frame(n, out, inlineMode = true)
                "ruby" -> n.child("ruby-base")?.let { inline(it, out) }
                "soft-page-break", "page-number", "date", "time" -> {}
                else -> if (n.children.isNotEmpty()) inline(n, out)
            }
        }
    }

    private fun list(l: XNode, out: StringBuilder, level: Int) {
        val ls = lists(l.a("style-name"))
        val lvlNode = ls?.elements()?.firstOrNull { it.a("level")?.toIntOrNull() == level + 1 }
        var counter = (lvlNode?.a("start-value")?.toIntOrNull() ?: 1) - 1
        for (item in l.elements()) {
            if (item.local != "list-item" && item.local != "list-header") continue
            if (item.local == "list-item") counter = item.a("start-value")?.toIntOrNull()?.minus(1) ?: counter
            if (item.local == "list-item") counter++
            val props = lvlNode?.child("list-level-properties")
            val space = Odf.pt(props?.a("space-before")) ?: (level * 18.0 + 18.0)
            val minLabel = Odf.pt(props?.a("min-label-width")) ?: 18.0
            val label = if (item.local == "list-header") null else when (lvlNode?.local) {
                "list-level-style-number" -> {
                    val num = when (lvlNode.a("num-format")) { "a" -> Html.toAlpha(counter, false); "A" -> Html.toAlpha(counter, true); "i" -> Html.toRoman(counter, false); "I" -> Html.toRoman(counter, true); "" , null -> ""; else -> counter.toString() }
                    (lvlNode.a("num-prefix") ?: "") + num + (lvlNode.a("num-suffix") ?: "")
                }
                "list-level-style-bullet" -> lvlNode.a("bullet-char")?.let { if (it.firstOrNull()?.code in 0xE000..0xF8FF) "•" else it } ?: "•"
                else -> "•"
            }
            var firstPara = true
            for (c in item.elements()) when (c.local) {
                "p", "h" -> {
                    if (firstPara) { paragraph(c, out, label, "margin-inline-start:${Html.pt(space + minLabel)};text-indent:${Html.pt(-minLabel)};"); firstPara = false }
                    else paragraph(c, out, null, "margin-inline-start:${Html.pt(space + minLabel)};")
                }
                "list" -> list(c, out, level + 1)
            }
        }
    }

    private fun table(t: XNode, out: StringBuilder) {
        if (!budget.charge(200)) return
        val cols = ArrayList<Double>()
        fun collectCols(n: XNode) {
            for (c in n.elements()) when (c.local) {
                "table-column" -> { val rep = (c.a("number-columns-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 200); val w = Odf.pt(prop(chain("table-column", c.a("style-name")), "table-column-properties", "column-width")) ?: 0.0; repeat(rep) { cols.add(w) } }
                "table-header-columns", "table-columns" -> collectCols(c)
            }
        }
        collectCols(t)
        val tc = chain("table", t.a("style-name"))
        val tw = Odf.pt(prop(tc, "table-properties", "width"))
        val css = StringBuilder("border-collapse:collapse;")
        if (!alt && tw != null) css.append("width:${Html.pt(tw)};") else if (alt) css.append("width:100%;")
        when (prop(tc, "table-properties", "align")) { "center" -> css.append("margin-left:auto;margin-right:auto;"); "right" -> css.append("margin-left:auto;") }
        out.append("<table style=\"").append(css).append("\">")
        if (!alt && cols.any { it > 0 }) { out.append("<colgroup>"); cols.forEach { out.append("<col style=\"width:${Html.pt(it)}\">") }; out.append("</colgroup>") }
        out.append("<tbody>")
        fun rows(n: XNode) {
            for (r in n.elements()) when (r.local) {
                "table-row" -> {
                    val rep = (r.a("number-rows-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 50)
                    repeat(rep) {
                        if (!budget.charge(30)) return@repeat
                        val rc = chain("table-row", r.a("style-name"))
                        val h = Odf.pt(prop(rc, "table-row-properties", "row-height") ?: prop(rc, "table-row-properties", "min-row-height"))
                        out.append("<tr").append(if (h != null) " style=\"height:${Html.pt(h)}\"" else "").append(">")
                        for (c in r.elements()) if (c.local == "table-cell") cell(c, out)
                        out.append("</tr>")
                    }
                }
                "table-header-rows", "table-rows", "table-row-group" -> rows(r)
            }
        }
        rows(t)
        out.append("</tbody></table>")
    }

    private fun cell(c: XNode, out: StringBuilder) {
        val cc = chain("table-cell", c.a("style-name"))
        val css = StringBuilder()
        Html.cssColor(prop(cc, "table-cell-properties", "background-color"))?.let { css.append("background:$it;") }
        val allBorder = Odf.border(prop(cc, "table-cell-properties", "border"))
        for (side in listOf("top", "bottom", "left", "right")) (Odf.border(prop(cc, "table-cell-properties", "border-$side")) ?: allBorder)?.let { css.append("border-$side:$it;") }
        Odf.pt(prop(cc, "table-cell-properties", "padding"))?.let { css.append("padding:${Html.pt(it)};") } ?: css.append("padding:2pt 4pt;")
        when (prop(cc, "table-cell-properties", "vertical-align")) { "middle" -> css.append("vertical-align:middle;"); "bottom" -> css.append("vertical-align:bottom;"); else -> css.append("vertical-align:top;") }
        css.append(Odf.textCss(styles, cc))
        out.append("<td")
        c.a("number-columns-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { out.append(" colspan=\"$it\"") }
        c.a("number-rows-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { out.append(" rowspan=\"$it\"") }
        out.append(" style=\"").append(css).append("\">")
        val before = out.length
        blocks(c, out, 0)
        if (out.length == before) out.append("<br>")
        out.append("</td>")
    }

    private fun frame(f: XNode, out: StringBuilder, inlineMode: Boolean = false) {
        val w = Odf.pt(f.a("width")); val h = Odf.pt(f.a("height"))
        val wPx = w?.let { it * 4.0 / 3.0 }; val hPx = h?.let { it * 4.0 / 3.0 }
        val img = f.child("image")
        val ratio = if (wPx != null && hPx != null && hPx > 0) "aspect-ratio:${Html.num(wPx)}/${Html.num(hPx)};" else ""
        val anchor = f.a("anchor-type")
        val floatCss = if (!inlineMode || anchor == "paragraph" || anchor == "char") "" else ""
        if (img != null) {
            val href = img.a("href")
            val src = href?.takeIf { !it.startsWith("http", true) }?.let { imgs.src(it.removePrefix("./")) }
            if (src != null) out.append("<img alt=\"${Html.esc(f.child("desc")?.allText() ?: "")}\" src=\"$src\" style=\"vertical-align:bottom;${if (wPx != null) "width:${Html.px(wPx)};max-width:100%;$ratio" + "height:auto;" else "max-width:100%;"}$floatCss\">")
            else out.append("<span class=\"ph\" style=\"display:inline-flex;align-items:center;justify-content:center;width:${Html.px(wPx ?: 160.0)};max-width:100%;height:${Html.px(hPx ?: 90.0)}\">Image</span>")
            return
        }
        val tb = f.child("text-box")
        if (tb != null) { out.append("<span class=\"tbx\" style=\"display:inline-block;vertical-align:top;${if (wPx != null) "width:${Html.px(wPx)};max-width:100%;" else ""}\">"); blocks(tb, out, 0); out.append("</span>"); return }
        if (f.child("object") != null || f.child("object-ole") != null) out.append("<span class=\"ph\" style=\"display:inline-flex;align-items:center;justify-content:center;width:${Html.px(wPx ?: 200.0)};max-width:100%;height:${Html.px(hPx ?: 120.0)}\">Embedded object</span>")
    }

    companion object {
        private val CSS = """
            .doc{padding:12px 10px;display:flex;flex-direction:column;align-items:center}
            .alt{padding:0}
            .paper{background:#fff;color:#000;margin:0 auto 14px;font-family:'Carlito',Calibri,sans-serif;font-size:12pt;line-height:1.15;overflow-wrap:break-word}
            .alt .paper{max-width:860px;min-height:100vh;margin:0 auto;padding:18px 16px 32px!important;line-height:1.3}
            .alt .paper img{height:auto!important}
            .alt .paper table{max-width:100%}
            .paper p{margin:0}
            .paper img{max-width:100%}
            .paper a{color:#0B57A4}
            .tab{display:inline-block;width:36pt}
            .lbl{display:inline-block;min-width:1.5em;text-indent:0}
            .pgbrk{height:0;border-top:1px dashed #b9b9c4;margin:14pt -8pt}
            .notes{margin-top:24pt;font-size:9.5pt}.notes hr{border:0;border-top:1px solid #999;width:30%;margin:0 0 6pt}.note{margin:2pt 0}
            .tbx{border:1px solid #bbb;padding:4px 6px}
            .ph{border:1px dashed #9a9aa8;color:#777;font:12px sans-serif;background:#f4f4f6}
            .cut{padding:16px;text-align:center;opacity:.8;font:13px sans-serif}
        """.trimIndent().replace("\n", "")
    }
}

/** ODS → SheetModel. */
internal class OdsReader(private val pkg: OfficePackage, private val encoder: ImageEncoder) {
    private val content = XNode.parse(pkg.bytes("content.xml") ?: throw OfficeEngine.EmptyDocument("This file has no content part."))
    private val st = OdfStyles(XNode.parse(pkg.bytes("styles.xml", 16L * 1024 * 1024) ?: "<x/>".toByteArray()), content)
    private val tables = (content.child("body")?.child("spreadsheet") ?: throw OfficeEngine.UnsupportedFormat("This is not an OpenDocument spreadsheet.")).childs("table")
    val names: List<String> = tables.mapIndexed { i, t -> t.a("name") ?: "Sheet${i + 1}" }
    val count: Int get() = tables.size

    fun sheet(index: Int): SheetModel {
        val t = tables[index]
        val m = SheetModel(names[index])
        var colNo = 0
        fun cols(n: XNode) {
            for (c in n.elements()) when (c.local) {
                "table-column" -> {
                    val rep = (c.a("number-columns-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 1024)
                    val w = (Odf.pt(st.prop(st.chain("table-column", c.a("style-name")), "table-column-properties", "column-width")) ?: 0.0) * 4.0 / 3.0
                    val hid = c.a("visibility").let { it == "collapse" || it == "filter" }
                    for (k in 0 until rep) { colNo++; if (colNo <= SheetHtml.MAX_COLS) m.cols[colNo] = SheetModel.Col(if (w > 4) w else m.defaultColPx, hid) }
                }
                "table-header-columns", "table-columns", "table-column-group" -> cols(c)
            }
        }
        cols(t)
        var rowNo = 0
        var stored = 0
        fun rows(n: XNode) {
            for (r in n.elements()) when (r.local) {
                "table-row" -> {
                    val rep = (r.a("number-rows-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 100_000)
                    val rc = st.chain("table-row", r.a("style-name"))
                    val h = Odf.pt(st.prop(rc, "table-row-properties", "row-height"))?.let { it * 4.0 / 3.0 }
                    val hid = r.a("visibility").let { it == "collapse" || it == "filter" }
                    val hasContent = r.elements().any { c -> (c.local == "table-cell" || c.local == "covered-table-cell") && (c.a("value-type") != null || c.child("p") != null || c.a("number-columns-spanned") != null) }
                    if (!hasContent) { rowNo += rep; if (h != null || hid) for (k in 1..rep.coerceAtMost(200)) m.row(rowNo - rep + k).also { it.heightPx = h; it.hidden = hid }; continue }
                    for (k in 0 until rep.coerceAtMost(50)) {
                        rowNo++
                        if (stored > SheetHtml.MAX_CELLS) { m.truncated = true; break }
                        if (h != null || hid) m.row(rowNo).also { it.heightPx = h; it.hidden = hid }
                        var cn = 0
                        for (c in r.elements()) {
                            if (c.local != "table-cell" && c.local != "covered-table-cell") continue
                            val crep = (c.a("number-columns-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 1024)
                            val text = if (c.local == "table-cell") c.childs("p").joinToString("\n") { p -> p.allText() } else ""
                            val cc = st.chain("table-cell", c.a("style-name"))
                            val spanC = c.a("number-columns-spanned")?.toIntOrNull() ?: 1; val spanR = c.a("number-rows-spanned")?.toIntOrNull() ?: 1
                            val styled = st.prop(cc, "table-cell-properties", "background-color") != null || st.prop(cc, "table-cell-properties", "border") != null
                            if (c.local == "table-cell" && (text.isNotEmpty() || styled)) {
                                val css = StringBuilder()
                                Html.cssColor(st.prop(cc, "table-cell-properties", "background-color"))?.let { css.append("background:$it;") }
                                val all = Odf.border(st.prop(cc, "table-cell-properties", "border"))
                                for (side in listOf("top", "bottom", "left", "right")) (Odf.border(st.prop(cc, "table-cell-properties", "border-$side")) ?: all)?.let { css.append("border-$side:$it;") }
                                when (st.prop(cc, "table-cell-properties", "vertical-align")) { "top" -> css.append("vertical-align:top!important;"); "middle" -> css.append("vertical-align:middle!important;") }
                                if (st.prop(cc, "table-cell-properties", "wrap-option") == "wrap") css.append("white-space:pre-wrap;overflow-wrap:break-word;text-overflow:clip;")
                                css.append(Odf.textCss(st, cc))
                                val vt = c.a("value-type")
                                val align = when (st.prop(cc, "paragraph-properties", "text-align")) { "end", "right" -> 'r'; "center" -> 'c'; "start", "left" -> 'l'; else -> if (vt == "float" || vt == "percentage" || vt == "currency" || vt == "date" || vt == "time") 'r' else if (vt == "boolean") 'c' else 'l' }
                                val link = c.find("a")?.a("href")?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                                for (d in 0 until crep.coerceAtMost(8)) {
                                    val col = cn + d + 1
                                    if (col <= SheetHtml.MAX_COLS) { m.put(rowNo, col, SheetModel.Cell(text, align, m.css(css.toString()), link, numeric = vt == "float" || vt == "percentage" || vt == "currency" || vt == "date" || vt == "time")); stored++ }
                                }
                                if (spanC > 1 || spanR > 1) m.merges.add(intArrayOf(rowNo, cn + 1, rowNo + spanR - 1, cn + spanC))
                            }
                            cn += crep
                        }
                    }
                }
                "table-header-rows", "table-rows", "table-row-group" -> rows(r)
            }
        }
        rows(t)
        // pictures anchored in the sheet
        val budget = Budget(maxImageBytes = 12L * 1024 * 1024); val imgs = ImageCache(pkg, encoder, budget)
        t.findAll("frame").take(12).forEach { f ->
            val href = f.child("image")?.a("href") ?: return@forEach
            val src = imgs.src(href.removePrefix("./")) ?: return@forEach
            val w = (Odf.pt(f.a("width")) ?: 240.0) * 4.0 / 3.0
            m.extras.add(SheetModel.Extra("<div class=\"xo\"><img alt=\"\" src=\"$src\" style=\"width:${Html.px(w)}\"></div>"))
        }
        return m
    }
}

/** ODP → slides, using the same 960px-wide canvas as PPTX. */
internal class OdpRenderer(private val pkg: OfficePackage, private val encoder: ImageEncoder) {
    private val content = XNode.parse(pkg.bytes("content.xml") ?: throw OfficeEngine.EmptyDocument("This file has no content part."))
    private val st = OdfStyles(XNode.parse(pkg.bytes("styles.xml", 16L * 1024 * 1024) ?: "<x/>".toByteArray()), content)
    private val pages = (content.child("body")?.child("presentation") ?: throw OfficeEngine.UnsupportedFormat("This is not an OpenDocument presentation.")).childs("page")
    val slideCount: Int get() = pages.size
    val title: String = pkg.bytes("meta.xml", 1L * 1024 * 1024)?.let { b -> runCatching { XNode.parse(b).find("title")?.allText()?.trim() }.getOrNull() }?.takeIf { it.isNotBlank() } ?: "Presentation"

    private val pageWpt: Double
    private val pageHpt: Double
    private val k: Double          // pt -> css px
    val slideHeightPx: Double
    init {
        val lp = st.masterPages.firstOrNull()?.a("page-layout-name")?.let { st.pageLayouts[it] }?.child("page-layout-properties")
        pageWpt = Odf.pt(lp?.a("page-width")) ?: 792.0
        pageHpt = Odf.pt(lp?.a("page-height")) ?: 446.0
        k = PptxRenderer.CANVAS_W / pageWpt
        slideHeightPx = pageHpt * k
    }
    val strideValue: Double get() = slideHeightPx + PptxRenderer.GAP
    val topValue: Double get() = PptxRenderer.TOP

    private lateinit var budget: Budget
    private lateinit var imgs: ImageCache

    fun notes(i: Int): String? = pages.getOrNull(i)?.child("notes")?.findAll("p")?.joinToString("\n") { it.allText() }?.trim()?.ifEmpty { null }

    fun render(theme: OfficeTheme, all: Boolean, only: Int, fit: Fit? = null): String {
        budget = Budget(); imgs = ImageCache(pkg, encoder, budget)
        val sb = StringBuilder(if (all) "<div class=\"deck\">" else "<div class=\"deck one\">")
        val idx = if (all) pages.indices else (only.coerceIn(0, (pages.size - 1).coerceAtLeast(0))..only.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
        for (i in idx) { if (budget.exhausted) break; slide(i, sb) }
        sb.append("</div>")
        if (pages.isEmpty()) sb.append("<div class=\"cut\">This presentation has no slides.</div>")
        return Html.page(title, theme, PptxRenderer.CANVAS_W.toInt() + 24, CSS.replace("%H%", Html.px(slideHeightPx)) + PptxRenderer.fitCss(fit), sb.toString(), fit, if (all) null else slideHeightPx)
    }

    private fun slide(i: Int, out: StringBuilder) {
        val pg = pages[i]
        val bgChain = st.chain("drawing-page", pg.a("style-name"))
        var bg = "#FFFFFF"
        st.prop(bgChain, "drawing-page-properties", "fill-color")?.let { Html.cssColor(it)?.let { c -> bg = c } }
        if (st.prop(bgChain, "drawing-page-properties", "fill") == "none") bg = "#FFFFFF"
        out.append("<section class=\"slide\" id=\"s${i + 1}\" style=\"background:$bg\">")
        val master = st.masterPages.firstOrNull { it.a("name") == pg.a("master-page-name") }
        master?.elements()?.filter { it.a("class") == null }?.forEach { shape(it, out) }
        pg.elements().forEach { shape(it, out) }
        out.append("</section>")
        budget.charge(out.length)
    }

    private fun shape(n: XNode, out: StringBuilder, ox: Double = 0.0, oy: Double = 0.0) {
        if (budget.exhausted) return
        when (n.local) {
            "g" -> n.elements().forEach { shape(it, out, ox, oy) }
            "frame", "rect", "ellipse", "circle", "custom-shape", "line", "connector", "polygon", "polyline", "path" -> {
                val x: Double; val y: Double; var w: Double; var h: Double
                if (n.local == "line" || n.local == "connector") {
                    val x1 = Odf.pt(n.a("x1")) ?: 0.0; val y1 = Odf.pt(n.a("y1")) ?: 0.0; val x2 = Odf.pt(n.a("x2")) ?: 0.0; val y2 = Odf.pt(n.a("y2")) ?: 0.0
                    x = minOf(x1, x2); y = minOf(y1, y2); w = Math.abs(x2 - x1); h = Math.abs(y2 - y1)
                    val gs = st.chain("graphic", n.a("style-name"))
                    val color = Html.cssColor(st.prop(gs, "graphic-properties", "stroke-color")) ?: "#000000"
                    val sw = (Odf.pt(st.prop(gs, "graphic-properties", "stroke-width")) ?: 0.75) * k
                    val flip = (x2 < x1) != (y2 < y1)
                    out.append("<div class=\"a\" style=\"left:${Html.px((x) * k)};top:${Html.px(y * k)};width:${Html.px(maxOf(w * k, 1.0))};height:${Html.px(maxOf(h * k, 1.0))}\"><svg class=\"sv\" viewBox=\"0 0 ${Html.num(maxOf(w * k, 1.0))} ${Html.num(maxOf(h * k, 1.0))}\" width=\"${Html.num(maxOf(w * k, 1.0))}\" height=\"${Html.num(maxOf(h * k, 1.0))}\"><line x1=\"0\" y1=\"${if (flip) Html.num(h * k) else "0"}\" x2=\"${Html.num(w * k)}\" y2=\"${if (flip) "0" else Html.num(h * k)}\" stroke=\"$color\" stroke-width=\"${Html.num(maxOf(sw, 0.75))}\"/></svg></div>")
                    return
                }
                x = (Odf.pt(n.a("x")) ?: 0.0) + ox; y = (Odf.pt(n.a("y")) ?: 0.0) + oy
                w = Odf.pt(n.a("width")) ?: return; h = Odf.pt(n.a("height")) ?: return
                val gs = st.chain("graphic", n.a("style-name")).let { c -> if (n.a("style-name") == null) st.chain("presentation", n.a("style-name")) else c }.let { c ->
                    // presentation placeholders keep their style under the presentation family
                    val ps = st.chain("presentation", n.a("style-name")); if (ps.size > c.size) ps else c
                }
                val fillMode = st.prop(gs, "graphic-properties", "fill")
                val fillColor = Html.cssColor(st.prop(gs, "graphic-properties", "fill-color"))
                val strokeMode = st.prop(gs, "graphic-properties", "stroke")
                val strokeColor = Html.cssColor(st.prop(gs, "graphic-properties", "stroke-color"))
                val strokeW = (Odf.pt(st.prop(gs, "graphic-properties", "stroke-width")) ?: 0.75) * k
                val box = "left:${Html.px(x * k)};top:${Html.px(y * k)};width:${Html.px(w * k)};height:${Html.px(h * k)};"
                out.append("<div class=\"a\" style=\"$box\">")
                val isRound = n.local == "ellipse" || n.local == "circle" || n.child("enhanced-geometry")?.a("type") == "ellipse"
                val isRoundRect = n.child("enhanced-geometry")?.a("type") == "round-rectangle"
                val drawFill = fillMode == "solid" && fillColor != null
                val drawStroke = strokeMode != null && strokeMode != "none" && (n.local != "frame")
                if (n.local != "frame" && (drawFill || drawStroke)) {
                    val fw = maxOf(w * k, 1.0); val fh = maxOf(h * k, 1.0)
                    out.append("<svg class=\"sv\" viewBox=\"0 0 ${Html.num(fw)} ${Html.num(fh)}\" width=\"${Html.num(fw)}\" height=\"${Html.num(fh)}\">")
                    val paint = "fill=\"${if (drawFill) fillColor else "none"}\" stroke=\"${if (drawStroke) (strokeColor ?: "#3465A4") else "none"}\" stroke-width=\"${Html.num(maxOf(strokeW, 0.75))}\""
                    if (isRound) out.append("<ellipse cx=\"${Html.num(fw / 2)}\" cy=\"${Html.num(fh / 2)}\" rx=\"${Html.num(fw / 2)}\" ry=\"${Html.num(fh / 2)}\" $paint/>")
                    else out.append("<rect width=\"${Html.num(fw)}\" height=\"${Html.num(fh)}\" ${if (isRoundRect) "rx=\"${Html.num(minOf(fw, fh) * 0.15)}\"" else ""} $paint/>")
                    out.append("</svg>")
                }
                val img = n.child("image")
                if (img != null) {
                    imgs.src(img.a("href")?.removePrefix("./"))?.let { src -> out.append("<img src=\"$src\" alt=\"\" style=\"position:absolute;left:0;top:0;width:100%;height:100%;object-fit:fill\">") }
                        ?: out.append("<div class=\"ph\" style=\"width:100%;height:100%\">Image</div>")
                }
                val tb = n.child("text-box") ?: n
                val hasText = tb.children.any { it.local == "p" || it.local == "list" }
                if (hasText) {
                    val va = st.prop(gs, "graphic-properties", "textarea-vertical-align")
                    val pad = Odf.pt(st.prop(gs, "graphic-properties", "padding-left")) ?: 4.0
                    out.append("<div class=\"tx\" style=\"position:absolute;left:0;top:0;width:100%;height:100%;display:flex;flex-direction:column;justify-content:${when (va) { "middle" -> "center"; "bottom" -> "flex-end"; else -> "flex-start" }};padding:${Html.px(pad * k * 0.6)};")
                    out.append(Odf.textCss(st, gs, k)).append(if (!Odf.textCss(st, gs, k).contains("font-size")) "font-size:${Html.px(18 * k)};" else "").append("\">")
                    odpBlocks(tb, out)
                    out.append("</div>")
                }
                n.child("table")?.let { tableInFrame(it, out) }
                if (n.local == "frame" && n.child("object") != null && img == null) out.append("<div class=\"ph\" style=\"width:100%;height:100%\">Embedded object</div>")
                out.append("</div>")
            }
        }
    }

    private fun odpBlocks(parent: XNode, out: StringBuilder) {
        for (el in parent.elements()) when (el.local) {
            "p", "h" -> {
                val c = st.chain("paragraph", el.a("style-name"))
                out.append("<div class=\"p\" style=\"").append(Odf.paraCss(st, c, k)).append(Odf.textCss(st, c, k)).append("\">")
                val before = out.length; odpInline(el, out); if (out.length == before) out.append("<br>"); out.append("</div>")
            }
            "list" -> {
                for (item in el.elements()) for (c in item.elements()) when (c.local) {
                    "p", "h" -> { val cc = st.chain("paragraph", c.a("style-name")); out.append("<div class=\"p\" style=\"margin-inline-start:${Html.px(18 * k)};text-indent:${Html.px(-14 * k)};").append(Odf.paraCss(st, cc, k)).append(Odf.textCss(st, cc, k)).append("\">• "); odpInline(c, out); out.append("</div>") }
                    "list" -> odpBlocks(item, out)
                }
            }
        }
    }

    private fun odpInline(p: XNode, out: StringBuilder) {
        for (n in p.children) {
            if (n.name == "#text") { out.append(Html.esc(n.text)); continue }
            when (n.local) {
                "span" -> { val css = Odf.textCss(st, st.chain("text", n.a("style-name")), k); out.append("<span style=\"").append(css).append("\">"); odpInline(n, out); out.append("</span>") }
                "a" -> { val h = n.a("href")?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }; if (h != null) out.append("<a href=\"${Html.esc(h)}\">"); odpInline(n, out); if (h != null) out.append("</a>") }
                "s" -> out.append("&nbsp;".repeat((n.a("c")?.toIntOrNull() ?: 1).coerceIn(1, 100)))
                "tab" -> out.append("&emsp;")
                "line-break" -> out.append("<br>")
                else -> if (n.children.isNotEmpty()) odpInline(n, out)
            }
        }
    }

    private fun tableInFrame(t: XNode, out: StringBuilder) {
        val cols = ArrayList<Double>()
        t.childs("table-column").forEach { c -> val rep = (c.a("number-columns-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 100); val w = Odf.pt(st.prop(st.chain("table-column", c.a("style-name")), "table-column-properties", "column-width")) ?: 60.0; repeat(rep) { cols.add(w * k) } }
        out.append("<table class=\"tb\"><colgroup>").append(cols.joinToString("") { "<col style=\"width:${Html.px(it)}\">" }).append("</colgroup><tbody>")
        for (r in t.childs("table-row")) {
            out.append("<tr>")
            for (c in r.childs("table-cell")) {
                val cc = st.chain("table-cell", c.a("style-name"))
                val css = StringBuilder()
                Html.cssColor(st.prop(cc, "table-cell-properties", "background-color"))?.let { css.append("background:$it;") }
                Odf.border(st.prop(cc, "table-cell-properties", "border"))?.let { css.append("border:$it;") }
                css.append("padding:${Html.px(3 * k)};")
                out.append("<td")
                c.a("number-columns-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { out.append(" colspan=\"$it\"") }
                c.a("number-rows-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { out.append(" rowspan=\"$it\"") }
                out.append(" style=\"").append(css).append("\">")
                odpBlocks(c, out)
                out.append("</td>")
            }
            out.append("</tr>")
        }
        out.append("</tbody></table>")
    }

    companion object {
        private val CSS = """
            .deck{width:960px;margin:0 auto;padding:12px 0 0}
            .deck.one{min-height:100vh;box-sizing:border-box;padding:0;display:flex;flex-direction:column;justify-content:center}
            .deck.one .slide{margin:0}
            .slide{position:relative;width:960px;height:%H%;margin:0 0 16px;overflow:hidden;font-family:'Carlito',Calibri,sans-serif;color:#000}
            .a{position:absolute}.sv{position:absolute;left:0;top:0;overflow:visible}
            .p{margin:0;overflow-wrap:break-word}
            .tb{border-collapse:collapse;table-layout:fixed;width:100%}
            .ph{display:flex;align-items:center;justify-content:center;border:1px dashed #9a9aa8;color:#777;font:13px sans-serif;background:rgba(150,150,160,.12)}
            .cut{padding:16px;text-align:center;opacity:.8;font:13px sans-serif}
        """.trimIndent().replace("\n", "")
    }
}
