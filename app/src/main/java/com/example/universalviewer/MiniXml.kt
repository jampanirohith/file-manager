package com.example.universalviewer

/**
 * A small, forgiving XML tokenizer for reading text out of Office/ODF packages. Android-free.
 *
 * It never expands entities declared in a DOCTYPE (only the five predefined ones and numeric references),
 * so hostile documents cannot trigger entity-expansion attacks. Namespaces are not resolved: names keep their
 * prefix exactly as written (`w:p`, `text:h`).
 */
object MiniXml {

    sealed class Token {
        class Start(val name: String, val attrs: Map<String, String>, val selfClosing: Boolean) : Token()
        class End(val name: String) : Token()
        class Text(val text: String) : Token()
    }

    /** Calls [onToken] for every token. A self-closing tag produces a Start (selfClosing = true) followed by an End. */
    fun parse(xml: CharSequence, onToken: (Token) -> Unit) {
        val s = xml.toString()
        val n = s.length
        var i = 0
        if (s.startsWith("\uFEFF")) i = 1
        while (i < n) {
            val lt = s.indexOf('<', i)
            if (lt < 0) {
                emitText(s, i, n, onToken)
                break
            }
            if (lt > i) emitText(s, i, lt, onToken)
            when {
                s.startsWith("<!--", lt) -> {
                    val end = s.indexOf("-->", lt + 4)
                    i = if (end < 0) n else end + 3
                }
                s.startsWith("<![CDATA[", lt) -> {
                    val end = s.indexOf("]]>", lt + 9)
                    val stop = if (end < 0) n else end
                    if (stop > lt + 9) onToken(Token.Text(s.substring(lt + 9, stop)))
                    i = if (end < 0) n else end + 3
                }
                s.startsWith("<?", lt) -> {
                    val end = s.indexOf("?>", lt + 2)
                    i = if (end < 0) n else end + 2
                }
                s.startsWith("<!", lt) -> i = skipDeclaration(s, lt)
                s.startsWith("</", lt) -> {
                    val gt = s.indexOf('>', lt + 2)
                    val stop = if (gt < 0) n else gt
                    onToken(Token.End(s.substring(lt + 2, stop).trim()))
                    i = if (gt < 0) n else gt + 1
                }
                else -> i = startTag(s, lt, onToken)
            }
        }
    }

    private fun emitText(s: String, from: Int, to: Int, onToken: (Token) -> Unit) {
        if (to <= from) return
        val raw = s.substring(from, to)
        onToken(Token.Text(if (raw.indexOf('&') >= 0) decode(raw) else raw))
    }

    /** `<!DOCTYPE ...>` possibly with an internal subset in [ ]; skipped without interpretation. */
    private fun skipDeclaration(s: String, start: Int): Int {
        var depth = 0
        var i = start + 2
        var quote = 0.toChar()
        while (i < s.length) {
            val c = s[i]
            if (quote != 0.toChar()) {
                if (c == quote) quote = 0.toChar()
            } else when (c) {
                '"', '\'' -> quote = c
                '[' -> depth++
                ']' -> depth--
                '>' -> if (depth <= 0) return i + 1
            }
            i++
        }
        return s.length
    }

    private fun startTag(s: String, lt: Int, onToken: (Token) -> Unit): Int {
        val n = s.length
        var i = lt + 1
        val nameStart = i
        while (i < n && !s[i].isWhitespace() && s[i] != '>' && s[i] != '/') i++
        val name = s.substring(nameStart, i)
        val attrs = LinkedHashMap<String, String>(4)
        var selfClosing = false
        while (i < n) {
            while (i < n && s[i].isWhitespace()) i++
            if (i >= n) break
            val c = s[i]
            if (c == '>') { i++; break }
            if (c == '/') { selfClosing = true; i++; continue }
            val keyStart = i
            while (i < n && !s[i].isWhitespace() && s[i] != '=' && s[i] != '>' && s[i] != '/') i++
            val key = s.substring(keyStart, i)
            while (i < n && s[i].isWhitespace()) i++
            if (i < n && s[i] == '=') {
                i++
                while (i < n && s[i].isWhitespace()) i++
                if (i < n && (s[i] == '"' || s[i] == '\'')) {
                    val q = s[i]
                    val end = s.indexOf(q, i + 1)
                    val stop = if (end < 0) n else end
                    val raw = s.substring(i + 1, stop)
                    attrs[key] = if (raw.indexOf('&') >= 0) decode(raw) else raw
                    i = if (end < 0) n else end + 1
                } else {
                    val vs = i
                    while (i < n && !s[i].isWhitespace() && s[i] != '>') i++
                    attrs[key] = s.substring(vs, i)
                }
            } else if (key.isNotEmpty()) {
                attrs[key] = ""
            }
        }
        if (name.isNotEmpty()) {
            onToken(Token.Start(name, attrs, selfClosing))
            if (selfClosing) onToken(Token.End(name))
        }
        return i
    }

    fun decode(raw: String): String {
        if (raw.indexOf('&') < 0) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '&') { out.append(c); i++; continue }
            val semi = raw.indexOf(';', i + 1)
            if (semi < 0 || semi - i > 10) { out.append(c); i++; continue }
            val entity = raw.substring(i + 1, semi)
            val replacement: String? = when {
                entity == "amp" -> "&"
                entity == "lt" -> "<"
                entity == "gt" -> ">"
                entity == "quot" -> "\""
                entity == "apos" -> "'"
                entity.startsWith("#x") || entity.startsWith("#X") ->
                    entity.substring(2).toIntOrNull(16)?.takeIf { isValidCodePoint(it) }?.let { String(Character.toChars(it)) }
                entity.startsWith("#") ->
                    entity.substring(1).toIntOrNull()?.takeIf { isValidCodePoint(it) }?.let { String(Character.toChars(it)) }
                else -> null
            }
            if (replacement == null) { out.append(c); i++ } else { out.append(replacement); i = semi + 1 }
        }
        return out.toString()
    }

    private fun isValidCodePoint(cp: Int) = cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF
}
