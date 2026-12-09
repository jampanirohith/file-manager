package com.example.universalviewer.md

/**
 * Inline Markdown: code spans, emphasis (CommonMark delimiter rules), strike-through, links, images, reference links,
 * autolinks, `$math$`, entities and escapes. Raw HTML is never kept: `<br>` becomes a line break, `<img>` an image
 * placeholder, every other tag is dropped and its text stays.
 */
class MarkdownInlineParser(private val refs: Map<String, Pair<String, String?>>) {

    private class Delim(val ch: Char, var count: Int, val orig: Int, val canOpen: Boolean, var canClose: Boolean)

    fun parse(src: String, allowLinks: Boolean = true, depth: Int = 0): List<Inline> {
        if (src.isEmpty()) return emptyList()
        if (depth > 6) return listOf(Inline.Text(src))
        val n = src.length
        val nodes = ArrayList<Any>()
        val text = StringBuilder()
        fun flush() { if (text.isNotEmpty()) { nodes.add(Inline.Text(text.toString())); text.setLength(0) } }
        var delimCount = 0
        var i = 0
        while (i < n) {
            val c = src[i]
            when {
                c == '\\' -> {
                    val nx = if (i + 1 < n) src[i + 1] else '\u0000'
                    when {
                        nx == '\n' -> { flush(); nodes.add(Inline.LineBreak); i += 2; while (i < n && src[i] == ' ') i++ }
                        nx != '\u0000' && isAsciiPunct(nx) -> { text.append(nx); i += 2 }
                        else -> { text.append('\\'); i++ }
                    }
                }
                c == '`' -> {
                    var r = 1
                    while (i + r < n && src[i + r] == '`') r++
                    val close = findBacktickRun(src, i + r, r)
                    if (close < 0) { repeat(r) { text.append('`') }; i += r }
                    else {
                        var content = src.substring(i + r, close).replace('\n', ' ')
                        if (content.length >= 2 && content.first() == ' ' && content.last() == ' ' && content.isNotBlank()) {
                            content = content.substring(1, content.length - 1)
                        }
                        flush(); nodes.add(Inline.Code(content)); i = close + r
                    }
                }
                c == '$' -> {
                    val end = mathEnd(src, i)
                    if (end < 0) { text.append('$'); i++ }
                    else {
                        val dollars = if (src.startsWith("$$", i)) 2 else 1
                        flush(); nodes.add(Inline.Math(src.substring(i + dollars, end).trim())); i = end + dollars
                    }
                }
                c == '!' && i + 1 < n && src[i + 1] == '[' -> {
                    val next = tryLink(src, i + 1, true, allowLinks, depth, nodes, text)
                    if (next < 0) { text.append('!'); i++ } else i = next
                }
                c == '[' -> {
                    val next = tryLink(src, i, false, allowLinks, depth, nodes, text)
                    if (next < 0) { text.append('['); i++ } else i = next
                }
                c == '<' -> {
                    val next = tryAngle(src, i, allowLinks, nodes, text)
                    if (next < 0) { text.append('<'); i++ } else i = next
                }
                c == '*' || c == '_' || c == '~' -> {
                    var r = 1
                    while (i + r < n && src[i + r] == c) r++
                    if (c == '~' && r != 2) { repeat(r) { text.append(c) }; i += r }
                    else {
                        val prev = if (i == 0) ' ' else src[i - 1]
                        val next = if (i + r >= n) ' ' else src[i + r]
                        val prevWs = prev.isWhitespace(); val nextWs = next.isWhitespace()
                        val prevP = isPunct(prev); val nextP = isPunct(next)
                        val left = !nextWs && (!nextP || prevWs || prevP)
                        val right = !prevWs && (!prevP || nextWs || nextP)
                        val open: Boolean; val close: Boolean
                        if (c == '_') { open = left && (!right || prevP); close = right && (!left || nextP) }
                        else { open = left; close = right }
                        flush(); nodes.add(Delim(c, r, r, open, close)); delimCount++
                        i += r
                    }
                }
                c == '&' -> {
                    val m = ENTITY.matchAt(src, i)
                    val decoded = m?.let { decodeEntity(it.groupValues[1]) }
                    if (m != null && decoded != null) { text.append(decoded); i += m.value.length } else { text.append('&'); i++ }
                }
                c == '\n' -> {
                    var spaces = 0
                    while (text.isNotEmpty() && text.last() == ' ') { text.setLength(text.length - 1); spaces++ }
                    if (spaces >= 2) { flush(); nodes.add(Inline.LineBreak) } else text.append(' ')
                    i++
                    while (i < n && src[i] == ' ') i++
                }
                c == 'h' && allowLinks && (i == 0 || !src[i - 1].isLetterOrDigit()) &&
                    (src.startsWith("http://", i) || src.startsWith("https://", i)) -> {
                    val end = bareUrlEnd(src, i)
                    val url = src.substring(i, end)
                    if (url.length > 8) { flush(); nodes.add(Inline.Link(listOf(Inline.Text(url)), url)); i = end }
                    else { text.append(c); i++ }
                }
                else -> { text.append(c); i++ }
            }
        }
        flush()
        if (delimCount in 1..MAX_DELIMS) processEmphasis(nodes)
        return finish(nodes)
    }

    // ---- emphasis -----------------------------------------------------------------------------------------

    private fun processEmphasis(nodes: ArrayList<Any>) {
        var ci = 0
        while (ci < nodes.size) {
            val d = nodes[ci] as? Delim
            if (d == null || !d.canClose || d.count == 0) { ci++; continue }
            var oi = ci - 1
            var found = -1
            while (oi >= 0) {
                val o = nodes[oi] as? Delim
                if (o != null && o.ch == d.ch && o.canOpen && o.count > 0) {
                    val oddMatch = d.ch != '~' && (o.canClose || d.canOpen) &&
                        (o.orig + d.orig) % 3 == 0 && !(o.orig % 3 == 0 && d.orig % 3 == 0)
                    if (!oddMatch) { found = oi; break }
                }
                oi--
            }
            if (found < 0) { d.canClose = false; ci++; continue }
            val o = nodes[found] as Delim
            val use = if (d.ch == '~') 2 else if (o.count >= 2 && d.count >= 2) 2 else 1
            val inner = finish(ArrayList(nodes.subList(found + 1, ci)))
            val node: Inline = when {
                d.ch == '~' -> Inline.Strike(inner)
                use == 2 -> Inline.Strong(inner)
                else -> Inline.Emphasis(inner)
            }
            for (k in ci - 1 downTo found + 1) nodes.removeAt(k)
            nodes.add(found + 1, node)
            ci = found + 2
            o.count -= use
            d.count -= use
            if (o.count == 0) { nodes.removeAt(found); ci-- }
            if (d.count == 0) nodes.removeAt(ci)
        }
    }

    private fun finish(nodes: List<Any>): List<Inline> {
        val out = ArrayList<Inline>()
        fun addText(s: String) {
            if (s.isEmpty()) return
            val last = out.lastOrNull()
            if (last is Inline.Text) out[out.size - 1] = Inline.Text(last.text + s) else out.add(Inline.Text(s))
        }
        for (node in nodes) {
            when (node) {
                is Inline.Text -> addText(node.text)
                is Delim -> addText(node.ch.toString().repeat(node.count))
                is Inline -> out.add(node)
            }
        }
        return out
    }

    // ---- links and images ---------------------------------------------------------------------------------

    /** Returns the index after the construct, or -1 (and leaves [nodes] untouched) when it is not a link. */
    private fun tryLink(src: String, start: Int, image: Boolean, allowLinks: Boolean, depth: Int,
                        nodes: ArrayList<Any>, text: StringBuilder): Int {
        if (!image && !allowLinks) return -1
        val n = src.length
        var k = start + 1
        var level = 1
        while (k < n) {
            val ch = src[k]
            if (ch == '\\') { k += 2; continue }
            if (ch == '`') {
                var r = 1
                while (k + r < n && src[k + r] == '`') r++
                val close = findBacktickRun(src, k + r, r)
                k = if (close < 0) k + r else close + r
                continue
            }
            if (ch == '[') level++
            if (ch == ']') { level--; if (level == 0) break }
            k++
        }
        if (k >= n) return -1
        val label = src.substring(start + 1, k)
        if (label.length > 2000) return -1
        var url: String? = null
        var after = k + 1

        if (after < n && src[after] == '(') {
            val parsed = parseInlineDestination(src, after + 1)
            if (parsed != null) { url = parsed.first; after = parsed.second }
        }
        if (url == null) {
            if (after < n && src[after] == '[') {
                val close = src.indexOf(']', after + 1)
                if (close > after) {
                    val key = src.substring(after + 1, close).ifBlank { label }
                    refs[normalizeLabel(key)]?.let { url = it.first; after = close + 1 }
                }
            }
            if (url == null && !label.startsWith("^")) refs[normalizeLabel(label)]?.let { url = it.first }
            if (url == null) return -1
        }
        if (text.isNotEmpty()) { nodes.add(Inline.Text(text.toString())); text.setLength(0) }
        if (image) {
            nodes.add(Inline.Image(plain(parse(label, false, depth + 1)), url!!))
        } else {
            nodes.add(Inline.Link(parse(label, false, depth + 1), url!!))
        }
        return after
    }

    private fun parseInlineDestination(src: String, from: Int): Pair<String, Int>? {
        val n = src.length
        var p = from
        while (p < n && (src[p] == ' ' || src[p] == '\n' || src[p] == '\t')) p++
        if (p >= n) return null
        val dest: String
        if (src[p] == '<') {
            val close = src.indexOf('>', p + 1)
            if (close < 0 || src.substring(p, close).contains('\n')) return null
            dest = src.substring(p + 1, close); p = close + 1
        } else {
            val b = StringBuilder()
            var depth = 0
            while (p < n) {
                val ch = src[p]
                if (ch == '\\' && p + 1 < n && isAsciiPunct(src[p + 1])) { b.append(src[p + 1]); p += 2; continue }
                if (ch == ' ' || ch == '\n' || ch == '\t') break
                if (ch == '(') depth++
                if (ch == ')') { if (depth == 0) break; depth-- }
                b.append(ch); p++
            }
            if (depth != 0) return null
            dest = b.toString()
        }
        while (p < n && (src[p] == ' ' || src[p] == '\n' || src[p] == '\t')) p++
        if (p < n && (src[p] == '"' || src[p] == '\'' || src[p] == '(')) {
            val closeCh = if (src[p] == '(') ')' else src[p]
            var q = p + 1
            while (q < n && src[q] != closeCh) { if (src[q] == '\\') q++; q++ }
            if (q >= n) return null
            p = q + 1
            while (p < n && (src[p] == ' ' || src[p] == '\n' || src[p] == '\t')) p++
        }
        if (p >= n || src[p] != ')') return null
        return dest.trim() to p + 1
    }

    // ---- angle brackets: autolinks and HTML ---------------------------------------------------------------

    private fun tryAngle(src: String, i: Int, allowLinks: Boolean, nodes: ArrayList<Any>, text: StringBuilder): Int {
        fun flushText() { if (text.isNotEmpty()) { nodes.add(Inline.Text(text.toString())); text.setLength(0) } }
        AUTOLINK.matchAt(src, i)?.let { m ->
            val url = m.groupValues[1]
            flushText()
            nodes.add(if (allowLinks) Inline.Link(listOf(Inline.Text(url)), url) else Inline.Text(url))
            return i + m.value.length
        }
        EMAIL.matchAt(src, i)?.let { m ->
            val address = m.groupValues[1]
            flushText()
            nodes.add(if (allowLinks) Inline.Link(listOf(Inline.Text(address)), "mailto:$address") else Inline.Text(address))
            return i + m.value.length
        }
        if (src.startsWith("<!--", i)) {
            val end = src.indexOf("-->", i + 4)
            return if (end < 0) src.length else end + 3
        }
        val m = HTML_TAG.matchAt(src, i) ?: return -1
        val name = m.groupValues[1].lowercase()
        when (name) {
            "br" -> { flushText(); nodes.add(Inline.LineBreak) }
            "img" -> {
                val attrs = m.groupValues[2]
                val srcAttr = attribute(attrs, "src")
                if (srcAttr != null) { flushText(); nodes.add(Inline.Image(attribute(attrs, "alt").orEmpty(), srcAttr)) }
            }
            else -> {}
        }
        return i + m.value.length
    }

    private fun attribute(attrs: String, name: String): String? {
        val m = Regex("""(?i)\b$name\s*=\s*("([^"]*)"|'([^']*)'|([^\s"'>]+))""").find(attrs) ?: return null
        return (m.groups[2] ?: m.groups[3] ?: m.groups[4])?.value?.let { decodeEntities(it) }
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private fun findBacktickRun(src: String, from: Int, length: Int): Int {
        var pos = from
        while (true) {
            val idx = src.indexOf('`', pos)
            if (idx < 0) return -1
            var r = 1
            while (idx + r < src.length && src[idx + r] == '`') r++
            if (r == length) return idx
            pos = idx + r
        }
    }

    private fun mathEnd(src: String, i: Int): Int {
        val n = src.length
        if (src.startsWith("$$", i)) {
            val end = src.indexOf("$$", i + 2)
            if (end < 0 || end == i + 2) return -1
            return end
        }
        if (i + 1 >= n) return -1
        val first = src[i + 1]
        if (first.isWhitespace() || first == '$') return -1
        if (i > 0 && src[i - 1].isLetterOrDigit()) return -1
        var j = i + 1
        while (j < n) {
            val ch = src[j]
            if (ch == '\n') return -1
            if (ch == '\\') { j += 2; continue }
            if (ch == '$') {
                if (src[j - 1].isWhitespace()) return -1
                if (j + 1 < n && src[j + 1].isDigit()) return -1
                return j
            }
            j++
        }
        return -1
    }

    private fun bareUrlEnd(src: String, from: Int): Int {
        var e = from
        while (e < src.length && !src[e].isWhitespace() && src[e] != '<' && src[e] != '>') e++
        while (e > from) {
            val ch = src[e - 1]
            if (ch in "?!.,:;*_~'\"") { e--; continue }
            if (ch == ')') {
                val seg = src.substring(from, e)
                if (seg.count { it == ')' } > seg.count { it == '(' }) { e--; continue }
            }
            if (ch == ']') { e--; continue }
            break
        }
        return e
    }

    companion object {
        const val MAX_DELIMS = 4000
        private val ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[A-Za-z][A-Za-z0-9]{1,31});")
        private val AUTOLINK = Regex("<((?:https?|mailto):[^\\s<>]+)>")
        private val EMAIL = Regex("<([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})>")
        private val HTML_TAG = Regex("</?([A-Za-z][A-Za-z0-9-]*)((?:\\s+[^<>]*?)?)\\s*/?>")

        fun isAsciiPunct(c: Char): Boolean = c in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

        fun isPunct(c: Char): Boolean {
            if (c.code < 128) return isAsciiPunct(c)
            return when (Character.getType(c).toByte()) {
                Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                Character.OTHER_PUNCTUATION -> true
                else -> false
            }
        }

        fun normalizeLabel(label: String): String = label.trim().replace(Regex("\\s+"), " ").lowercase()

        private val NAMED = mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
            "copy" to "©", "reg" to "®", "trade" to "™", "mdash" to "—", "ndash" to "–", "hellip" to "…",
            "laquo" to "«", "raquo" to "»", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
            "middot" to "·", "bull" to "•", "times" to "×", "divide" to "÷", "deg" to "°", "plusmn" to "±",
            "larr" to "←", "rarr" to "→", "uarr" to "↑", "darr" to "↓", "harr" to "↔", "check" to "✓",
            "euro" to "€", "pound" to "£", "yen" to "¥", "cent" to "¢", "sect" to "§", "para" to "¶",
            "infin" to "∞", "ne" to "≠", "le" to "≤", "ge" to "≥", "micro" to "µ", "frac12" to "½",
        )

        /** [body] is the text between `&` and `;`. */
        fun decodeEntity(body: String): String? {
            if (body.startsWith("#")) {
                val code = (if (body.length > 1 && (body[1] == 'x' || body[1] == 'X')) body.substring(2).toIntOrNull(16)
                else body.substring(1).toIntOrNull()) ?: return null
                if (code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) return "�"
                return String(Character.toChars(code))
            }
            return NAMED[body]
        }

        fun decodeEntities(value: String): String =
            ENTITY.replace(value) { decodeEntity(it.groupValues[1]) ?: it.value }

        fun plain(inlines: List<Inline>): String {
            val b = StringBuilder()
            fun walk(list: List<Inline>) {
                for (node in list) when (node) {
                    is Inline.Text -> b.append(node.text)
                    is Inline.Code -> b.append(node.text)
                    is Inline.Math -> b.append(node.tex)
                    is Inline.Emphasis -> walk(node.children)
                    is Inline.Strong -> walk(node.children)
                    is Inline.Strike -> walk(node.children)
                    is Inline.Link -> walk(node.children)
                    is Inline.Image -> b.append(node.alt)
                    Inline.LineBreak -> b.append('\n')
                }
            }
            walk(inlines)
            return b.toString()
        }
    }
}
