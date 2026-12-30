package com.personalserver.app.pdf

import com.personalserver.app.ByteArrayPdfSource
import com.personalserver.app.PKeyword
import com.personalserver.app.PName
import com.personalserver.app.PRef
import com.personalserver.app.PString
import com.personalserver.app.PStream
import com.personalserver.app.PdfByteSource
import com.personalserver.app.PdfIncomplete
import com.personalserver.app.PdfLexer
import com.personalserver.app.PdfReaderImpl
import com.personalserver.app.PdfSyntax
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Rectangle in page *display* space: points (1/72 in), origin top-left, rotation already applied. */
class PdfRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom
    fun union(o: PdfRect) = PdfRect(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
}

/** A clickable link on a page. Exactly one of [pageIndex] (>= 0) or [uri] is set. */
class PdfLink(val rect: PdfRect, val pageIndex: Int, val uri: String?, val yFraction: Float = 0f)

/**
 * Extracted text of one page. [boxes] has one entry per character of [text]; synthetic characters (inserted
 * spaces and line breaks) have a null box. Text is exactly what the file contains: nothing is OCR'd or guessed.
 */
class PdfPageText(val text: String, val boxes: Array<PdfRect?>) {

    /** Index of the character nearest to the point, or -1 when the page has no text with boxes. */
    fun nearestChar(x: Float, y: Float, maxDistance: Float = Float.POSITIVE_INFINITY): Int {
        var best = -1
        var bestDistance = Float.MAX_VALUE
        for (i in boxes.indices) {
            val b = boxes[i] ?: continue
            val dx = if (x < b.left) b.left - x else if (x > b.right) x - b.right else 0f
            val dy = if (y < b.top) b.top - y else if (y > b.bottom) y - b.bottom else 0f
            // Lines matter more than columns: weight vertical distance heavier.
            val d = dx * dx + dy * dy * 4f
            if (d < bestDistance) { bestDistance = d; best = i }
        }
        // Selection touches should not jump to an unrelated line/column when the user presses a blank margin.
        // Distances use a 2x vertical weighting, so compare against the same weighted coordinate system.
        if (maxDistance.isFinite() && bestDistance > maxDistance * maxDistance) return -1
        return best
    }

    /** Start (inclusive) and end (exclusive) of the word containing [index]. */
    fun wordAt(index: Int): IntRange? {
        if (index !in text.indices || text[index].isWhitespace()) return null
        var s = index
        var e = index
        while (s > 0 && !text[s - 1].isWhitespace()) s--
        while (e + 1 < text.length && !text[e + 1].isWhitespace()) e++
        return s..e
    }

    /** Merged per-line rectangles covering characters [start, end). */
    fun rectsFor(start: Int, end: Int): List<PdfRect> {
        val out = ArrayList<PdfRect>()
        var current: PdfRect? = null
        for (i in start.coerceAtLeast(0) until end.coerceAtMost(boxes.size)) {
            val b = boxes[i] ?: continue
            val c = current
            current = if (c != null && abs((c.top + c.bottom) / 2 - (b.top + b.bottom) / 2) < max(c.height, b.height) * 0.6f) c.union(b)
            else { if (c != null) out.add(c); b }
        }
        current?.let { out.add(it) }
        return out
    }

    /** All case-insensitive matches of [query] as [start, end) pairs. */
    fun find(query: String): List<IntArray> {
        if (query.isEmpty()) return emptyList()
        val hits = ArrayList<IntArray>()
        var from = 0
        while (true) {
            val at = text.indexOf(query, from, ignoreCase = true)
            if (at < 0) break
            hits.add(intArrayOf(at, at + query.length))
            from = at + max(1, query.length)
            if (hits.size >= 5000) break
        }
        return hits
    }

    companion object { val EMPTY = PdfPageText("", emptyArray()) }
}

/**
 * Read-only access to a PDF's page geometry, text and links, built on the same structure reader as the outline.
 * Not thread-safe by itself: every public call is synchronized. Nothing in the file is ever executed.
 */
class PdfContent private constructor(private val reader: PdfReaderImpl) {

    private class Page(val node: PdfReaderImpl.PageNode, val box: DoubleArray) {
        val rotate = node.rotate
        val width: Float
        val height: Float
        init {
            val w = (box[2] - box[0]).toFloat()
            val h = (box[3] - box[1]).toFloat()
            width = if (rotate == 90 || rotate == 270) h else w
            height = if (rotate == 90 || rotate == 270) w else h
        }
    }

    private val pages: List<Page>
    private val fontCache = HashMap<Any, PdfFont>()
    private val textCache = object : LinkedHashMap<Int, PdfPageText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PdfPageText>?) = size > 24
    }

    init {
        pages = reader.pageNodes().map { node ->
            val box = node.cropBox?.let { crop -> node.mediaBox?.let { intersect(crop, it) } ?: crop }
                ?: node.mediaBox ?: doubleArrayOf(0.0, 0.0, 612.0, 792.0)
            Page(node, if (box[2] - box[0] > 0 && box[3] - box[1] > 0) box else doubleArrayOf(0.0, 0.0, 612.0, 792.0))
        }
    }

    val pageCount: Int get() = pages.size

    @Synchronized fun pageSize(index: Int): Pair<Float, Float>? = pages.getOrNull(index)?.let { it.width to it.height }

    /** Document title/author-free: only the pieces the viewer needs. */
    @Synchronized fun pageText(index: Int): PdfPageText {
        textCache[index]?.let { return it }
        val page = pages.getOrNull(index) ?: return PdfPageText.EMPTY
        val result = try { extractText(page) } catch (_: Exception) { PdfPageText.EMPTY }
        textCache[index] = result
        return result
    }

    @Synchronized fun pageLinks(index: Int): List<PdfLink> {
        val page = pages.getOrNull(index) ?: return emptyList()
        return try { extractLinks(page) } catch (_: Exception) { emptyList() }
    }

    // ---- geometry -----------------------------------------------------------------------------------------

    private fun intersect(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val r = doubleArrayOf(max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3]))
        return if (r[2] > r[0] && r[3] > r[1]) r else null
    }

    /** Maps a point in default user space to display space. */
    private fun toDisplay(page: Page, x: Double, y: Double): Pair<Float, Float> {
        val ux = (x - page.box[0]).toFloat()
        val uy = (page.box[3] - y).toFloat()
        val w = (page.box[2] - page.box[0]).toFloat()
        val h = (page.box[3] - page.box[1]).toFloat()
        return when (page.rotate) {
            90 -> (h - uy) to ux
            180 -> (w - ux) to (h - uy)
            270 -> uy to (w - ux)
            else -> ux to uy
        }
    }

    private fun displayRect(page: Page, x0: Double, y0: Double, x1: Double, y1: Double): PdfRect {
        val a = toDisplay(page, x0, y0)
        val b = toDisplay(page, x1, y1)
        return PdfRect(min(a.first, b.first), min(a.second, b.second), max(a.first, b.first), max(a.second, b.second))
    }

    // ---- links --------------------------------------------------------------------------------------------

    private fun extractLinks(page: Page): List<PdfLink> {
        val here = pages.indexOf(page)
        val annots = reader.resolve(page.node.dict["Annots"]) as? List<*> ?: return emptyList()
        val out = ArrayList<PdfLink>()
        for (a in annots.take(2000)) {
            val dict = reader.asDict(reader.resolve(a)) ?: continue
            if ((reader.resolve(dict["Subtype"]) as? PName)?.value != "Link") continue
            val r = (reader.resolve(dict["Rect"]) as? List<*>)?.map { (reader.resolve(it) as? Number)?.toDouble() ?: return@map null } ?: continue
            if (r.size < 4 || r.any { it == null }) continue
            val rect = displayRect(page, r[0]!!, r[1]!!, r[2]!!, r[3]!!)
            var dest: Any? = dict["Dest"]
            var uri: String? = null
            if (dest == null) {
                val action = reader.asDict(reader.resolve(dict["A"]))
                when ((reader.resolve(action?.get("S")) as? PName)?.value) {
                    "GoTo" -> dest = action?.get("D")
                    // The contents-page buttons of many documents are "next / previous / first / last page" actions.
                    "Named" -> {
                        val target = when ((reader.resolve(action?.get("N")) as? PName)?.value) {
                            "NextPage" -> here + 1
                            "PrevPage" -> here - 1
                            "FirstPage" -> 0
                            "LastPage" -> pages.size - 1
                            else -> -1
                        }
                        if (target in pages.indices && target != here) out.add(PdfLink(rect, target, null))
                    }
                    "URI" -> uri = (reader.resolve(action?.get("URI")) as? PString)?.bytes?.let { String(it, StandardCharsets.UTF_8) }?.trim()
                }
            }
            if (uri != null) { if (uri.isNotEmpty()) out.add(PdfLink(rect, -1, uri)); continue }
            if (dest != null) {
                val target = reader.destinationOf(dest)
                if (target != null) {
                    val where = pages.getOrNull(target.page)
                    val down = if (where != null) PdfDestinationMath.scrollFraction(target, where.box, where.rotate) else 0f
                    out.add(PdfLink(rect, target.page, null, down))
                }
            }
        }
        return out
    }

    // ---- text ---------------------------------------------------------------------------------------------

    private class State {
        var ctm = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        var font: PdfFont? = null
        var fontSize = 1.0
        var charSpace = 0.0
        var wordSpace = 0.0
        var hScale = 1.0
        var leading = 0.0
        var rise = 0.0
        fun copy(): State { val s = State(); s.ctm = ctm.copyOf(); s.font = font; s.fontSize = fontSize; s.charSpace = charSpace
            s.wordSpace = wordSpace; s.hScale = hScale; s.leading = leading; s.rise = rise; return s }
    }

    /** [dir] is the reading direction in display space (0 = left-to-right, 90 = downwards, 180, 270); [across] is the baseline position across it. */
    private class Glyph(val text: String, val rect: PdfRect, val dir: Int, val across: Float, val along0: Float, val along1: Float, val size: Float)

    private fun mul(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3],
        a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
        a[4] * b[0] + a[5] * b[2] + b[4], a[4] * b[1] + a[5] * b[3] + b[5]
    )

    private fun extractText(page: Page): PdfPageText {
        val content = reader.streamBytes(page.node.dict["Contents"], 32 * 1024 * 1024) ?: return PdfPageText.EMPTY
        val glyphs = ArrayList<Glyph>()
        interpret(page, content, page.node.resources, State(), glyphs, 0, HashSet())
        return assemble(glyphs)
    }

    private fun fontFor(resources: Map<String, Any?>?, name: String): PdfFont? {
        val fonts = reader.asDict(reader.resolve(resources?.get("Font"))) ?: return null
        val raw = fonts[name] ?: return null
        val key: Any = (raw as? PRef)?.num ?: raw
        return fontCache.getOrPut(key) { PdfFont.load(reader, raw) }
    }

    private fun interpret(
        page: Page, data: ByteArray, resources: Map<String, Any?>?, initial: State,
        out: MutableList<Glyph>, depth: Int, visitedForms: MutableSet<Int>
    ) {
        val lexer = PdfLexer(data)
        val stack = ArrayList<State>()
        var st = initial
        var tm = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        var tlm = tm
        val operands = ArrayList<Any?>()
        var ops = 0

        fun showString(bytes: ByteArray) {
            val font = st.font ?: return
            for (g in font.decode(bytes)) {
                val adv = (g.width * st.fontSize + st.charSpace + (if (g.isSpaceCode) st.wordSpace else 0.0)) * st.hScale
                val glyphW = g.width * st.fontSize * st.hScale
                if (g.text.isNotEmpty() && out.size < 400_000) {
                    val trm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, st.rise), mul(tm, st.ctm))
                    val x0 = 0.0; val x1 = glyphW
                    val y0 = font.descent * st.fontSize; val y1 = font.ascent * st.fontSize
                    // corners through text rendering matrix (font size already folded into x1/y).
                    fun mx(x: Double, y: Double) = x * trm[0] + y * trm[2] + trm[4]
                    fun my(x: Double, y: Double) = x * trm[1] + y * trm[3] + trm[5]
                    val xs = doubleArrayOf(mx(x0, y0), mx(x1, y0), mx(x0, y1), mx(x1, y1))
                    val ys = doubleArrayOf(my(x0, y0), my(x1, y0), my(x0, y1), my(x1, y1))
                    val rect = displayRect(page, xs.min(), ys.min(), xs.max(), ys.max())
                    val base = toDisplay(page, mx(0.0, 0.0), my(0.0, 0.0))
                    val p1 = toDisplay(page, mx(1.0, 0.0), my(1.0, 0.0))
                    val dx = p1.first - base.first
                    val dy = p1.second - base.second
                    val dir = if (abs(dx) >= abs(dy)) (if (dx >= 0) 0 else 180) else (if (dy >= 0) 90 else 270)
                    val glyph = when (dir) {
                        0 -> Glyph(g.text, rect, dir, base.second, rect.left, rect.right, rect.height)
                        180 -> Glyph(g.text, rect, dir, base.second, -rect.right, -rect.left, rect.height)
                        90 -> Glyph(g.text, rect, dir, base.first, rect.top, rect.bottom, rect.width)
                        else -> Glyph(g.text, rect, dir, base.first, -rect.bottom, -rect.top, rect.width)
                    }
                    out.add(glyph)
                }
                tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, adv, 0.0), tm)
            }
        }

        fun num(i: Int): Double = (operands.getOrNull(i) as? Number)?.toDouble() ?: 0.0

        var guard = 0
        while (guard++ < 5_000_000) {
            val v = try { lexer.parseValue() } catch (_: PdfIncomplete) { break } catch (_: PdfSyntax) { lexer.pos++; continue }
            if (v !is PKeyword) { operands.add(v); if (operands.size > 64) operands.removeAt(0); continue }
            when (v.word) {
                "q" -> stack.add(st.copy())
                "Q" -> if (stack.isNotEmpty()) st = stack.removeAt(stack.size - 1)
                "cm" -> if (operands.size >= 6) st.ctm = mul(doubleArrayOf(num(0), num(1), num(2), num(3), num(4), num(5)), st.ctm)
                "BT" -> { tm = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0); tlm = tm }
                "Tf" -> { val n = (operands.getOrNull(0) as? PName)?.value; if (n != null) st.font = fontFor(resources, n); st.fontSize = num(1) }
                "Tc" -> st.charSpace = num(0)
                "Tw" -> st.wordSpace = num(0)
                "Tz" -> st.hScale = num(0) / 100.0
                "TL" -> st.leading = num(0)
                "Ts" -> st.rise = num(0)
                "Td" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, num(0), num(1)), tlm); tm = tlm }
                "TD" -> { st.leading = -num(1); tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, num(0), num(1)), tlm); tm = tlm }
                "Tm" -> { tlm = doubleArrayOf(num(0), num(1), num(2), num(3), num(4), num(5)); tm = tlm }
                "T*" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -st.leading), tlm); tm = tlm }
                "Tj" -> (operands.getOrNull(0) as? PString)?.let { showString(it.bytes) }
                "'" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -st.leading), tlm); tm = tlm; (operands.getOrNull(0) as? PString)?.let { showString(it.bytes) } }
                "\"" -> { st.wordSpace = num(0); st.charSpace = num(1); tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -st.leading), tlm); tm = tlm
                    (operands.getOrNull(2) as? PString)?.let { showString(it.bytes) } }
                "TJ" -> (operands.getOrNull(0) as? List<*>)?.forEach { item ->
                    when (item) {
                        is PString -> showString(item.bytes)
                        is Number -> tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, -item.toDouble() / 1000.0 * st.fontSize * st.hScale, 0.0), tm)
                    }
                }
                "Do" -> if (depth < 4) {
                    val name = (operands.getOrNull(0) as? PName)?.value
                    val xobjects = reader.asDict(reader.resolve(resources?.get("XObject")))
                    val ref = xobjects?.get(name)
                    val obj = reader.resolve(ref) as? PStream
                    val num = (ref as? PRef)?.num ?: -1
                    if (obj != null && (reader.resolve(obj.dict["Subtype"]) as? PName)?.value == "Form" && (num < 0 || visitedForms.add(num))) {
                        val bytes = reader.streamBytes(obj, 16 * 1024 * 1024)
                        if (bytes != null) {
                            val matrix = (reader.resolve(obj.dict["Matrix"]) as? List<*>)?.map { (reader.resolve(it) as? Number)?.toDouble() ?: 0.0 }
                            val formState = st.copy()
                            if (matrix != null && matrix.size >= 6) formState.ctm = mul(doubleArrayOf(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]), st.ctm)
                            val formRes = reader.asDict(reader.resolve(obj.dict["Resources"])) ?: resources
                            interpret(page, bytes, formRes, formState, out, depth + 1, visitedForms)
                        }
                        if (num >= 0) visitedForms.remove(num)
                    }
                }
                "BI" -> skipInlineImage(lexer, data)
            }
            operands.clear()
            if (++ops > 3_000_000) break
        }
    }

    /** Skips "BI ... ID <binary> EI" without interpreting the image. */
    private fun skipInlineImage(lexer: PdfLexer, data: ByteArray) {
        // advance to the ID keyword
        var guard = 0
        while (guard++ < 200) {
            val v = try { lexer.parseValue() } catch (_: Exception) { return }
            if (v is PKeyword && v.word == "ID") break
        }
        var i = lexer.pos + 1
        while (i + 2 < data.size) {
            if (data[i] == 'E'.code.toByte() && data[i + 1] == 'I'.code.toByte() &&
                (i + 2 >= data.size || data[i + 2].toInt().let { it == 32 || it == 10 || it == 13 || it == 9 || it == 0 }) &&
                (i == 0 || data[i - 1].toInt().let { it == 32 || it == 10 || it == 13 || it == 9 })) {
                lexer.pos = i + 2
                return
            }
            i++
        }
        lexer.pos = data.size
    }

    private fun assemble(glyphs: List<Glyph>): PdfPageText {
        val sb = StringBuilder()
        val boxes = ArrayList<PdfRect?>()
        fun addSynthetic(c: Char) { sb.append(c); boxes.add(null) }
        var prev: Glyph? = null
        for (g in glyphs) {
            val p = prev
            if (p != null) {
                val size = max(p.size, g.size)
                val sameLine = p.dir == g.dir && abs(g.across - p.across) <= size * 0.45f
                if (!sameLine) {
                    if (sb.isNotEmpty() && sb.last() != '\n') addSynthetic('\n')
                } else {
                    val gap = g.along0 - p.along1
                    val backwards = g.along1 < p.along0 - (p.along1 - p.along0)
                    if (backwards) addSynthetic('\n')
                    else if (gap > size * 0.22f && sb.isNotEmpty() && !sb.last().isWhitespace() && !g.text.first().isWhitespace()) addSynthetic(' ')
                }
            }
            for (ch in g.text) { sb.append(ch); boxes.add(g.rect) }
            prev = g
        }
        return PdfPageText(sb.toString(), boxes.toTypedArray())
    }

    companion object {
        /** Opens [source] for content access. Returns null for files this reader can't use (encrypted, damaged, not a PDF). */
        fun open(source: PdfByteSource, password: String? = null): PdfContent? = try {
            val reader = PdfReaderImpl(source)
            reader.openForContent(password)
            PdfContent(reader).takeIf { it.pageCount > 0 }
        } catch (_: Exception) { null }

        fun open(bytes: ByteArray, password: String? = null): PdfContent? = open(ByteArrayPdfSource(bytes), password)
    }
}
