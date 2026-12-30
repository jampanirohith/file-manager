package com.personalserver.app.office

import kotlin.math.max
import kotlin.math.min

/** PPTX → HTML. Every slide is a fixed 960px-wide canvas (scaled by the WebView), shapes absolutely positioned like in PowerPoint. */
internal class PptxRenderer(private val pkg: OfficePackage, private val encoder: ImageEncoder) {

    private val presPart = "ppt/presentation.xml"
    private val pres = XNode.parse(pkg.bytes(presPart) ?: throw java.io.IOException("This PPTX has no presentation part."))
    private val presRels = Rels.read(pkg, presPart)
    private val parsed = HashMap<String, XNode?>()
    private val defaultTextStyle: XNode? = pres.child("defaultTextStyle")
    /** Run defaults from the presentation's defaultTextStyle: their colour must not override a shape style's font colour. */
    private val defaultRprs: Set<XNode> = defaultTextStyle?.elements()?.mapNotNull { it.child("defRPr") }?.toSet() ?: emptySet()
    private val tableStyles: Map<String, XNode> = pkg.bytes("ppt/tableStyles.xml", 4L * 1024 * 1024)?.let { b ->
        runCatching { XNode.parse(b) }.getOrNull()?.childs("tblStyle")?.mapNotNull { n -> n.a("styleId")?.let { it to n } }?.toMap()
    } ?: emptyMap()

    private val slideW: Double
    private val slideH: Double
    val slideParts: List<String>
    private val hidden: List<Boolean>
    val scale: Double
    val slideHeightPx: Double

    init {
        val sz = pres.child("sldSz")
        slideW = (sz?.a("cx")?.toDoubleOrNull() ?: 9144000.0).coerceAtLeast(1000.0)
        slideH = (sz?.a("cy")?.toDoubleOrNull() ?: 6858000.0).coerceAtLeast(1000.0)
        scale = CANVAS_W / slideW
        slideHeightPx = slideH * scale
        val parts = ArrayList<String>()
        pres.child("sldIdLst")?.childs("sldId")?.forEach { id ->
            presRels[id.q("r:id") ?: id.a("id")]?.takeIf { !it.external && pkg.has(it.target) }?.let { parts.add(it.target) }
        }
        if (parts.isEmpty()) pkg.names().filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }.sortedWith(compareBy({ it.length }, { it })).let { parts.addAll(it) }
        slideParts = parts
        hidden = parts.map { part -> part(part)?.a("show") == "0" }
    }

    val title: String = pkg.bytes("docProps/core.xml", 1L * 1024 * 1024)?.let { b -> runCatching { XNode.parse(b).child("title")?.allText()?.trim() }.getOrNull() }?.takeIf { it.isNotBlank() } ?: "Presentation"
    val slideCount: Int get() = slideParts.size
    val strideValue: Double get() = slideHeightPx + GAP
    val topValue: Double get() = TOP

    private fun part(name: String): XNode? = parsed.getOrPut(name) { pkg.bytes(name)?.let { runCatching { XNode.parse(it) }.getOrNull() } }

    // ---------------------------------------------------------------- contexts

    private class Ctx(val part: String, val rels: Map<String, Rels.Rel>, val colors: DmlColors, val theme: DmlTheme, val layoutRoot: XNode?, val masterRoot: XNode?)

    private lateinit var budget: Budget
    private lateinit var imgs: ImageCache
    private var uid = 0
    private fun id(prefix: String) = prefix + (++uid)

    fun render(theme: OfficeTheme, all: Boolean, only: Int, fit: Fit? = null): String {
        budget = Budget(); imgs = ImageCache(pkg, encoder, budget); uid = 0
        val sb = StringBuilder(if (all) "<div class=\"deck\">" else "<div class=\"deck one\">")
        val range = if (all) slideParts.indices else (only.coerceIn(0, max(slideParts.size - 1, 0))..only.coerceIn(0, max(slideParts.size - 1, 0)))
        for (i in range) {
            if (budget.exhausted) break
            sb.append(slideHtml(i))
        }
        if (budget.truncated) sb.append("<div class=\"cut\">This presentation is very large, so only the first slides are shown.</div>")
        sb.append("</div>")
        if (slideParts.isEmpty()) sb.append("<div class=\"cut\">This presentation has no slides.</div>")
        return Html.page(title, theme, CANVAS_W.toInt() + 24, CSS.replace("%H%", Html.px(slideHeightPx)) + fitCss(fit), sb.toString(), fit, if (all) null else slideHeightPx)
    }

    fun notes(index: Int): String? {
        val sp = slideParts.getOrNull(index) ?: return null
        val rel = Rels.read(pkg, sp).values.firstOrNull { it.type.endsWith("/notesSlide") && !it.external } ?: return null
        val root = part(rel.target) ?: return null
        val sb = StringBuilder()
        for (shape in root.findAll("sp")) {
            val ph = shape.find("ph") ?: continue
            if (ph.a("type") != "body") continue
            shape.child("txBody")?.childs("p")?.forEach { p -> sb.append(p.findAll("t").joinToString("") { it.allText() }).append('\n') }
        }
        return sb.toString().trim().ifEmpty { null }
    }

    private fun slideHtml(i: Int): String {
        val slidePart = slideParts[i]
        val root = part(slidePart) ?: return ""
        val rels = Rels.read(pkg, slidePart)
        val layoutPart = rels.values.firstOrNull { it.type.endsWith("/slideLayout") }?.target
        val layoutRoot = layoutPart?.let { part(it) }
        val layoutRels = layoutPart?.let { Rels.read(pkg, it) } ?: emptyMap()
        val masterPart = layoutRels.values.firstOrNull { it.type.endsWith("/slideMaster") }?.target
        val masterRoot = masterPart?.let { part(it) }
        val masterRels = masterPart?.let { Rels.read(pkg, it) } ?: emptyMap()
        val themePart = masterRels.values.firstOrNull { it.type.endsWith("/theme") }?.target
        val theme = DmlTheme(themePart?.let { part(it) })
        val clr = HashMap<String, String>()
        masterRoot?.child("clrMap")?.attrs?.let { a -> var k = 0; while (k < a.size) { clr[a[k].substringAfter(':')] = a[k + 1]; k += 2 } }
        val ldOvr = root.child("clrMapOvr")?.child("overrideClrMapping")
        ldOvr?.attrs?.let { a -> var k = 0; while (k < a.size) { clr[a[k].substringAfter(':')] = a[k + 1]; k += 2 } }
        val colors = DmlColors(theme, clr)

        val sctx = Ctx(slidePart, rels, colors, theme, layoutRoot, masterRoot)
        val lctx = Ctx(layoutPart ?: "", layoutRels, colors, theme, layoutRoot, masterRoot)
        val mctx = Ctx(masterPart ?: "", masterRels, colors, theme, layoutRoot, masterRoot)

        val sb = StringBuilder()
        sb.append("<section class=\"slide\" id=\"s${i + 1}\" style=\"").append(background(root, layoutRoot, masterRoot, sctx, lctx, mctx)).append("\">")
        val txTop = Tx(0.0, 0.0, 1.0, 1.0)
        val showMaster = root.a("showMasterSp") != "0" && layoutRoot?.a("showMasterSp") != "0"
        if (showMaster) {
            masterRoot?.find("spTree")?.let { shapes(it, mctx, txTop, sb, skipPlaceholders = true) }
            layoutRoot?.find("spTree")?.let { shapes(it, lctx, txTop, sb, skipPlaceholders = true) }
        }
        root.find("spTree")?.let { shapes(it, sctx, txTop, sb, skipPlaceholders = false) }
        if (hidden[i]) sb.append("<div class=\"hid\">Hidden slide</div>")
        sb.append("</section>")
        budget.charge(sb.length)
        return sb.toString()
    }

    private fun background(slide: XNode, layout: XNode?, master: XNode?, sc: Ctx, lc: Ctx, mc: Ctx): String {
        for ((root, ctx) in listOf(slide to sc, layout to lc, master to mc)) {
            val bg = root?.child("cSld")?.child("bg") ?: continue
            val pr = bg.child("bgPr")
            if (pr != null) {
                val blip = pr.child("blipFill")?.child("blip")
                if (blip != null) {
                    imgs.src(ctx.rels[blip.q("r:embed") ?: blip.a("embed")]?.target)?.let { return "background:url($it) center/cover no-repeat;" }
                }
                Dml.fillSvg(pr, ctx.colors, "bg", 10.0, 10.0)?.css?.let { return "background:$it;" }
            }
            bg.child("bgRef")?.let { ref -> ctx.colors.resolve(ref)?.let { return "background:${Html.rgba(it.hex, it.alpha)};" } }
        }
        return "background:${sc.colors.schemeHex("bg1") ?: "#FFFFFF"};"
    }

    // ---------------------------------------------------------------- geometry

    /** Maps coordinates in a group's child space to slide EMU: slide = o + s * child. */
    private class Tx(val ox: Double, val oy: Double, val sx: Double, val sy: Double)

    private class Box(val x: Double, val y: Double, val w: Double, val h: Double, val rot: Double, val flipH: Boolean, val flipV: Boolean)

    private fun box(xfrm: XNode?, tx: Tx): Box? {
        val off = xfrm?.child("off") ?: return null
        val ext = xfrm.child("ext") ?: return null
        val x = off.a("x")?.toDoubleOrNull() ?: 0.0; val y = off.a("y")?.toDoubleOrNull() ?: 0.0
        val w = ext.a("cx")?.toDoubleOrNull() ?: 0.0; val h = ext.a("cy")?.toDoubleOrNull() ?: 0.0
        return Box((tx.ox + tx.sx * x) * scale, (tx.oy + tx.sy * y) * scale, w * tx.sx * scale, h * tx.sy * scale,
            (xfrm.a("rot")?.toDoubleOrNull() ?: 0.0) / 60000.0, xfrm.a("flipH") == "1", xfrm.a("flipV") == "1")
    }

    private fun placeStyle(b: Box): String {
        val sb = StringBuilder("position:absolute;left:${Html.px(b.x)};top:${Html.px(b.y)};width:${Html.px(b.w)};height:${Html.px(b.h)};")
        if (b.rot != 0.0) sb.append("transform:rotate(${Html.num(b.rot)}deg);")
        return sb.toString()
    }

    // ---------------------------------------------------------------- shape tree

    private fun shapes(tree: XNode, ctx: Ctx, tx: Tx, out: StringBuilder, skipPlaceholders: Boolean) {
        for (el in tree.elements()) {
            if (budget.exhausted) return
            when (el.local) {
                "sp", "cxnSp" -> shape(el, ctx, tx, out, skipPlaceholders)
                "pic" -> if (!(skipPlaceholders && el.find("ph") != null)) picture(el, ctx, tx, out)
                "grpSp" -> {
                    val xf = el.child("grpSpPr")?.child("xfrm")
                    val off = xf?.child("off"); val ext = xf?.child("ext"); val cho = xf?.child("chOff"); val che = xf?.child("chExt")
                    if (off != null && ext != null && cho != null && che != null) {
                        val cw = che.a("cx")?.toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0; val chh = che.a("cy")?.toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
                        val nsx = tx.sx * (ext.a("cx")?.toDoubleOrNull() ?: cw) / cw; val nsy = tx.sy * (ext.a("cy")?.toDoubleOrNull() ?: chh) / chh
                        val nt = Tx(tx.ox + tx.sx * (off.a("x")?.toDoubleOrNull() ?: 0.0) - nsx * (cho.a("x")?.toDoubleOrNull() ?: 0.0),
                            tx.oy + tx.sy * (off.a("y")?.toDoubleOrNull() ?: 0.0) - nsy * (cho.a("y")?.toDoubleOrNull() ?: 0.0), nsx, nsy)
                        shapes(el, ctx, nt, out, skipPlaceholders)
                    } else shapes(el, ctx, tx, out, skipPlaceholders)
                }
                "graphicFrame" -> if (!(skipPlaceholders && el.find("ph") != null)) graphicFrame(el, ctx, tx, out)
                "AlternateContent" -> (el.child("Choice") ?: el.child("Fallback"))?.let { shapes(it, ctx, tx, out, skipPlaceholders) }
            }
        }
    }

    private class PhInfo(val type: String?, val idx: String?, val layoutSp: XNode?, val masterSp: XNode?)

    private fun placeholder(sp: XNode, ctx: Ctx): PhInfo? {
        val ph = sp.child("nvSpPr")?.child("nvPr")?.child("ph") ?: sp.child("nvPicPr")?.child("nvPr")?.child("ph") ?: return null
        val type = ph.a("type"); val idx = ph.a("idx")
        fun find(root: XNode?, byIdx: Boolean): XNode? {
            val tree = root?.find("spTree") ?: return null
            val cands = tree.childs("sp").filter { it.child("nvSpPr")?.child("nvPr")?.child("ph") != null }
            fun phOf(n: XNode) = n.child("nvSpPr")!!.child("nvPr")!!.child("ph")!!
            if (byIdx && idx != null) cands.firstOrNull { phOf(it).a("idx") == idx }?.let { return it }
            val t = when (type) { "ctrTitle" -> "title"; "subTitle" -> "body"; null -> "body"; else -> type }
            return cands.firstOrNull { val pt = phOf(it).a("type"); (if (pt == "ctrTitle") "title" else pt ?: "body") == t }
        }
        val lay = find(ctx.layoutRoot, true)
        val mas = find(ctx.masterRoot, false)
        return PhInfo(type, idx, lay, mas)
    }

    private fun xfrmOf(sp: XNode?): XNode? = sp?.child("spPr")?.child("xfrm")

    private fun shape(sp: XNode, ctx: Ctx, tx: Tx, out: StringBuilder, skipPh: Boolean) {
        val ph = placeholder(sp, ctx)
        if (skipPh && sp.child("nvSpPr")?.child("nvPr")?.child("ph") != null) return
        val spPr = sp.child("spPr")
        val xf = spPr?.child("xfrm") ?: xfrmOf(ph?.layoutSp) ?: xfrmOf(ph?.masterSp)
        val b = box(xf, if (spPr?.child("xfrm") != null) tx else Tx(0.0, 0.0, 1.0, 1.0)) ?: return
        val isConnector = sp.local == "cxnSp"
        val geom = spPr?.child("prstGeom") ?: ph?.layoutSp?.child("spPr")?.child("prstGeom") ?: ph?.masterSp?.child("spPr")?.child("prstGeom")
        val cust = spPr?.child("custGeom")
        val prst = geom?.a("prst") ?: if (cust != null) null else "rect"
        val adj = HashMap<String, Double>()
        geom?.child("avLst")?.childs("gd")?.forEach { g -> val n = g.a("name"); val v = g.a("fmla")?.removePrefix("val ")?.trim()?.toDoubleOrNull(); if (n != null && v != null) adj[n] = v }
        val gid = id("g")

        // fill and line, from the shape, then its placeholder sources, then the style reference
        val sources = listOfNotNull(spPr, ph?.layoutSp?.child("spPr"), ph?.masterSp?.child("spPr"))
        var fill: Paint? = null
        for (s in sources) { fill = Dml.fillSvg(s, ctx.colors, gid, b.w, b.h); if (fill != null) break }
        val style = sp.child("style")
        if (fill == null) style?.child("fillRef")?.takeIf { (it.a("idx")?.toIntOrNull() ?: 0) > 0 }?.let { ref -> ctx.colors.resolve(ref)?.let { fill = Paint("fill=\"${it.hex}\"", Html.rgba(it.hex, it.alpha)) } }
        var lnNode: XNode? = null
        for (s in sources) { s.child("ln")?.let { lnNode = it; return@let }; if (lnNode != null) break }
        var stroke = "stroke=\"none\""
        var dash = ""
        var strokeW = 0.0
        var markers = ""
        var lineColor: String? = null
        val ln = lnNode
        if (ln != null && ln.child("noFill") == null) {
            val c = ctx.colors.resolve(ln.child("solidFill")) ?: style?.child("lnRef")?.let { ctx.colors.resolve(it) }
            if (c != null) { lineColor = c.hex; strokeW = (ln.a("w")?.toDoubleOrNull() ?: 12700.0) * scale }
            else if (ln.child("gradFill") != null || ln.a("w") != null) { lineColor = "#7F7F7F"; strokeW = (ln.a("w")?.toDoubleOrNull() ?: 12700.0) * scale }
            if (lineColor != null) {
                strokeW = max(strokeW, 0.75)
                stroke = "stroke=\"$lineColor\" stroke-width=\"${Html.num(strokeW)}\""
                dash = when (ln.child("prstDash")?.a("val")) { "dash", "lgDash", "sysDash" -> " stroke-dasharray=\"${Html.num(strokeW * 4)} ${Html.num(strokeW * 3)}\""; "dot", "sysDot" -> " stroke-dasharray=\"${Html.num(strokeW)} ${Html.num(strokeW * 2)}\""; else -> "" }
                val mid = id("m")
                val tail = ln.child("tailEnd")?.a("type"); val head = ln.child("headEnd")?.a("type")
                val defs = StringBuilder()
                if (tail != null && tail != "none") { defs.append("<marker id=\"${mid}e\" viewBox=\"0 0 10 10\" refX=\"8\" refY=\"5\" markerWidth=\"${Html.num(max(strokeW * 3, 5.0))}\" markerHeight=\"${Html.num(max(strokeW * 3, 5.0))}\" orient=\"auto\" markerUnits=\"userSpaceOnUse\"><path d=\"M0 0L10 5L0 10Z\" fill=\"$lineColor\"/></marker>"); markers += " marker-end=\"url(#${mid}e)\"" }
                if (head != null && head != "none") { defs.append("<marker id=\"${mid}s\" viewBox=\"0 0 10 10\" refX=\"2\" refY=\"5\" markerWidth=\"${Html.num(max(strokeW * 3, 5.0))}\" markerHeight=\"${Html.num(max(strokeW * 3, 5.0))}\" orient=\"auto-start-reverse\" markerUnits=\"userSpaceOnUse\"><path d=\"M0 0L10 5L0 10Z\" fill=\"$lineColor\"/></marker>"); markers += " marker-start=\"url(#${mid}s)\"" }
                if (defs.isNotEmpty()) markers = "<defs>$defs</defs>|" + markers
            }
        } else if (ln == null && style?.child("lnRef")?.let { (it.a("idx")?.toIntOrNull() ?: 0) > 0 } == true) {
            style.child("lnRef")?.let { ref -> ctx.colors.resolve(ref)?.let { lineColor = it.hex; strokeW = 12700.0 * scale; stroke = "stroke=\"${it.hex}\" stroke-width=\"${Html.num(max(strokeW, 0.75))}\"" } }
        }
        val txBody = sp.child("txBody")
        // blip filled shapes: draw the picture inside the shape bounds
        val blipFill = spPr?.child("blipFill")?.child("blip")
        val hasText = txBody != null && txBody.childs("p").any { p -> p.elements().any { it.local == "r" || it.local == "fld" || it.local == "br" } }

        out.append("<div class=\"a\" style=\"").append(placeStyle(b)).append("\">")
        val marker = markers.substringBefore('|', "")
        val markerAttrs = if (markers.contains('|')) markers.substringAfter('|') else markers
        val path: String? = when {
            cust != null -> Dml.customPath(cust, b.w, b.h)
            prst != null -> Dml.presetPath(prst, b.w, b.h, adj)
            else -> null
        }
        val noFillNoLine = (fill == null || fill!!.svg == "fill=\"none\"") && lineColor == null
        if (blipFill != null) {
            imgs.src(ctx.rels[blipFill.q("r:embed") ?: blipFill.a("embed")]?.target)?.let { src ->
                val radius = if (prst == "ellipse") "border-radius:50%;" else ""
                out.append("<img src=\"$src\" alt=\"\" style=\"position:absolute;left:0;top:0;width:100%;height:100%;object-fit:fill;$radius\">")
            }
        } else if (!noFillNoLine || isConnector) {
            val flip = (if (b.flipH) "scale(-1,1) translate(${Html.num(-b.w)},0)" else "") + (if (b.flipV) " scale(1,-1) translate(0,${Html.num(-b.h)})" else "")
            val tf = if (flip.isNotBlank()) " transform=\"${flip.trim()}\"" else ""
            val isLine = path == "LINE"
            out.append("<svg class=\"sv\" viewBox=\"0 0 ${Html.num(max(b.w, 1.0))} ${Html.num(max(b.h, 1.0))}\" width=\"${Html.num(max(b.w, 1.0))}\" height=\"${Html.num(max(b.h, 1.0))}\">")
            if (fill?.defs?.isNotEmpty() == true) out.append("<defs>").append(fill!!.defs).append("</defs>")
            if (marker.isNotEmpty()) out.append(marker)
            val fillAttr = if (isLine) "fill=\"none\"" else (fill?.svg ?: "fill=\"none\"")
            val strokeAttr = if (isLine && lineColor == null) "stroke=\"#7F7F7F\" stroke-width=\"1\"" else stroke
            when {
                isLine -> out.append("<line x1=\"0\" y1=\"0\" x2=\"${Html.num(b.w)}\" y2=\"${Html.num(b.h)}\" $strokeAttr$dash$markerAttrs$tf/>")
                path != null -> out.append("<path d=\"$path\" $fillAttr $strokeAttr$dash$tf/>")
                else -> out.append("<rect width=\"${Html.num(b.w)}\" height=\"${Html.num(b.h)}\" $fillAttr $strokeAttr$dash$tf/>")
            }
            out.append("</svg>")
        }
        if (hasText || (txBody != null && txBody.childs("p").size > 0 && hasText)) textBox(txBody!!, sp, ph, ctx, b, out)
        out.append("</div>")
    }

    // ---------------------------------------------------------------- text

    private class Lv(val nodes: List<XNode>) {
        fun attr(n: String): String? { for (i in nodes.indices.reversed()) nodes[i].a(n)?.let { return it }; return null }
        fun child(l: String): XNode? { for (i in nodes.indices.reversed()) nodes[i].child(l)?.let { return it }; return null }
    }

    private fun styleSources(sp: XNode?, ph: PhInfo?, ctx: Ctx): List<XNode> {
        val out = ArrayList<XNode>(5)
        defaultTextStyle?.let { out.add(it) }
        val tx = ctx.masterRoot?.child("txStyles")
        val cat = when (ph?.type) {
            null -> if (ph != null) "bodyStyle" else null
            "title", "ctrTitle" -> "titleStyle"
            "dt", "ftr", "sldNum" -> "otherStyle"
            else -> "bodyStyle"
        }
        if (cat != null) tx?.child(cat)?.let { out.add(it) }
        ph?.masterSp?.child("txBody")?.child("lstStyle")?.let { out.add(it) }
        ph?.layoutSp?.child("txBody")?.child("lstStyle")?.let { out.add(it) }
        sp?.child("txBody")?.child("lstStyle")?.let { out.add(it) }
        return out
    }

    private fun textBox(txBody: XNode, sp: XNode, ph: PhInfo?, ctx: Ctx, b: Box, out: StringBuilder) {
        val bodyPr = txBody.child("bodyPr") ?: ph?.layoutSp?.child("txBody")?.child("bodyPr") ?: ph?.masterSp?.child("txBody")?.child("bodyPr")
        fun inset(n: String, d: Double) = (bodyPr?.a(n)?.toDoubleOrNull() ?: ph?.layoutSp?.child("txBody")?.child("bodyPr")?.a(n)?.toDoubleOrNull() ?: ph?.masterSp?.child("txBody")?.child("bodyPr")?.a(n)?.toDoubleOrNull() ?: d) * scale
        val anchor = bodyPr?.a("anchor") ?: ph?.layoutSp?.child("txBody")?.child("bodyPr")?.a("anchor") ?: ph?.masterSp?.child("txBody")?.child("bodyPr")?.a("anchor") ?: "t"
        val fontScale = (bodyPr?.child("normAutofit")?.a("fontScale")?.toDoubleOrNull() ?: 100000.0) / 100000.0
        val vert = bodyPr?.a("vert")
        val css = StringBuilder("position:absolute;left:0;top:0;width:100%;height:100%;display:flex;flex-direction:column;")
        css.append("justify-content:").append(when (anchor) { "ctr" -> "center"; "b" -> "flex-end"; else -> "flex-start" }).append(';')
        css.append("padding:${Html.px(inset("tIns", 45720.0))} ${Html.px(inset("rIns", 91440.0))} ${Html.px(inset("bIns", 45720.0))} ${Html.px(inset("lIns", 91440.0))};")
        if (bodyPr?.a("wrap") == "none") css.append("white-space:nowrap;")
        if (vert == "vert" || vert == "eaVert") css.append("writing-mode:vertical-rl;")
        if (vert == "vert270") css.append("writing-mode:vertical-rl;transform:rotate(180deg);")
        out.append("<div class=\"tx\" style=\"").append(css).append("\">")
        val sources = styleSources(sp, ph, ctx)
        val defColor = ctx.colors.schemeHex("tx1") ?: "#000000"
        val fontRefColor = sp.child("style")?.child("fontRef")?.let { ctx.colors.resolve(it) }?.hex
        paragraphs(txBody, sources, ctx, fontScale, fontRefColor ?: defColor, out, tableRole = null)
        out.append("</div>")
    }

    /** Emits the paragraphs of a txBody. [baseColor] is the colour when nothing else says otherwise. */
    private fun paragraphs(txBody: XNode, sources: List<XNode>, ctx: Ctx, fontScale: Double, baseColor: String, out: StringBuilder, tableRole: Pair<Boolean, String?>?) {
        val ptPx = 12700.0 * scale
        val counters = IntArray(10)
        val lastLevelNumbered = BooleanArray(10)
        for (p in txBody.childs("p")) {
            if (!budget.charge(60)) return
            val pPr = p.child("pPr")
            val lvl = (pPr?.a("lvl")?.toIntOrNull() ?: 0).coerceIn(0, 8)
            val layers = Lv(sources.mapNotNull { it.child("lvl${lvl + 1}pPr") } + listOfNotNull(pPr))
            val defR = Lv(sources.mapNotNull { it.child("lvl${lvl + 1}pPr")?.child("defRPr") } + listOfNotNull(pPr?.child("defRPr")))
            val css = StringBuilder()
            css.append("text-align:").append(when (layers.attr("algn")) { "ctr" -> "center"; "r" -> "end"; "just", "dist" -> "justify"; else -> "start" }).append(';')
            val marL = (layers.attr("marL")?.toDoubleOrNull() ?: 0.0) * scale
            val indent = (layers.attr("indent")?.toDoubleOrNull() ?: 0.0) * scale
            if (marL != 0.0) css.append("margin-inline-start:${Html.px(marL)};")
            if (indent != 0.0) css.append("text-indent:${Html.px(indent)};")
            val baseSz = (defR.attr("sz")?.toDoubleOrNull() ?: 1800.0) / 100.0 * fontScale
            layers.child("lnSpc")?.let { n ->
                n.child("spcPct")?.a("val")?.toDoubleOrNull()?.let { css.append("line-height:${Html.num(it / 100000.0 * 1.2)};") }
                n.child("spcPts")?.a("val")?.toDoubleOrNull()?.let { css.append("line-height:${Html.px(it / 100.0 * ptPx)};") }
            }
            layers.child("spcBef")?.let { n ->
                n.child("spcPts")?.a("val")?.toDoubleOrNull()?.let { css.append("margin-top:${Html.px(it / 100.0 * ptPx)};") }
                n.child("spcPct")?.a("val")?.toDoubleOrNull()?.let { css.append("margin-top:${Html.px(it / 100000.0 * baseSz * ptPx)};") }
            }
            layers.child("spcAft")?.let { n ->
                n.child("spcPts")?.a("val")?.toDoubleOrNull()?.let { css.append("margin-bottom:${Html.px(it / 100.0 * ptPx)};") }
                n.child("spcPct")?.a("val")?.toDoubleOrNull()?.let { css.append("margin-bottom:${Html.px(it / 100000.0 * baseSz * ptPx)};") }
            }
            css.append("font-size:${Html.px(baseSz * ptPx)};")

            // bullet
            var label: String? = null
            var bu: XNode? = null
            for (i in layers.nodes.indices.reversed()) {
                bu = layers.nodes[i].elements().firstOrNull { it.local == "buNone" || it.local == "buChar" || it.local == "buAutoNum" || it.local == "buBlip" }
                if (bu != null) break
            }
            val hasText = p.elements().any { it.local == "r" || it.local == "fld" }
            if (bu != null && hasText) {
                when (bu.local) {
                    "buChar" -> { label = bu.a("char") ?: "•"; if (label.firstOrNull()?.code in 0xF000..0xF0FF) label = "•" }
                    "buAutoNum" -> {
                        val start = bu.a("startAt")?.toIntOrNull() ?: 1
                        counters[lvl] = if (lastLevelNumbered[lvl]) counters[lvl] + 1 else start
                        label = autoNum(bu.a("type") ?: "arabicPeriod", counters[lvl])
                    }
                }
                for (d in lvl + 1..9) { lastLevelNumbered[d] = false; counters[d] = 0 }
            }
            lastLevelNumbered[lvl] = bu?.local == "buAutoNum" && hasText
            if (bu == null || bu.local == "buNone") lastLevelNumbered[lvl] = false

            out.append("<div class=\"p\" style=\"").append(css).append("\">")
            if (label != null) {
                val w = if (indent < 0) -indent else baseSz * ptPx
                val bc = bu?.let { n -> null as String? }
                out.append("<span style=\"display:inline-block;min-width:${Html.px(w)};text-indent:0\"${if (bc != null) "" else ""}>").append(Html.esc(label)).append("</span>")
            }
            var any = false
            for (c in p.elements()) when (c.local) {
                "r" -> { any = true; run(c, defR, ctx, fontScale, ptPx, baseColor, tableRole, out) }
                "fld" -> { any = true; run(c, defR, ctx, fontScale, ptPx, baseColor, tableRole, out) }
                "br" -> { any = true; out.append("<br>") }
            }
            if (!any) {
                val end = p.child("endParaRPr")?.a("sz")?.toDoubleOrNull()?.let { it / 100.0 * fontScale * ptPx }
                out.append("<br").append(if (end != null) " style=\"font-size:${Html.px(end)}\"" else "").append(">")
            }
            out.append("</div>")
        }
    }

    private fun autoNum(type: String, n: Int): String {
        val core = when {
            type.startsWith("alphaLc") -> Html.toAlpha(n, false)
            type.startsWith("alphaUc") -> Html.toAlpha(n, true)
            type.startsWith("romanLc") -> Html.toRoman(n, false)
            type.startsWith("romanUc") -> Html.toRoman(n, true)
            else -> n.toString()
        }
        return when { type.endsWith("ParenBoth") -> "($core)"; type.endsWith("ParenR") -> "$core)"; type.endsWith("Period") -> "$core."; else -> core }
    }

    private fun run(r: XNode, defR: Lv, ctx: Ctx, fontScale: Double, ptPx: Double, baseColor: String, tableRole: Pair<Boolean, String?>?, out: StringBuilder) {
        val rPr = r.child("rPr")
        val layers = Lv(defR.nodes + listOfNotNull(rPr))
        val css = StringBuilder()
        layers.attr("sz")?.toDoubleOrNull()?.let { css.append("font-size:${Html.px(it / 100.0 * fontScale * ptPx)};") }
        layers.attr("b")?.let { css.append("font-weight:").append(if (it == "1" || it == "true") "700" else "400").append(';') }
        if (tableRole?.first == true && layers.attr("b") == null) css.append("font-weight:700;")
        layers.attr("i")?.let { css.append("font-style:").append(if (it == "1" || it == "true") "italic" else "normal").append(';') }
        val u = layers.attr("u"); val st = layers.attr("strike")
        val deco = ArrayList<String>(); if (u != null && u != "none") deco.add("underline"); if (st != null && st != "noStrike") deco.add("line-through")
        if (deco.isNotEmpty()) css.append("text-decoration:${deco.joinToString(" ")};")
        val fillNode = layers.nodes.reversed().firstNotNullOfOrNull { n -> if (n in defaultRprs) null else n.child("solidFill") }
        val color = ctx.colors.resolve(fillNode)
        val colorHex = color?.hex ?: tableRole?.second ?: baseColor
        css.append("color:${if (color != null) Html.rgba(color.hex, color.alpha) else colorHex};")
        val latin = layers.nodes.reversed().firstNotNullOfOrNull { n -> n.child("latin")?.a("typeface") }
        val face = ctx.theme.font(latin) ?: ctx.theme.minor
        Html.fontStack(face)?.let { css.append("font-family:$it;") }
        layers.attr("baseline")?.toDoubleOrNull()?.let { if (it > 0) css.append("vertical-align:super;font-size:0.7em;") else if (it < 0) css.append("vertical-align:sub;font-size:0.7em;") }
        if (layers.attr("cap") == "all") css.append("text-transform:uppercase;")
        layers.attr("spc")?.toDoubleOrNull()?.let { css.append("letter-spacing:${Html.px(it / 100.0 * ptPx)};") }
        layers.nodes.reversed().firstNotNullOfOrNull { n -> n.child("highlight") }?.let { ctx.colors.resolve(it) }?.let { css.append("background:${it.hex};") }
        val link = rPr?.child("hlinkClick")?.q("r:id")?.let { ctx.rels[it] }?.takeIf { it.external }?.target
        val text = (r.child("t")?.allText() ?: "").replace('\u000B', '\n')
        val body = Html.esc(text).replace("\n", "<br>")
        val href = link?.let { l -> if (l.startsWith("http://", true) || l.startsWith("https://", true) || l.startsWith("mailto:", true)) l else null }
        if (href != null) out.append("<a href=\"").append(Html.esc(href)).append("\" style=\"").append(css).append("\">").append(body).append("</a>")
        else out.append("<span style=\"").append(css).append("\">").append(body).append("</span>")
    }

    // ---------------------------------------------------------------- pictures

    private fun picture(pic: XNode, ctx: Ctx, tx: Tx, out: StringBuilder) {
        val ph = placeholder(pic, ctx)
        val spPr = pic.child("spPr")
        val xf = spPr?.child("xfrm") ?: xfrmOf(ph?.layoutSp) ?: xfrmOf(ph?.masterSp)
        val b = box(xf, if (spPr?.child("xfrm") != null) tx else Tx(0.0, 0.0, 1.0, 1.0)) ?: return
        val blip = pic.child("blipFill")?.child("blip") ?: return
        val src = imgs.src(ctx.rels[blip.q("r:embed") ?: blip.a("embed")]?.target)
        if (src == null) { out.append("<div class=\"a ph\" style=\"${placeStyle(b)}\">Image</div>"); return }
        val crop = pic.child("blipFill")?.child("srcRect")
        val l = (crop?.a("l")?.toDoubleOrNull() ?: 0.0) / 100000.0; val t = (crop?.a("t")?.toDoubleOrNull() ?: 0.0) / 100000.0
        val r = (crop?.a("r")?.toDoubleOrNull() ?: 0.0) / 100000.0; val bt = (crop?.a("b")?.toDoubleOrNull() ?: 0.0) / 100000.0
        val vw = (1 - l - r).coerceAtLeast(0.05); val vh = (1 - t - bt).coerceAtLeast(0.05)
        val prst = spPr?.child("prstGeom")?.a("prst")
        val radius = when (prst) { "ellipse" -> "border-radius:50%;"; "roundRect" -> "border-radius:${Html.px(min(b.w, b.h) * 0.16667)};"; else -> "" }
        val flip = (if (b.flipH) "scaleX(-1) " else "") + (if (b.flipV) "scaleY(-1)" else "")
        val ln = spPr?.child("ln")
        val border = ln?.takeIf { it.child("noFill") == null }?.let { n -> ctx.colors.resolve(n.child("solidFill"))?.let { "border:${Html.px(max((n.a("w")?.toDoubleOrNull() ?: 12700.0) * scale, 0.75))} solid ${it.hex};" } } ?: ""
        out.append("<div class=\"a\" style=\"${placeStyle(b)}overflow:hidden;$radius$border\">")
        out.append("<img src=\"$src\" alt=\"${Html.esc(pic.find("cNvPr")?.a("descr") ?: "")}\" style=\"position:absolute;max-width:none;width:${Html.num(100 / vw)}%;height:${Html.num(100 / vh)}%;left:${Html.num(-l / vw * 100)}%;top:${Html.num(-t / vh * 100)}%;${if (flip.isNotBlank()) "transform:$flip;" else ""}\">")
        out.append("</div>")
    }

    // ---------------------------------------------------------------- graphic frames

    private fun graphicFrame(gf: XNode, ctx: Ctx, tx: Tx, out: StringBuilder) {
        val b = box(gf.child("xfrm"), tx) ?: return
        val data = gf.find("graphicData") ?: return
        val tbl = data.child("tbl")
        when {
            tbl != null -> table(tbl, ctx, b, out)
            data.child("chart") != null -> {
                val cn = data.child("chart")!!
                val part = ctx.rels[cn.q("r:id") ?: cn.a("id")]?.target
                val svg = part?.let { ChartRenderer.render(pkg, it, b.w, b.h, ctx.theme.accents) }
                out.append("<div class=\"a chart\" style=\"${placeStyle(b)}\">")
                out.append(svg ?: "<div class=\"ph\" style=\"width:100%;height:100%\">Chart</div>")
                out.append("</div>")
            }
            data.find("relIds") != null -> diagram(data.find("relIds")!!, ctx, b, out)
            data.find("pic") != null -> picture(data.find("pic")!!, ctx, Tx(0.0, 0.0, 1.0, 1.0), out)
            else -> out.append("<div class=\"a ph\" style=\"${placeStyle(b)}\">Embedded object</div>")
        }
    }

    private fun diagram(rel: XNode, ctx: Ctx, b: Box, out: StringBuilder) {
        // Prefer the pre-rendered drawing PowerPoint stores beside the SmartArt data; fall back to its text.
        val drawingId = rel.attrs?.let { a -> var found: String? = null; var k = 0; while (k < a.size) { val t = ctx.rels[a[k + 1]]?.type; if (t != null && t.endsWith("/diagramDrawing")) found = a[k + 1]; k += 2 }; found }
        val drawing = drawingId?.let { ctx.rels[it]?.target }?.let { part(it) }
        out.append("<div class=\"a\" style=\"${placeStyle(b)}\">")
        if (drawing != null) {
            val tree = drawing.find("spTree")
            val dctx = Ctx(ctx.part, ctx.rels, ctx.colors, ctx.theme, null, null)
            val dRels = drawingId.let { ctx.rels[it]?.target }?.let { Rels.read(pkg, it) } ?: ctx.rels
            val dctx2 = Ctx(ctx.part, dRels, ctx.colors, ctx.theme, null, null)
            if (tree != null) {
                val inner = StringBuilder()
                diagramShapes(tree, dctx2, inner)
                out.append("<div style=\"position:absolute;left:0;top:0;width:100%;height:100%\">").append(inner).append("</div>")
            }
            if (dctx === dctx2) {}
        } else {
            val dataId = rel.attrs?.let { a -> var found: String? = null; var k = 0; while (k < a.size) { val t = ctx.rels[a[k + 1]]?.type; if (t != null && t.endsWith("/diagramData")) found = a[k + 1]; k += 2 }; found }
            val texts = dataId?.let { ctx.rels[it]?.target }?.let { part(it) }?.findAll("pt")?.mapNotNull { pt -> pt.child("t")?.findAll("t")?.joinToString("") { it.allText() }?.trim()?.takeIf { it.isNotEmpty() } } ?: emptyList()
            out.append("<div class=\"ph\" style=\"width:100%;height:100%;flex-direction:column\">")
            texts.take(14).forEach { out.append("<div>").append(Html.esc(it)).append("</div>") }
            if (texts.isEmpty()) out.append("Diagram")
            out.append("</div>")
        }
        out.append("</div>")
    }

    /** SmartArt drawing shapes live in the frame's own coordinate space (EMU from its top-left corner). */
    private fun diagramShapes(tree: XNode, ctx: Ctx, out: StringBuilder) {
        for (sp in tree.childs("sp")) {
            val spPr = sp.child("spPr")
            val b = box(spPr?.child("xfrm"), Tx(0.0, 0.0, 1.0, 1.0)) ?: continue
            val gid = id("d")
            val fill = Dml.fillSvg(spPr, ctx.colors, gid, b.w, b.h) ?: sp.child("style")?.child("fillRef")?.let { ref -> ctx.colors.resolve(ref)?.let { Paint("fill=\"${it.hex}\"", null) } }
            val ln = spPr?.child("ln")
            val lc = ln?.takeIf { it.child("noFill") == null }?.let { ctx.colors.resolve(it.child("solidFill")) ?: sp.child("style")?.child("lnRef")?.let { r -> ctx.colors.resolve(r) } }
            val prst = spPr?.child("prstGeom")?.a("prst") ?: "rect"
            val path = Dml.presetPath(prst, b.w, b.h, emptyMap()) ?: "M0 0H${Html.num(b.w)}V${Html.num(b.h)}H0Z"
            out.append("<div class=\"a\" style=\"${placeStyle(b)}\">")
            if (fill != null || lc != null) {
                out.append("<svg class=\"sv\" viewBox=\"0 0 ${Html.num(max(b.w, 1.0))} ${Html.num(max(b.h, 1.0))}\" width=\"${Html.num(max(b.w, 1.0))}\" height=\"${Html.num(max(b.h, 1.0))}\">")
                if (fill?.defs?.isNotEmpty() == true) out.append("<defs>").append(fill.defs).append("</defs>")
                out.append("<path d=\"${if (path == "LINE") "M0 0L${Html.num(b.w)} ${Html.num(b.h)}" else path}\" ${fill?.svg ?: "fill=\"none\""} ${if (lc != null) "stroke=\"${lc.hex}\" stroke-width=\"${Html.num(max((ln?.a("w")?.toDoubleOrNull() ?: 12700.0) * scale, 0.75))}\"" else "stroke=\"none\""}/></svg>")
            }
            val txBody = sp.child("txBody")
            if (txBody != null && txBody.childs("p").any { p -> p.elements().any { it.local == "r" || it.local == "fld" } }) {
                out.append("<div class=\"tx\" style=\"position:absolute;left:0;top:0;width:100%;height:100%;display:flex;flex-direction:column;justify-content:center;padding:${Html.px(45720 * scale)} ${Html.px(91440 * scale)}\">")
                val color = sp.child("style")?.child("fontRef")?.let { ctx.colors.resolve(it) }?.hex ?: ctx.colors.schemeHex("tx1") ?: "#000000"
                paragraphs(txBody, listOfNotNull(defaultTextStyle), ctx, 1.0, color, out, null)
                out.append("</div>")
            }
            out.append("</div>")
        }
    }

    // ---------------------------------------------------------------- tables

    private fun table(tbl: XNode, ctx: Ctx, b: Box, out: StringBuilder) {
        val grid = tbl.child("tblGrid")?.childs("gridCol")?.map { (it.a("w")?.toDoubleOrNull() ?: 0.0) * scale } ?: return
        val pr = tbl.child("tblPr")
        val styleId = pr?.child("tableStyleId")?.allText()?.trim()
        val style = tableStyles[styleId] ?: styleId?.let { builtinTableStyle(it) }
        val firstRow = pr?.a("firstRow") == "1"; val lastRow = pr?.a("lastRow") == "1"
        val firstCol = pr?.a("firstCol") == "1"; val lastCol = pr?.a("lastCol") == "1"
        val bandRow = pr?.a("bandRow") == "1"
        val rows = tbl.childs("tr")
        // rowSpan bookkeeping
        val skip = HashSet<Long>()
        out.append("<div class=\"a\" style=\"left:${Html.px(b.x)};top:${Html.px(b.y)};width:${Html.px(grid.sum().takeIf { it > 0 } ?: b.w)};\">")
        out.append("<table class=\"tb\"><colgroup>").append(grid.joinToString("") { "<col style=\"width:${Html.px(it)}\">" }).append("</colgroup><tbody>")
        rows.forEachIndexed { ri, tr ->
            val h = (tr.a("h")?.toDoubleOrNull() ?: 0.0) * scale
            out.append("<tr style=\"height:${Html.px(h)}\">")
            var col = 0
            for (tc in tr.childs("tc")) {
                val key = ri.toLong() * 10000 + col
                if (tc.a("hMerge") == "1" || tc.a("vMerge") == "1" || key in skip) { col++; continue }
                val cs = (tc.a("gridSpan")?.toIntOrNull() ?: 1).coerceAtLeast(1); val rs = (tc.a("rowSpan")?.toIntOrNull() ?: 1).coerceAtLeast(1)
                for (dr in 0 until rs) for (dc in 0 until cs) if (dr > 0 || dc > 0) skip.add((ri + dr).toLong() * 10000 + col + dc)
                val roles = ArrayList<String>(); roles.add("wholeTbl")
                if (bandRow) { val dataIdx = if (firstRow) ri - 1 else ri; if (dataIdx >= 0) roles.add(if (dataIdx % 2 == 0) "band1H" else "band2H") }
                if (firstCol && col == 0) roles.add("firstCol"); if (lastCol && col + cs >= grid.size) roles.add("lastCol")
                if (firstRow && ri == 0) roles.add("firstRow"); if (lastRow && ri == rows.size - 1) roles.add("lastRow")
                val tcPr = tc.child("tcPr")
                var fill: DmlColors.Rgba? = null
                var bold = false; var textColor: String? = null
                for (role in roles) {
                    val rn = style?.child(role) ?: continue
                    rn.child("tcStyle")?.child("fill")?.let { f -> ctx.colors.resolve(f.child("solidFill"))?.let { fill = it } }
                    rn.child("tcTxStyle")?.let { ts -> if (ts.a("b") == "on") bold = true else if (ts.a("b") == "off") bold = false; ctx.colors.resolve(ts)?.let { textColor = it.hex } }
                }
                tcPr?.let { p -> if (p.child("noFill") != null) fill = null; ctx.colors.resolve(p.child("solidFill"))?.let { fill = it } }
                val css = StringBuilder()
                fill?.let { css.append("background:${Html.rgba(it.hex, it.alpha)};") }
                for ((tag, side, inside) in listOf(Triple("lnL", "left", "insideV"), Triple("lnR", "right", "insideV"), Triple("lnT", "top", "insideH"), Triple("lnB", "bottom", "insideH"))) {
                    var lnN: XNode? = tcPr?.child(tag)
                    var rgba: DmlColors.Rgba? = null
                    var wEmu = lnN?.a("w")?.toDoubleOrNull() ?: 12700.0
                    if (lnN != null) { if (lnN.child("noFill") == null) rgba = ctx.colors.resolve(lnN.child("solidFill")) }
                    else for (role in roles) {
                        val bd = style?.child(role)?.child("tcStyle")?.child("tcBdr") ?: continue
                        val edge = bd.child(side) ?: bd.child(inside)
                        val l = edge?.child("ln") ?: continue
                        wEmu = l.a("w")?.toDoubleOrNull() ?: wEmu
                        rgba = if (l.child("noFill") != null) null else ctx.colors.resolve(l.child("solidFill"))
                    }
                    if (rgba != null) css.append("border-$side:${Html.px(max(wEmu * scale, 0.75))} solid ${rgba.hex};")
                }
                val mL = (tcPr?.a("marL")?.toDoubleOrNull() ?: 91440.0) * scale; val mR = (tcPr?.a("marR")?.toDoubleOrNull() ?: 91440.0) * scale
                val mT = (tcPr?.a("marT")?.toDoubleOrNull() ?: 45720.0) * scale; val mB = (tcPr?.a("marB")?.toDoubleOrNull() ?: 45720.0) * scale
                css.append("padding:${Html.px(mT)} ${Html.px(mR)} ${Html.px(mB)} ${Html.px(mL)};")
                css.append("vertical-align:").append(when (tcPr?.a("anchor")) { "ctr" -> "middle"; "b" -> "bottom"; else -> "top" }).append(';')
                out.append("<td")
                if (cs > 1) out.append(" colspan=\"$cs\""); if (rs > 1) out.append(" rowspan=\"$rs\"")
                out.append(" style=\"").append(css).append("\">")
                tc.child("txBody")?.let { paragraphs(it, listOfNotNull(defaultTextStyle), ctx, 1.0, ctx.colors.schemeHex("tx1") ?: "#000000", out, bold to textColor) }
                out.append("</td>")
                col += cs
            }
            out.append("</tr>")
        }
        out.append("</tbody></table></div>")
    }

    /** PowerPoint's built-in table styles are not stored in the file. Unknown ids get "Medium Style 2" in the matching accent. */
    private fun builtinTableStyle(id: String): XNode {
        val accent = when (id.uppercase()) {
            "{21E4AEA4-8DFA-4A89-87EB-49C32662AFE0}" -> 2; "{F5AB1C69-6EDB-4FF4-983F-18BD219EF322}" -> 3
            "{00A15C55-8517-42AA-B614-E9B94910E393}" -> 4; "{7DF18680-E054-41AD-8BC1-D1AEF772440D}" -> 5
            "{93296810-A885-4BE3-A3E7-6D5BEEA58F35}" -> 6; else -> 1
        }
        fun clr(v: String, tint: Int? = null) = "<a:schemeClr val=\"$v\">" + (if (tint != null) "<a:tint val=\"$tint\"/>" else "") + "</a:schemeClr>"
        fun edge(n: String) = "<a:$n><a:ln w=\"12700\"><a:solidFill>${clr("lt1")}</a:solidFill></a:ln></a:$n>"
        val xml = "<a:tblStyle>" +
            "<a:wholeTbl><a:tcTxStyle>${clr("dk1")}</a:tcTxStyle><a:tcStyle><a:tcBdr>${edge("left")}${edge("right")}${edge("top")}${edge("bottom")}${edge("insideH")}${edge("insideV")}</a:tcBdr><a:fill><a:solidFill>${clr("accent$accent", 20000)}</a:solidFill></a:fill></a:tcStyle></a:wholeTbl>" +
            "<a:band1H><a:tcStyle><a:fill><a:solidFill>${clr("accent$accent", 40000)}</a:solidFill></a:fill></a:tcStyle></a:band1H>" +
            "<a:firstRow><a:tcTxStyle b=\"on\">${clr("lt1")}</a:tcTxStyle><a:tcStyle><a:fill><a:solidFill>${clr("accent$accent")}</a:solidFill></a:fill></a:tcStyle></a:firstRow>" +
            "<a:firstCol><a:tcTxStyle b=\"on\">${clr("lt1")}</a:tcTxStyle><a:tcStyle><a:fill><a:solidFill>${clr("accent$accent")}</a:solidFill></a:fill></a:tcStyle></a:firstCol>" +
            "</a:tblStyle>"
        return XNode.parse(xml)
    }

    companion object {
        /** A scaled single slide is centred by [Html.page] with explicit padding; the `100vh` centring of the unscaled page is switched off. */
        fun fitCss(fit: Fit?): String = if (fit == null) "" else ".deck.one{min-height:0;display:block}"
        const val CANVAS_W = 960.0
        const val GAP = 16.0
        const val TOP = 12.0
        private val CSS = """
            .deck{width:960px;margin:0 auto;padding:12px 0 0}
            .deck.one{min-height:100vh;box-sizing:border-box;padding:0;display:flex;flex-direction:column;justify-content:center}
            .deck.one .slide{margin:0}
            .slide{position:relative;width:960px;height:%H%;margin:0 0 16px;overflow:hidden;font-family:'Carlito',Calibri,sans-serif;color:#000}
            .a{position:absolute}
            .sv{position:absolute;left:0;top:0;overflow:visible}
            .tx{overflow:visible}
            .p{margin:0;white-space:pre-wrap;overflow-wrap:break-word}
            .p a{text-decoration:underline}
            .tb{border-collapse:collapse;table-layout:fixed;width:100%}
            .tb td{overflow:hidden;overflow-wrap:break-word}
            .ph{display:flex;align-items:center;justify-content:center;border:1px dashed #9a9aa8;color:#777;font:13px sans-serif;background:rgba(150,150,160,.12);text-align:center}
            .hid{position:absolute;right:8px;top:8px;background:rgba(0,0,0,.6);color:#fff;font:12px sans-serif;padding:3px 8px;border-radius:10px}
            .cut{padding:16px;text-align:center;opacity:.8;font:13px sans-serif}
        """.trimIndent().replace("\n", "")
    }
}
