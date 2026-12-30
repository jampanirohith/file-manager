package com.personalserver.app.office

import java.util.Locale

/** Word styles: docDefaults plus the basedOn chains of paragraph, character and table styles. */
internal class DocxStyles(root: XNode?) {
    class Style(val id: String, val type: String, val name: String, val basedOn: String?, val node: XNode)

    private val byId = HashMap<String, Style>()
    val defaultPPr: XNode? = root?.child("docDefaults")?.child("pPrDefault")?.child("pPr")
    val defaultRPr: XNode? = root?.child("docDefaults")?.child("rPrDefault")?.child("rPr")
    private var defaultPara: String? = null
    private var defaultTable: String? = null

    init {
        root?.childs("style")?.forEach { s ->
            val id = s.a("styleId") ?: return@forEach
            val st = Style(id, s.a("type") ?: "paragraph", s.child("name")?.a("val") ?: id, s.child("basedOn")?.a("val"), s)
            byId[id] = st
            if (s.a("default") == "1") {
                if (st.type == "paragraph") defaultPara = id
                if (st.type == "table") defaultTable = id
            }
        }
    }

    fun style(id: String?): Style? = if (id == null) null else byId[id]

    /** Base-most first. Cycles are cut. */
    fun chain(id: String?): List<Style> {
        val out = ArrayList<Style>()
        var cur = id
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur)) {
            val s = byId[cur] ?: break
            out.add(0, s)
            cur = s.basedOn
        }
        return out
    }

    fun paragraphStyleId(direct: String?): String? = direct ?: defaultPara
    fun tableStyleId(direct: String?): String? = direct ?: defaultTable
}

/** numbering.xml: levels per abstract list, restarts per numId. */
internal class DocxNumbering(root: XNode?) {
    class Level(val fmt: String, val text: String, val start: Int, val node: XNode)

    private val abstracts = HashMap<String, Map<Int, Level>>()
    private val numToAbstract = HashMap<String, String>()
    private val overrides = HashMap<String, Map<Int, Int>>()
    private val counters = HashMap<String, IntArray>()

    init {
        root?.childs("abstractNum")?.forEach { an ->
            val id = an.a("abstractNumId") ?: return@forEach
            val levels = HashMap<Int, Level>()
            an.childs("lvl").forEach { l ->
                val il = l.a("ilvl")?.toIntOrNull() ?: return@forEach
                levels[il] = Level(l.child("numFmt")?.a("val") ?: "decimal", l.child("lvlText")?.a("val") ?: "", l.child("start")?.a("val")?.toIntOrNull() ?: 1, l)
            }
            abstracts[id] = levels
        }
        root?.childs("num")?.forEach { n ->
            val id = n.a("numId") ?: return@forEach
            n.child("abstractNumId")?.a("val")?.let { numToAbstract[id] = it }
            val ov = HashMap<Int, Int>()
            n.childs("lvlOverride").forEach { o ->
                val il = o.a("ilvl")?.toIntOrNull() ?: return@forEach
                o.child("startOverride")?.a("val")?.toIntOrNull()?.let { ov[il] = it }
            }
            if (ov.isNotEmpty()) overrides[id] = ov
        }
    }

    fun reset() = counters.clear()

    fun level(numId: String, ilvl: Int): Level? = abstracts[numToAbstract[numId]]?.get(ilvl)

    /** Advances the counters for a list paragraph and returns its label. */
    fun next(numId: String, ilvl: Int): Pair<String, Level>? {
        val lvl = level(numId, ilvl) ?: return null
        val c = counters.getOrPut(numId) { IntArray(9) { -1 } }
        val il = ilvl.coerceIn(0, 8)
        val levels = abstracts[numToAbstract[numId]] ?: return null
        fun startOf(i: Int) = overrides[numId]?.get(i) ?: levels[i]?.start ?: 1
        c[il] = if (c[il] < 0) startOf(il) else c[il] + 1
        for (d in il + 1..8) c[d] = -1
        if (lvl.fmt == "none") return "" to lvl
        if (lvl.fmt == "bullet") return bullet(lvl.text, il) to lvl
        val sb = StringBuilder()
        var i = 0
        val t = lvl.text
        while (i < t.length) {
            val ch = t[i]
            if (ch == '%' && i + 1 < t.length && t[i + 1].isDigit()) {
                val n = t[i + 1] - '1'
                val lv = levels[n]
                val value = if (n in 0..8) (if (c[n] < 0) startOf(n) else c[n]) else 1
                sb.append(format(lv?.fmt ?: "decimal", value))
                i += 2
            } else { sb.append(ch); i++ }
        }
        return sb.toString() to lvl
    }

    private fun bullet(text: String, level: Int): String {
        val ch = text.firstOrNull() ?: return "•"
        return when {
            ch.code in 0xF000..0xF0FF || ch.code < 0x20 -> when (level % 3) { 0 -> "•"; 1 -> "◦"; else -> "▪" }
            ch == 'o' -> "◦"
            ch == '§' -> "▪"
            else -> ch.toString()
        }
    }

    private fun format(fmt: String, v: Int): String = when (fmt) {
        "lowerLetter" -> Html.toAlpha(v, false)
        "upperLetter" -> Html.toAlpha(v, true)
        "lowerRoman" -> Html.toRoman(v, false)
        "upperRoman" -> Html.toRoman(v, true)
        "decimalZero" -> if (v < 10) "0$v" else v.toString()
        else -> v.toString()
    }
}

/** DOCX → HTML. Parses once, renders per layout. */
internal class DocxRenderer(private val pkg: OfficePackage, private val encoder: ImageEncoder) {

    private val docPart = "word/document.xml"
    private val rels: Map<String, Rels.Rel> = Rels.read(pkg, docPart)
    private val root: XNode = XNode.parse(pkg.bytes(docPart) ?: throw java.io.IOException("This DOCX has no document part."))
    private val styles = DocxStyles(pkg.bytes("word/styles.xml", 8L * 1024 * 1024)?.let { runCatching { XNode.parse(it) }.getOrNull() })
    private val numbering = DocxNumbering(pkg.bytes("word/numbering.xml", 8L * 1024 * 1024)?.let { runCatching { XNode.parse(it) }.getOrNull() })
    private val footnoteNodes: Map<String, XNode> = loadNotes("word/footnotes.xml", "footnote")
    private val endnoteNodes: Map<String, XNode> = loadNotes("word/endnotes.xml", "endnote")
    private val pageBackground: String? = Html.cssColor(root.child("background")?.a("color"))

    val title: String = pkg.bytes("docProps/core.xml", 1L * 1024 * 1024)?.let { b ->
        runCatching { XNode.parse(b).child("title")?.allText()?.trim() }.getOrNull()
    }?.takeIf { it.isNotBlank() } ?: "Document"

    // per-render state
    private lateinit var budget: Budget
    private lateinit var imgs: ImageCache
    private var alt = false
    private val footIds = ArrayList<String>()
    private val endIds = ArrayList<String>()
    private var maxPageWidthPt = 612.0

    /** Complex fields being read (nesting allowed) and the kind of simple field being written; only page-number fields matter. */
    private class Field { val instr = StringBuilder(); var inResult = false; var kind = ' ' }
    private val fields = ArrayList<Field>()
    private var simpleKind = ' '

    /** 'p' = the page number, 'n' = the number of pages, ' ' = anything else. */
    private fun fieldKind(instr: String?): Char {
        val w = instr?.trim()?.uppercase(java.util.Locale.ROOT)?.split(Regex("[\\s\\\\]+"))?.firstOrNull() ?: return ' '
        return when (w) { "PAGE" -> 'p'; "NUMPAGES", "SECTIONPAGES" -> 'n'; else -> ' ' }
    }

    private fun pageFieldNow(): Char = simpleKind.takeIf { it != ' ' } ?: fields.lastOrNull { it.inResult && it.kind != ' ' }?.kind ?: ' '

    private fun loadNotes(part: String, tag: String): Map<String, XNode> {
        val b = pkg.bytes(part, 8L * 1024 * 1024) ?: return emptyMap()
        val r = runCatching { XNode.parse(b) }.getOrNull() ?: return emptyMap()
        return r.childs(tag).mapNotNull { n -> n.a("id")?.let { it to n } }.toMap()
    }

    class Section(val html: StringBuilder, val sect: XNode?)

    val viewportWidthPx: Int get() = Math.ceil(maxPageWidthPt * 4.0 / 3.0).toInt() + 20

    fun render(theme: OfficeTheme, altLayout: Boolean, fit: Fit? = null): String {
        alt = altLayout
        budget = Budget()
        imgs = ImageCache(pkg, encoder, budget)
        numbering.reset()
        footIds.clear(); endIds.clear(); fields.clear(); simpleKind = ' '

        val sections = ArrayList<Section>()
        var cur = Section(StringBuilder(), null)
        val bodyNode = root.child("body") ?: root
        for (el in bodyNode.elements()) {
            if (budget.exhausted) break
            when (el.local) {
                "p" -> {
                    block(el, cur.html)
                    val sp = el.child("pPr")?.child("sectPr")
                    if (sp != null) { sections.add(Section(cur.html, sp)); cur = Section(StringBuilder(), null) }
                }
                "tbl" -> table(el, cur.html)
                "sdt" -> el.child("sdtContent")?.elements()?.forEach { c ->
                    when (c.local) { "p" -> block(c, cur.html); "tbl" -> table(c, cur.html) }
                }
            }
        }
        val last = bodyNode.child("sectPr")
        if (cur.html.isNotEmpty() || sections.isEmpty()) sections.add(Section(cur.html, last))

        val out = StringBuilder()
        maxPageWidthPt = 0.0
        val notes = notesHtml()
        sections.forEachIndexed { idx, s ->
            val sect = s.sect ?: last
            val pg = pageProps(sect)
            maxPageWidthPt = maxOf(maxPageWidthPt, pg.w)
            val flow = StringBuilder(s.html.length + notes.length)
            flow.append(s.html)
            if (idx == sections.size - 1 && notes.isNotEmpty()) flow.append(notes)
            if (alt) {
                // Reading layout: one continuous column of the text itself; headers, footers and page numbers belong to printed pages.
                val css = StringBuilder("class=\"paper\" style=\"")
                css.append("padding:${Html.pt(pg.top)} ${Html.pt(pg.right)} ${Html.pt(pg.bottom)} ${Html.pt(pg.left)};")
                pageBackground?.let { css.append("background:$it;") }
                css.append("\">")
                out.append("<div ").append(css)
                out.append(flow)
                out.append("</div>")
            } else {
                // Page layout: the section's flow plus its page geometry. The page script cuts it into real pages (see [Pager]);
                // without it the section is one tall sheet, as printed width.
                val fallback = StringBuilder("width:${Html.pt(pg.w)};min-height:${Html.pt(pg.h)};")
                fallback.append("padding:${Html.pt(pg.top)} ${Html.pt(pg.right)} ${Html.pt(pg.bottom)} ${Html.pt(pg.left)};")
                if (pg.cols > 1) fallback.append("column-count:${pg.cols};column-gap:${Html.pt(pg.colGap)};")
                pageBackground?.let { fallback.append("background:$it;") }
                val titlePg = sect?.child("titlePg") != null
                val hFirst = if (titlePg) headerFooterPart(sect, "header", "first") else null
                val hDef = headerFooterPart(sect, "header", "default")
                val fFirst = if (titlePg) headerFooterPart(sect, "footer", "first") else null
                val fDef = headerFooterPart(sect, "footer", "default")
                out.append(Pager.section(
                    Pager.Box(pg.w * 4.0 / 3.0, pg.h * 4.0 / 3.0, pg.top * 4.0 / 3.0, pg.right * 4.0 / 3.0, pg.bottom * 4.0 / 3.0, pg.left * 4.0 / 3.0, pg.headerAt * 4.0 / 3.0, pg.footerAt * 4.0 / 3.0),
                    pg.cols, pageBackground, fallback.toString(), titlePg, hFirst, hDef, fFirst, fDef, firstIsShown = idx == 0 && titlePg, flow = flow.toString(),
                ))
            }
        }
        if (budget.truncated) out.append("<div class=\"cut\">This document is very large, so only the first part is shown.</div>")
        if (maxPageWidthPt <= 0.0) maxPageWidthPt = 612.0
        return Html.page(title, theme, if (alt) null else viewportWidthPx, CSS + if (alt) "" else Pager.CSS, out.toString().let { if (alt) "<div class=\"alt\">$it</div>" else "<div class=\"doc\">$it</div>" }, fit, paged = !alt)
    }

    // ---------------------------------------------------------------- pages / headers

    private class Page(val w: Double, val h: Double, val top: Double, val right: Double, val bottom: Double, val left: Double, val cols: Int, val colGap: Double, val headerAt: Double = 36.0, val footerAt: Double = 36.0)

    private fun pageProps(s: XNode?): Page {
        val sz = s?.child("pgSz"); val mar = s?.child("pgMar"); val cols = s?.child("cols")
        fun tw(n: XNode?, k: String, d: Double) = (n?.a(k)?.toDoubleOrNull() ?: d) / 20.0
        var w = tw(sz, "w", 12240.0); var h = tw(sz, "h", 15840.0)
        if (sz?.a("orient") == "landscape" && w < h) { val t = w; w = h; h = t }
        val left = tw(mar, "left", 1440.0); val right = tw(mar, "right", 1440.0)
        return Page(w.coerceIn(100.0, 3000.0), h.coerceIn(100.0, 4000.0), tw(mar, "top", 1440.0).coerceAtMost(h / 2), right.coerceAtMost(w / 3), tw(mar, "bottom", 1440.0).coerceAtMost(h / 2), left.coerceAtMost(w / 3),
            (cols?.a("num")?.toIntOrNull() ?: 1).coerceIn(1, 6), tw(cols, "space", 720.0), tw(mar, "header", 720.0).coerceIn(0.0, h / 3), tw(mar, "footer", 720.0).coerceIn(0.0, h / 3))
    }

    /** One header or footer part of a section by its reference type ("first", "default"), as HTML; null when there is none. */
    private fun headerFooterPart(s: XNode?, kind: String, type: String): String? {
        if (s == null) return null
        val pick = s.childs("${kind}Reference").firstOrNull { (it.a("type") ?: "default") == type } ?: return null
        val rel = rels[pick.q("r:id") ?: pick.a("id") ?: return null] ?: return null
        val node = pkg.bytes(rel.target, 4L * 1024 * 1024)?.let { runCatching { XNode.parse(it) }.getOrNull() } ?: return null
        val sb = StringBuilder()
        val partRels = Rels.read(pkg, rel.target)
        val saved = relOverride; relOverride = partRels
        try {
            for (el in node.elements()) when (el.local) { "p" -> block(el, sb); "tbl" -> table(el, sb) }
        } finally { relOverride = saved }
        return if (sb.isBlank()) null else sb.toString()
    }

    private var relOverride: Map<String, Rels.Rel>? = null
    private fun rel(id: String?): Rels.Rel? = if (id == null) null else (relOverride?.get(id) ?: rels[id])

    private fun notesHtml(): String {
        if (footIds.isEmpty() && endIds.isEmpty()) return ""
        val sb = StringBuilder("<div class=\"notes\"><hr>")
        fun list(ids: List<String>, nodes: Map<String, XNode>, prefix: String) {
            ids.forEachIndexed { i, id ->
                val n = nodes[id] ?: return@forEachIndexed
                sb.append("<div class=\"note\" id=\"${prefix}${i + 1}\"><sup>${i + 1}</sup> ")
                val inner = StringBuilder()
                n.elements().forEach { if (it.local == "p") block(it, inner, noteMode = true) }
                sb.append(inner).append("</div>")
            }
        }
        list(footIds, footnoteNodes, "fn_")
        if (endIds.isNotEmpty()) sb.append("<div class=\"notes-title\">Endnotes</div>")
        list(endIds, endnoteNodes, "en_")
        return sb.append("</div>").toString()
    }

    // ---------------------------------------------------------------- paragraphs

    private fun layerNodes(styleChain: List<DocxStyles.Style>, direct: XNode?, kind: String, defaults: XNode?): List<XNode> {
        val out = ArrayList<XNode>(4)
        defaults?.let { out.add(it) }
        for (s in styleChain) s.node.child(kind)?.let { out.add(it) }
        direct?.let { out.add(it) }
        return out
    }

    private fun last(layers: List<XNode>, local: String): XNode? {
        for (i in layers.indices.reversed()) layers[i].child(local)?.let { return it }
        return null
    }

    private fun block(p: XNode, out: StringBuilder, noteMode: Boolean = false) {
        if (!budget.charge(64)) return
        val pPr = p.child("pPr")
        val styleId = styles.paragraphStyleId(pPr?.child("pStyle")?.a("val"))
        val chain = styles.chain(styleId)
        val pl = layerNodes(chain, pPr, "pPr", styles.defaultPPr)
        // The paragraph-mark run properties belong to the pilcrow only; text defaults come from the style chain.
        val paraRl = layerNodes(chain, null, "rPr", styles.defaultRPr)

        val css = StringBuilder()
        val jc = last(pl, "jc")?.a("val")
        css.append("text-align:").append(when (jc) { "center" -> "center"; "right", "end" -> "end"; "both", "distribute", "thaiDistribute" -> "justify"; else -> "start" }).append(';')
        val ind = last(pl, "ind")
        var left = (ind?.a("left") ?: ind?.a("start"))?.toDoubleOrNull() ?: 0.0
        val right = (ind?.a("right") ?: ind?.a("end"))?.toDoubleOrNull() ?: 0.0
        var first = ind?.a("firstLine")?.toDoubleOrNull() ?: 0.0
        val hanging = ind?.a("hanging")?.toDoubleOrNull()
        if (hanging != null) first = -hanging

        // numbering
        var label: String? = null
        var labelWidth = 0.0
        val numPr = last(pl, "numPr")
        val numId = numPr?.child("numId")?.a("val")
        if (numId != null && numId != "0") {
            val il = numPr.child("ilvl")?.a("val")?.toIntOrNull() ?: 0
            numbering.next(numId, il)?.let { (text, lvl) ->
                label = text
                val lind = lvl.node.child("pPr")?.child("ind")
                if (ind?.a("left") == null && ind?.a("start") == null) left = (lind?.a("left") ?: lind?.a("start"))?.toDoubleOrNull() ?: left
                if (hanging == null && ind?.a("firstLine") == null) {
                    val h = lind?.a("hanging")?.toDoubleOrNull()
                    first = if (h != null) -h else (lind?.a("firstLine")?.toDoubleOrNull() ?: first)
                }
                labelWidth = if (first < 0) -first / 20.0 else 18.0
            }
        }
        if (left != 0.0) css.append("margin-inline-start:${Html.pt(left / 20.0)};")
        if (right != 0.0) css.append("margin-inline-end:${Html.pt(right / 20.0)};")
        if (first != 0.0) css.append("text-indent:${Html.pt(first / 20.0)};")

        val sp = last(pl, "spacing")
        val before = sp?.a("before")?.toDoubleOrNull() ?: 0.0
        val after = sp?.a("after")?.toDoubleOrNull() ?: 0.0
        css.append("margin-top:${Html.pt(before / 20.0)};margin-bottom:${Html.pt(after / 20.0)};")
        val line = sp?.a("line")?.toDoubleOrNull()
        if (line != null) {
            when (sp.a("lineRule")) {
                "exact" -> css.append("line-height:${Html.pt(line / 20.0)};")
                "atLeast" -> css.append("min-height:${Html.pt(line / 20.0)};line-height:1.15;")
                else -> css.append("line-height:${Html.num(line / 240.0)};")
            }
        }
        last(pl, "shd")?.a("fill")?.let { Html.cssColor(it)?.let { c -> css.append("background:$c;") } }
        last(pl, "pBdr")?.let { b ->
            for ((tag, cssSide) in listOf("top" to "top", "left" to "left", "bottom" to "bottom", "right" to "right")) {
                b.child(tag)?.let { border(it)?.let { v -> css.append("border-$cssSide:$v;padding-$cssSide:${Html.pt((it.a("space")?.toDoubleOrNull() ?: 1.0).coerceAtMost(31.0))};") } }
            }
        }
        val bidi = last(pl, "bidi")?.on() == true
        // paragraph text defaults (size / font / colour) from its style so empty lines have the right height
        runCss(paraRl, null)?.let { css.append(it) }
        if (last(pl, "pageBreakBefore")?.on() == true) out.append("<div class=\"pgbrk\"></div>")

        out.append("<p")
        if (bidi) out.append(" dir=\"rtl\"")
        out.append(" style=\"").append(css).append("\">")
        if (label != null) {
            out.append("<span class=\"lbl\" style=\"display:inline-block;min-width:${Html.pt(labelWidth)};text-indent:0\">").append(Html.esc(label!!)).append("</span>")
        }
        val before2 = out.length
        inline(p, paraRl, chain, out, noteMode)
        if (out.length == before2 && label == null) out.append("<br>")
        out.append("</p>")
        budget.charge(out.length - before2)
    }

    private fun border(b: XNode): String? {
        val v = b.a("val") ?: return null
        if (v == "nil" || v == "none") return null
        val sz = (b.a("sz")?.toDoubleOrNull() ?: 4.0) / 8.0
        val color = Html.cssColor(b.a("color")) ?: "#000000"
        val style = when (v) { "double" -> "double"; "dotted" -> "dotted"; "dashed", "dashSmallGap", "dotDash" -> "dashed"; else -> "solid" }
        val w = if (style == "double") maxOf(sz, 2.25) else maxOf(sz, 0.5)
        return "${Html.pt(w)} $style $color"
    }

    // ---------------------------------------------------------------- inline

    /** [baseR] = run-property layers inherited from defaults and the paragraph style. */
    private fun inline(parent: XNode, baseR: List<XNode>, chain: List<DocxStyles.Style>, out: StringBuilder, noteMode: Boolean) {
        for (el in parent.elements()) {
            if (budget.exhausted) return
            when (el.local) {
                "r" -> run(el, baseR, out, noteMode)
                "hyperlink" -> {
                    val r = rel(el.q("r:id"))
                    val anchor = el.a("anchor")
                    val href = when {
                        r != null && r.external -> safeUrl(r.target)
                        anchor != null -> "#bm_" + anchor.replace(Regex("[^A-Za-z0-9_-]"), "_")
                        else -> null
                    }
                    if (href != null) out.append("<a href=\"").append(Html.esc(href)).append("\">")
                    inline(el, baseR, chain, out, noteMode)
                    if (href != null) out.append("</a>")
                }
                "fldSimple" -> {
                    val saved = simpleKind
                    fieldKind(el.a("instr")).let { if (it != ' ') simpleKind = it }
                    try { inline(el, baseR, chain, out, noteMode) } finally { simpleKind = saved }
                }
                "ins", "smartTag", "customXml", "dir", "bdo" -> inline(el, baseR, chain, out, noteMode)
                "sdt" -> el.child("sdtContent")?.let { inline(it, baseR, chain, out, noteMode) }
                "bookmarkStart" -> el.a("name")?.let { out.append("<a id=\"bm_").append(it.replace(Regex("[^A-Za-z0-9_-]"), "_")).append("\"></a>") }
                "oMath", "oMathPara" -> out.append("<i>").append(Html.esc(el.findAll("t").joinToString("") { it.allText() })).append("</i>")
            }
        }
    }

    private fun safeUrl(u: String): String? {
        val l = u.trim()
        return if (l.startsWith("http://", true) || l.startsWith("https://", true) || l.startsWith("mailto:", true) || l.startsWith("tel:", true)) l else null
    }

    private fun run(r: XNode, baseR: List<XNode>, out: StringBuilder, noteMode: Boolean) {
        val rPr = r.child("rPr")
        val layers = ArrayList<XNode>(baseR)
        rPr?.child("rStyle")?.a("val")?.let { id -> styles.chain(id).forEach { s -> s.node.child("rPr")?.let { layers.add(it) } } }
        rPr?.let { layers.add(it) }
        val css = runCss(layers, baseR)
        val hidden = last(layers, "vanish")?.on() == true
        if (hidden) return
        val rtl = last(layers, "rtl")?.on() == true
        val open = css != null || rtl
        if (open) { out.append("<span"); if (rtl) out.append(" dir=\"rtl\""); if (css != null) out.append(" style=\"").append(css).append('"'); out.append('>') }
        for (c in r.elements()) when (c.local) {
            "fldChar" -> when (c.a("fldCharType")) {
                "begin" -> if (fields.size < 8) fields.add(Field())
                "separate" -> fields.lastOrNull()?.let { it.inResult = true; it.kind = fieldKind(it.instr.toString()) }
                "end" -> if (fields.isNotEmpty()) fields.removeAt(fields.size - 1)
            }
            "instrText" -> fields.lastOrNull()?.takeIf { !it.inResult && it.instr.length < 200 }?.instr?.append(c.allText())
            "t" -> {
                // The page number and page count are worked out per printed page by the page script; the saved text is the fallback.
                val kind = pageFieldNow()
                if (kind == ' ') out.append(Html.escSpaces(c.allText()))
                else out.append("<span class=\"pgn\" data-f=\"").append(kind).append("\">").append(Html.escSpaces(c.allText())).append("</span>")
            }
            "tab", "ptab" -> out.append("<span class=\"tab\"></span>")
            "br" -> when (c.a("type")) {
                "page" -> { out.append("</span>".takeIf { open } ?: ""); out.append("<span class=\"pgbrk-i\"></span>"); if (open) { out.append("<span"); if (css != null) out.append(" style=\"").append(css).append('"'); out.append('>') } }
                "column" -> {}
                else -> out.append("<br>")
            }
            "cr" -> out.append("<br>")
            "noBreakHyphen" -> out.append('\u2011')
            "softHyphen" -> out.append('\u00AD')
            "sym" -> out.append(symbol(c))
            "footnoteReference" -> if (!noteMode) c.a("id")?.let { id ->
                if (id in footnoteNodes) { footIds.add(id); val n = footIds.size; out.append("<sup><a href=\"#fn_$n\">$n</a></sup>") }
            }
            "endnoteReference" -> if (!noteMode) c.a("id")?.let { id ->
                if (id in endnoteNodes) { endIds.add(id); val n = endIds.size; out.append("<sup><a href=\"#en_$n\">$n</a></sup>") }
            }
            "drawing" -> drawing(c, out)
            "pict", "object" -> legacyPicture(c, out)
            "AlternateContent" -> (c.child("Choice") ?: c.child("Fallback"))?.let { ch ->
                ch.elements().forEach { e -> if (e.local == "drawing") drawing(e, out) else if (e.local == "pict") legacyPicture(e, out) }
            }
        }
        if (open) out.append("</span>")
    }

    private fun symbol(c: XNode): String {
        val code = c.a("char")?.toIntOrNull(16) ?: return ""
        return when { code in 0xF020..0xF0FF && code != 0xF0B7 -> (code - 0xF000).toChar().toString(); code == 0xF0B7 -> "•"; code in 0x20..0xFFFF -> code.toChar().toString(); else -> "•" }
    }

    /** CSS for a stack of run-property layers. [base] layers are those already applied by an enclosing element (skipped to avoid repetition). */
    private fun runCss(layers: List<XNode>, base: List<XNode>?): String? {
        val sb = StringBuilder()
        fun diff(local: String): XNode? {
            val n = last(layers, local) ?: return null
            if (base != null && last(base, local) === n) return null
            return n
        }
        diff("b")?.let { sb.append("font-weight:").append(if (it.on()) "700" else "400").append(';') }
        diff("i")?.let { sb.append("font-style:").append(if (it.on()) "italic" else "normal").append(';') }
        val deco = ArrayList<String>()
        val u = diff("u"); val st = diff("strike"); val dst = diff("dstrike")
        if (u != null && u.a("val") != "none") deco.add("underline")
        if ((st != null && st.on()) || (dst != null && dst.on())) deco.add("line-through")
        if (u != null || st != null || dst != null) sb.append("text-decoration:").append(if (deco.isEmpty()) "none" else deco.joinToString(" ")).append(';')
        diff("color")?.a("val")?.let { Html.cssColor(it)?.let { c -> sb.append("color:$c;") } }
        diff("sz")?.a("val")?.toDoubleOrNull()?.let { sb.append("font-size:${Html.pt(it / 2.0)};") }
        diff("rFonts")?.let { f -> Html.fontStack(f.a("ascii") ?: f.a("hAnsi") ?: f.a("cs"))?.let { sb.append("font-family:$it;") } }
        diff("highlight")?.a("val")?.let { v -> highlight(v)?.let { sb.append("background:$it;") } }
        diff("shd")?.a("fill")?.let { Html.cssColor(it)?.let { c -> sb.append("background:$c;") } }
        diff("vertAlign")?.a("val")?.let { when (it) { "superscript" -> sb.append("vertical-align:super;font-size:0.75em;"); "subscript" -> sb.append("vertical-align:sub;font-size:0.75em;") } }
        diff("caps")?.let { sb.append("text-transform:").append(if (it.on()) "uppercase" else "none").append(';') }
        diff("smallCaps")?.let { sb.append("font-variant:").append(if (it.on()) "small-caps" else "normal").append(';') }
        diff("spacing")?.a("val")?.toDoubleOrNull()?.let { sb.append("letter-spacing:${Html.pt(it / 20.0)};") }
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun highlight(v: String): String? = when (v) {
        "yellow" -> "#FFFF00"; "green" -> "#00FF00"; "cyan" -> "#00FFFF"; "magenta" -> "#FF00FF"; "red" -> "#FF0000"
        "blue" -> "#0000FF"; "darkBlue" -> "#000080"; "darkCyan" -> "#008080"; "darkGreen" -> "#008000"; "darkMagenta" -> "#800080"
        "darkRed" -> "#800000"; "darkYellow" -> "#808000"; "darkGray" -> "#808080"; "lightGray" -> "#C0C0C0"; "black" -> "#000000"; "white" -> "#FFFFFF"
        else -> null
    }

    // ---------------------------------------------------------------- pictures

    private fun drawing(d: XNode, out: StringBuilder) {
        val holder = d.child("inline") ?: d.child("anchor") ?: return
        val anchored = holder.local == "anchor"
        val ext = holder.child("extent")
        val cx = ext?.a("cx")?.toDoubleOrNull() ?: 0.0; val cy = ext?.a("cy")?.toDoubleOrNull() ?: 0.0
        val wPx = cx / 9525.0; val hPx = cy / 9525.0
        val alt = holder.child("docPr")?.a("descr") ?: holder.child("docPr")?.a("name") ?: ""
        val graphicData = holder.find("graphicData")
        val blip = graphicData?.find("blip")
        var floatCss = ""
        if (anchored) {
            val wrap = holder.elements().firstOrNull { it.local.startsWith("wrap") }?.local
            val ph = holder.child("positionH")
            val align = ph?.child("align")?.allText()
            val posOff = ph?.child("posOffset")?.allText()?.trim()?.toDoubleOrNull()
            val side = when {
                align == "right" -> "right"; align == "left" -> "left"
                posOff != null && posOff > 2_500_000 && wPx * 9525 + posOff > 3_000_000 -> "right"
                else -> "left"
            }
            val dist = "margin:${Html.px((holder.a("distT")?.toDoubleOrNull() ?: 0.0) / 9525.0)} ${Html.px(maxOf((holder.a("distR")?.toDoubleOrNull() ?: 0.0) / 9525.0, 6.0))} ${Html.px((holder.a("distB")?.toDoubleOrNull() ?: 0.0) / 9525.0)} ${Html.px(maxOf((holder.a("distL")?.toDoubleOrNull() ?: 0.0) / 9525.0, 6.0))};"
            floatCss = when (wrap) {
                "wrapSquare", "wrapTight", "wrapThrough" -> "float:$side;$dist"
                "wrapTopAndBottom" -> "display:block;margin:6px auto;"
                else -> ""
            }
        }
        if (blip != null) {
            val id = blip.q("r:embed") ?: blip.a("embed")
            val part = rel(id)?.takeIf { !it.external }?.target
            val src = imgs.src(part)
            val crop = graphicData.find("srcRect")
            if (src != null) { picture(src, wPx, hPx, alt, floatCss, crop, out) } else placeholder(wPx, hPx, "Image", out, floatCss)
            return
        }
        val chart = graphicData?.find("chart")
        if (chart != null) {
            val part = rel(chart.q("r:id") ?: chart.a("id"))?.target
            val svg = part?.let { ChartRenderer.render(pkg, it, if (wPx > 0) wPx else 480.0, if (hPx > 0) hPx else 280.0, null) }
            if (svg != null) out.append("<span style=\"display:inline-block;vertical-align:top;$floatCss\">").append(svg).append("</span>") else placeholder(wPx, hPx, "Chart", out, floatCss)
            return
        }
        val tb = graphicData?.find("txbxContent") ?: d.find("txbxContent")
        if (tb != null) {
            val inner = StringBuilder()
            for (el in tb.elements()) when (el.local) { "p" -> block(el, inner, noteMode = true); "tbl" -> table(el, inner) }
            out.append("<span class=\"tbx\" style=\"display:inline-block;vertical-align:top;${if (wPx > 0) "width:${Html.px(wPx)};max-width:100%;" else ""}$floatCss\">").append(inner).append("</span>")
            return
        }
        if (graphicData?.find("dgm") != null || graphicData?.a("uri")?.contains("diagram") == true) placeholder(wPx, hPx, "Diagram", out, floatCss)
    }

    private fun legacyPicture(p: XNode, out: StringBuilder) {
        val img = p.find("imagedata")
        if (img != null) {
            val part = rel(img.q("r:id") ?: img.a("id"))?.takeIf { !it.external }?.target
            val style = img.parentStyle(p)
            val w = styleDim(style, "width"); val h = styleDim(style, "height")
            val src = imgs.src(part)
            if (src != null) picture(src, w, h, img.a("title") ?: "", "", null, out) else placeholder(w, h, "Image", out, "")
            return
        }
        val tb = p.find("txbxContent") ?: return
        val inner = StringBuilder()
        for (el in tb.elements()) when (el.local) { "p" -> block(el, inner, noteMode = true); "tbl" -> table(el, inner) }
        out.append("<span class=\"tbx\" style=\"display:inline-block;vertical-align:top\">").append(inner).append("</span>")
    }

    private fun XNode.parentStyle(root: XNode): String? {
        // VML puts the size on the enclosing v:shape; search for the shape containing this imagedata.
        fun walk(n: XNode): String? {
            for (c in n.children) { if (c === this) return n.a("style"); walk(c)?.let { return it } }
            return null
        }
        return walk(root)
    }

    private fun styleDim(style: String?, key: String): Double {
        val v = style?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim() ?: return 0.0
        val n = v.takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return 0.0
        return when { v.endsWith("pt") -> n * 4.0 / 3.0; v.endsWith("in") -> n * 96.0; v.endsWith("cm") -> n * 37.8; v.endsWith("mm") -> n * 3.78; else -> n }
    }

    private fun picture(src: String, w: Double, h: Double, alt: String, extra: String, crop: XNode?, out: StringBuilder) {
        val ratio = if (w > 0 && h > 0) "aspect-ratio:${Html.num(w)}/${Html.num(h)};" else ""
        val size = if (w > 0) "width:${Html.px(w)};max-width:100%;$ratio" + "height:auto;" else "max-width:100%;"
        val l = (crop?.a("l")?.toDoubleOrNull() ?: 0.0) / 100000.0; val t = (crop?.a("t")?.toDoubleOrNull() ?: 0.0) / 100000.0
        val r = (crop?.a("r")?.toDoubleOrNull() ?: 0.0) / 100000.0; val b = (crop?.a("b")?.toDoubleOrNull() ?: 0.0) / 100000.0
        val visW = 1 - l - r; val visH = 1 - t - b
        if (crop != null && w > 0 && h > 0 && visW > 0.05 && visH > 0.05 && (l + t + r + b) > 0.001) {
            out.append("<span style=\"display:inline-block;position:relative;overflow:hidden;vertical-align:bottom;$size$extra\"><img alt=\"${Html.esc(alt)}\" src=\"$src\" style=\"position:absolute;max-width:none;width:${Html.num(100 / visW)}%;height:${Html.num(100 / visH)}%;left:${Html.num(-l / visW * 100)}%;top:${Html.num(-t / visH * 100)}%\"></span>")
        } else {
            out.append("<img alt=\"${Html.esc(alt)}\" src=\"$src\" style=\"vertical-align:bottom;$size$extra\">")
        }
        budget.charge(120)
    }

    private fun placeholder(w: Double, h: Double, label: String, out: StringBuilder, extra: String) {
        out.append("<span class=\"ph\" style=\"display:inline-flex;align-items:center;justify-content:center;vertical-align:bottom;")
        out.append("width:${Html.px(if (w > 0) w else 160.0)};max-width:100%;height:${Html.px(if (h > 0) h else 90.0)};$extra\">").append(Html.esc(label)).append("</span>")
    }

    // ---------------------------------------------------------------- tables

    private class TCell(val node: XNode, val col: Int, val span: Int, val v: Int /*0 none 1 restart 2 continue*/, var rowSpan: Int = 1)

    private fun table(t: XNode, out: StringBuilder) {
        if (!budget.charge(200)) return
        val tblPr = t.child("tblPr")
        val chain = styles.chain(styles.tableStyleId(tblPr?.child("tblStyle")?.a("val")))
        val tblPrs = ArrayList<XNode>(); chain.forEach { s -> s.node.child("tblPr")?.let { tblPrs.add(it) } }; tblPr?.let { tblPrs.add(it) }
        val borders = last(tblPrs, "tblBorders")
        val marginNode = last(tblPrs, "tblCellMar")
        fun mar(side: String, d: Double) = (marginNode?.child(side)?.a("w")?.toDoubleOrNull() ?: d) / 20.0
        val grid = t.child("tblGrid")?.childs("gridCol")?.map { (it.a("w")?.toDoubleOrNull() ?: 0.0) / 20.0 } ?: emptyList()
        val rowsXml = t.childs("tr")
        val rows = ArrayList<List<TCell>>()
        for (tr in rowsXml) {
            var col = tr.child("trPr")?.child("gridBefore")?.a("val")?.toIntOrNull() ?: 0
            val cells = ArrayList<TCell>()
            for (tc in tr.childs("tc")) {
                val pr = tc.child("tcPr")
                val span = (pr?.child("gridSpan")?.a("val")?.toIntOrNull() ?: 1).coerceAtLeast(1)
                val vm = pr?.child("vMerge")
                val v = if (vm == null) 0 else if (vm.a("val") == "restart") 1 else 2
                cells.add(TCell(tc, col, span, v)); col += span
            }
            rows.add(cells)
        }
        for (ri in rows.indices) for (c in rows[ri]) if (c.v == 1) {
            var rj = ri + 1
            while (rj < rows.size) {
                val below = rows[rj].firstOrNull { it.col == c.col && it.v == 2 } ?: break
                c.rowSpan++; rows[rj] = rows[rj].map { if (it === below) TCell(it.node, it.col, it.span, 3) else it }
                rj++
            }
        }
        val tw = last(tblPrs, "tblW")
        val fixed = last(tblPrs, "tblLayout")?.a("type") == "fixed"
        val gridTotal = grid.sum()
        val css = StringBuilder("border-collapse:collapse;")
        if (!alt) {
            when (tw?.a("type")) {
                "dxa" -> tw.a("w")?.toDoubleOrNull()?.let { css.append("width:${Html.pt(it / 20.0)};") }
                "pct" -> tw.a("w")?.toDoubleOrNull()?.let { css.append("width:${Html.num(it / 50.0)}%;") }
                else -> if (gridTotal > 0 && fixed) css.append("width:${Html.pt(gridTotal)};")
            }
            if (fixed) css.append("table-layout:fixed;")
            css.append("max-width:100%;")
        } else css.append("width:100%;")
        val jc = last(tblPrs, "jc")?.a("val")
        if (jc == "center") css.append("margin-left:auto;margin-right:auto;") else if (jc == "right" || jc == "end") css.append("margin-left:auto;")
        out.append("<table style=\"").append(css).append("\">")
        if (!alt && grid.isNotEmpty()) { out.append("<colgroup>"); grid.forEach { out.append("<col style=\"width:${Html.pt(it)}\">") }; out.append("</colgroup>") }
        val tblLook = tblPr?.child("tblLook")
        val firstRowOn = tblLook?.a("firstRow")?.let { it == "1" || it == "true" } ?: ((tblLook?.a("val")?.toIntOrNull(16) ?: 0) and 0x20 != 0)
        val bandOn = tblLook?.a("noHBand")?.let { it == "0" || it == "false" } ?: ((tblLook?.a("val")?.toIntOrNull(16) ?: 0) and 0x200 == 0)
        out.append("<tbody>")
        rows.forEachIndexed { ri, cells ->
            if (!budget.charge(40)) return@forEachIndexed
            val trPr = rowsXml[ri].child("trPr")
            val height = trPr?.child("trHeight")?.a("val")?.toDoubleOrNull()
            out.append("<tr>")
            for (c in cells) {
                if (c.v == 3) continue
                val pr = c.node.child("tcPr")
                val cs = StringBuilder()
                val lastCol = c.col + c.span >= grid.size.coerceAtLeast(1)
                // borders: cell override, else table-level (outer vs inner)
                val tcB = pr?.child("tcBorders")
                fun side(name: String, outer: Boolean, inner: String): String? {
                    val n = tcB?.child(name) ?: tcB?.child(if (name == "left") "start" else if (name == "right") "end" else name)
                    if (n != null) return border(n)
                    return (borders?.child(if (outer) name else inner) ?: borders?.child(if (outer) (if (name == "left") "start" else if (name == "right") "end" else name) else inner))?.let { border(it) }
                }
                side("top", ri == 0, "insideH")?.let { cs.append("border-top:$it;") }
                side("bottom", ri == rows.size - 1, "insideH")?.let { cs.append("border-bottom:$it;") }
                side("left", c.col == 0, "insideV")?.let { cs.append("border-left:$it;") }
                side("right", lastCol, "insideV")?.let { cs.append("border-right:$it;") }
                val tcMar = pr?.child("tcMar")
                fun m(side: String, d: Double) = (tcMar?.child(side)?.a("w") ?: tcMar?.child(if (side == "left") "start" else if (side == "right") "end" else side)?.a("w"))?.toDoubleOrNull()?.div(20.0) ?: d
                cs.append("padding:${Html.pt(m("top", mar("top", 0.0)))} ${Html.pt(m("right", mar("right", 5.4)))} ${Html.pt(m("bottom", mar("bottom", 0.0)))} ${Html.pt(m("left", mar("left", 5.4)))};")
                // shading: cell, else conditional style
                var fill = Html.cssColor(pr?.child("shd")?.a("fill"))
                var bold = false
                if (fill == null) for (s in chain.reversed()) {
                    val whole = s.node.child("tcPr")?.child("shd")?.a("fill")
                    val cond = s.node.childs("tblStylePr").firstOrNull { it.a("type") == (if (firstRowOn && ri == 0) "firstRow" else if (bandOn && ri % 2 == (if (firstRowOn) 1 else 0)) "band1Horz" else "") }
                    val cf = cond?.child("tcPr")?.child("shd")?.a("fill")
                    Html.cssColor(cf ?: whole)?.let { fill = it; return@let }
                    if (fill != null) break
                }
                if (firstRowOn && ri == 0) for (s in chain) s.node.childs("tblStylePr").firstOrNull { it.a("type") == "firstRow" }?.child("rPr")?.child("b")?.let { bold = it.on() }
                fill?.let { cs.append("background:$it;") }
                if (bold) cs.append("font-weight:700;")
                when (pr?.child("vAlign")?.a("val")) { "center" -> cs.append("vertical-align:middle;"); "bottom" -> cs.append("vertical-align:bottom;"); else -> cs.append("vertical-align:top;") }
                if (height != null) cs.append("height:${Html.pt(height / 20.0)};")
                out.append("<td")
                if (c.span > 1) out.append(" colspan=\"${c.span}\"")
                if (c.rowSpan > 1) out.append(" rowspan=\"${c.rowSpan}\"")
                out.append(" style=\"").append(cs).append("\">")
                val before = out.length
                for (el in c.node.elements()) when (el.local) { "p" -> block(el, out); "tbl" -> table(el, out); "sdt" -> el.child("sdtContent")?.elements()?.forEach { x -> if (x.local == "p") block(x, out) else if (x.local == "tbl") table(x, out) } }
                if (out.length == before) out.append("<br>")
                out.append("</td>")
            }
            out.append("</tr>")
        }
        out.append("</tbody></table>")
    }

    companion object {
        private val CSS = """
            .doc{padding:12px 10px;display:flex;flex-direction:column;align-items:center}
            .alt{padding:0}
            .paper{background:#fff;color:#000;margin:0 auto 14px;font-family:'Carlito',Calibri,sans-serif;font-size:11pt;line-height:1.15;overflow-wrap:break-word;position:relative}
            .alt .paper{max-width:860px;min-height:100vh;margin:0 auto 2px;padding:18px 16px 32px!important;font-size:12pt;line-height:1.3}
            .alt .paper img{height:auto!important}
            .alt .paper table{max-width:100%}
            .alt .cut{background:#fff}
            .paper p{margin:0}
            .paper img{max-width:100%}
            .paper table{margin:0}
            .paper td{overflow-wrap:break-word}
            .paper a{color:#0B57A4}
            .tab{display:inline-block;width:36pt}
            .pgbrk{height:0;border-top:1px dashed #b9b9c4;margin:14pt -8pt}
            .pgbrk-i{display:block;height:0;border-top:1px dashed #b9b9c4;margin:14pt -8pt}
            .hf{opacity:.78;font-size:.92em}
            .notes{margin-top:24pt;font-size:9.5pt}
            .notes hr{border:0;border-top:1px solid #999;width:30%;margin:0 0 6pt}
            .notes-title{font-weight:700;margin:10pt 0 4pt}
            .note{margin:2pt 0}
            .tbx{border:1px solid #bbb;padding:4px 6px}
            .ph{border:1px dashed #9a9aa8;color:#777;font:12px sans-serif;background:#f4f4f6}
            .cut{padding:16px;text-align:center;color:inherit;opacity:.8;font:13px sans-serif}
        """.trimIndent().replace("\n", "")
    }
}
