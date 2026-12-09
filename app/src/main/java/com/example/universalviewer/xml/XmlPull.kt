package com.example.universalviewer.xml

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader

class XmlParseException(message: String) : IOException(message)

/**
 * A small, forgiving, streaming XML pull parser used for Office/ODF/EPUB parts.
 *
 * It is deliberately not a general XML implementation: it never resolves DOCTYPEs or external entities
 * (so XXE and entity-expansion attacks are impossible), keeps memory constant while streaming a large
 * worksheet, and exposes qualified names plus local names so callers can ignore namespace prefixes.
 */
class XmlPull(reader: Reader) : java.io.Closeable {

    enum class Event { START, END, TEXT, EOF }

    private val input = java.io.BufferedReader(reader, 32 * 1024)
    private val pb = IntArray(16)
    private var pbn = 0

    var event: Event = Event.EOF
        private set

    /** Qualified name of the current START/END element, e.g. "w:p". */
    var name: String = ""
        private set

    /** Name without prefix, e.g. "p". */
    val localName: String get() = name.substringAfter(':')

    /** Text of the current TEXT event (entities decoded). */
    var text: String = ""
        private set

    /** Depth of the current element: 1 inside the root element. START of root has depth 1. */
    var depth: Int = 0
        private set

    private val attrNames = ArrayList<String>(8)
    private val attrValues = ArrayList<String>(8)
    private val stack = ArrayList<String>()
    private var pendingEnd: String? = null

    val attributeCount: Int get() = attrNames.size
    fun attributeName(i: Int): String = attrNames[i]
    fun attributeValue(i: Int): String = attrValues[i]

    /** Attribute by exact qualified name. */
    fun attr(qualified: String): String? {
        for (i in attrNames.indices) if (attrNames[i] == qualified) return attrValues[i]
        return null
    }

    /** Attribute by local name, ignoring any prefix ("val" matches "w:val"). First match wins. */
    fun attrLocal(local: String): String? {
        for (i in attrNames.indices) {
            val n = attrNames[i]
            if (n == local || (n.length > local.length && n[n.length - local.length - 1] == ':' && n.endsWith(local))) return attrValues[i]
        }
        return null
    }

    init {
        // Drop a leading byte-order mark (UTF-8/16 BOMs decode to U+FEFF).
        val first = input.read()
        if (first != 0xFEFF && first >= 0) { pb[pbn++] = first }
    }

    private fun read(): Int = if (pbn > 0) pb[--pbn] else input.read()

    /** LIFO push-back: the last character pushed is the next one read. */
    private fun unread(c: Int) { pb[pbn++] = c }

    fun next(): Event {
        pendingEnd?.let {
            pendingEnd = null
            name = it
            event = Event.END
            depth--
            if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            return event
        }
        while (true) {
            val c = read()
            if (c < 0) { event = Event.EOF; return event }
            if (c == '<'.code) {
                val d = read()
                when {
                    d == '/'.code -> { readEndTag(); return event }
                    d == '?'.code -> { skipUntil("?>"); continue }
                    d == '!'.code -> {
                        val e1 = read()
                        if (e1 == '-'.code) {
                            read() // second '-'
                            skipUntil("-->")
                            continue
                        } else if (e1 == '['.code) {
                            // <![CDATA[ ... ]]>
                            for (i in 0 until 6) read()
                            val sb = StringBuilder()
                            readUntil("]]>", sb)
                            text = sb.toString()
                            event = Event.TEXT
                            return event
                        } else {
                            skipDoctype()
                            continue
                        }
                    }
                    d < 0 -> { event = Event.EOF; return event }
                    else -> { unread(d); readStartTag(); return event }
                }
            } else {
                unread(c)
                readText()
                return event
            }
        }
    }

    private fun readText() {
        val sb = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) break
            if (c == '<'.code) {
                val d = read()
                if (d == '!'.code) {
                    val e = read()
                    if (e == '['.code) {
                        for (i in 0 until 6) read()
                        readUntil("]]>", sb)
                        continue
                    }
                    unread(e); unread('!'.code); unread('<'.code)
                    break
                }
                unread(d); unread('<'.code)
                break
            }
            if (c == '&'.code) sb.append(readEntity()) else sb.append(c.toChar())
        }
        text = sb.toString()
        event = Event.TEXT
    }

    private fun readEntity(): String {
        val sb = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return "&" + sb
            if (c == ';'.code) break
            sb.append(c.toChar())
            if (sb.length > 12) return "&$sb"
        }
        val e = sb.toString()
        return when {
            e == "lt" -> "<"
            e == "gt" -> ">"
            e == "amp" -> "&"
            e == "quot" -> "\""
            e == "apos" -> "'"
            e.startsWith("#x") || e.startsWith("#X") -> codePoint(e.substring(2), 16) ?: "&$e;"
            e.startsWith("#") -> codePoint(e.substring(1), 10) ?: "&$e;"
            else -> "&$e;"
        }
    }

    private fun codePoint(digits: String, radix: Int): String? {
        val cp = digits.toIntOrNull(radix) ?: return null
        if (cp < 0 || cp > 0x10FFFF) return null
        return String(Character.toChars(cp))
    }

    private fun skipUntil(end: String) {
        var matched = 0
        while (true) {
            val c = read()
            if (c < 0) return
            if (c == end[matched].code) { matched++; if (matched == end.length) return }
            else matched = if (c == end[0].code) 1 else 0
        }
    }

    private fun readUntil(end: String, sb: StringBuilder) {
        val tmp = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) { sb.append(tmp); return }
            tmp.append(c.toChar())
            if (tmp.length >= end.length && tmp.endsWith(end)) {
                sb.append(tmp, 0, tmp.length - end.length)
                return
            }
            if (tmp.length > 4096) { sb.append(tmp, 0, tmp.length - end.length); tmp.delete(0, tmp.length - end.length) }
        }
    }

    /** Skips a <!DOCTYPE ...> declaration including a bracketed internal subset. Never interprets it. */
    private fun skipDoctype() {
        var bracket = 0
        while (true) {
            val c = read()
            if (c < 0) return
            when (c) {
                '['.code -> bracket++
                ']'.code -> bracket--
                '>'.code -> if (bracket <= 0) return
            }
        }
    }

    private fun readName(first: Int): String {
        val sb = StringBuilder()
        var c = first
        while (c >= 0 && !c.toChar().isWhitespace() && c != '>'.code && c != '/'.code && c != '='.code) {
            sb.append(c.toChar())
            c = read()
        }
        unread(c)
        return sb.toString()
    }

    private fun skipWs(): Int {
        var c = read()
        while (c >= 0 && c.toChar().isWhitespace()) c = read()
        return c
    }

    private fun readStartTag() {
        attrNames.clear(); attrValues.clear()
        val first = read()
        val tag = readName(first)
        var selfClosing = false
        while (true) {
            val c = skipWs()
            if (c < 0) throw XmlParseException("Unexpected end inside <$tag>")
            if (c == '>'.code) break
            if (c == '/'.code) {
                val d = read()
                if (d == '>'.code) { selfClosing = true; break }
                continue
            }
            val attrName = readName(c)
            var d = skipWs()
            if (d != '='.code) { unread(d); attrNames.add(attrName); attrValues.add(""); continue }
            d = skipWs()
            val quote = d
            val sb = StringBuilder()
            if (quote == '"'.code || quote == '\''.code) {
                while (true) {
                    val ch = read()
                    if (ch < 0 || ch == quote) break
                    if (ch == '&'.code) sb.append(readEntity()) else sb.append(ch.toChar())
                }
            } else {
                var ch = quote
                while (ch >= 0 && !ch.toChar().isWhitespace() && ch != '>'.code) { sb.append(ch.toChar()); ch = read() }
                unread(ch)
            }
            attrNames.add(attrName)
            attrValues.add(sb.toString())
        }
        name = tag
        stack.add(tag)
        depth++
        event = Event.START
        if (selfClosing) pendingEnd = tag
    }

    private fun readEndTag() {
        val first = read()
        val tag = readName(first)
        var c = read()
        while (c >= 0 && c != '>'.code) c = read()
        name = tag
        event = Event.END
        depth--
        if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
    }

    /** After a START event: skips the rest of that element including children. */
    fun skipElement() {
        if (event != Event.START) return
        val target = depth
        while (true) {
            val e = next()
            if (e == Event.EOF) return
            if (e == Event.END && depth == target - 1) return
        }
    }

    /** After a START event: concatenated text of that element (children's text included), consuming it. */
    fun readElementText(): String {
        if (event != Event.START) return ""
        val target = depth
        val sb = StringBuilder()
        while (true) {
            val e = next()
            if (e == Event.EOF) break
            if (e == Event.TEXT) sb.append(text)
            if (e == Event.END && depth == target - 1) break
        }
        return sb.toString()
    }

    override fun close() { try { input.close() } catch (_: IOException) { } }

    companion object {
        fun fromBytes(bytes: ByteArray): XmlPull = XmlPull(InputStreamReader(java.io.ByteArrayInputStream(bytes), detectCharset(bytes)))
        fun fromStream(stream: InputStream): XmlPull {
            val head = java.io.PushbackInputStream(stream, 256)
            val buf = ByteArray(256)
            val n = head.read(buf)
            if (n > 0) head.unread(buf, 0, n)
            return XmlPull(InputStreamReader(head, detectCharset(if (n > 0) buf.copyOf(n) else ByteArray(0))))
        }
        fun fromString(text: String): XmlPull = XmlPull(StringReader(text))

        fun detectCharset(head: ByteArray): java.nio.charset.Charset {
            if (head.size >= 2) {
                val b0 = head[0].toInt() and 0xFF
                val b1 = head[1].toInt() and 0xFF
                if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
                if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
                if (b0 == 0x3C && b1 == 0x00) return Charsets.UTF_16LE
                if (b0 == 0x00 && b1 == 0x3C) return Charsets.UTF_16BE
            }
            val asc = String(head, Charsets.ISO_8859_1)
            val m = Regex("encoding\\s*=\\s*[\"']([A-Za-z0-9_.:-]+)[\"']").find(asc)
            if (m != null) {
                try { return java.nio.charset.Charset.forName(m.groupValues[1]) } catch (_: Exception) { }
            }
            return Charsets.UTF_8
        }
    }
}
