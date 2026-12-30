package com.personalserver.app

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

// Object model + tokenizer shared by the PDF outline reader and the page text/link extractor.

internal data class PName(val value: String)
internal data class PRef(val num: Int, val gen: Int)
internal class PString(val bytes: ByteArray)
internal class PKeyword(val word: String)
/** [objNum] and [objGen] are where the stream was found (needed to decrypt it); -1 when it did not come from an indirect object. */
internal class PStream(val dict: Map<String, Any?>, val dataStart: Long, val objNum: Int = -1, val objGen: Int = 0)
internal class PdfIncomplete : Exception()
internal class PdfSyntax(message: String) : Exception(message)

internal class PdfLexer(private val buf: ByteArray, var pos: Int = 0) {

    fun peekByte(): Int = if (pos < buf.size) buf[pos].toInt() and 0xFF else -1

    private fun ws(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32
    private fun delimiter(c: Int) = c == '('.code || c == ')'.code || c == '<'.code || c == '>'.code ||
        c == '['.code || c == ']'.code || c == '{'.code || c == '}'.code || c == '/'.code || c == '%'.code

    fun skipWs() {
        while (pos < buf.size) {
            val c = buf[pos].toInt() and 0xFF
            if (ws(c)) pos++
            else if (c == '%'.code) {
                while (pos < buf.size && buf[pos] != 10.toByte() && buf[pos] != 13.toByte()) pos++
            } else break
        }
    }

    fun startsWith(word: String): Boolean {
        if (pos + word.length > buf.size) return false
        for (i in word.indices) if (buf[pos + i] != word[i].code.toByte()) return false
        return true
    }

    fun readKeyword(): String {
        skipWs()
        if (pos >= buf.size) throw PdfIncomplete()
        val start = pos
        while (pos < buf.size) {
            val c = buf[pos].toInt() and 0xFF
            if (ws(c) || delimiter(c)) break
            pos++
        }
        if (pos == start) throw PdfSyntax("Expected keyword at $pos")
        return String(buf, start, pos - start, StandardCharsets.ISO_8859_1)
    }

    fun readLong(): Long {
        skipWs()
        if (pos >= buf.size) throw PdfIncomplete()
        val start = pos
        if (peekByte() == '+'.code || peekByte() == '-'.code) pos++
        while (pos < buf.size && buf[pos] in 48..57) pos++
        if (pos == start) throw PdfSyntax("Expected number at $pos")
        if (pos >= buf.size) throw PdfIncomplete()
        return String(buf, start, pos - start, StandardCharsets.ISO_8859_1).toLongOrNull() ?: throw PdfSyntax("Bad number")
    }

    fun parseValue(): Any? {
        skipWs()
        if (pos >= buf.size) throw PdfIncomplete()
        val c = buf[pos].toInt() and 0xFF
        return when {
            c == '<'.code -> if (pos + 1 < buf.size && buf[pos + 1] == '<'.code.toByte()) parseDict() else parseHexString()
            c == '['.code -> parseArray()
            c == '('.code -> parseLiteralString()
            c == '/'.code -> parseName()
            c == '+'.code || c == '-'.code || c == '.'.code || c in 48..57 -> parseNumberOrRef()
            c == ']'.code || c == '>'.code || c == ')'.code || c == '{'.code || c == '}'.code -> throw PdfSyntax("Unexpected delimiter at $pos")
            else -> when (val word = readKeyword()) {
                "true" -> true
                "false" -> false
                "null" -> null
                else -> PKeyword(word)
            }
        }
    }

    private fun parseNumberOrRef(): Any {
        val start = pos
        while (pos < buf.size) {
            val c = buf[pos].toInt() and 0xFF
            if (c in 48..57 || c == '+'.code || c == '-'.code || c == '.'.code) pos++ else break
        }
        val token = String(buf, start, pos - start, StandardCharsets.ISO_8859_1)
        if (token.contains('.')) return token.toDoubleOrNull() ?: 0.0
        val number = token.toLongOrNull() ?: return 0L
        if (number < 0 || number > Int.MAX_VALUE) return number
        val save = pos
        skipWs()
        if (pos < buf.size && buf[pos] in 48..57) {
            val gStart = pos
            while (pos < buf.size && buf[pos] in 48..57) pos++
            val generation = String(buf, gStart, pos - gStart, StandardCharsets.ISO_8859_1).toIntOrNull()
            skipWs()
            if (generation != null && pos < buf.size && buf[pos] == 'R'.code.toByte()) {
                val after = if (pos + 1 < buf.size) buf[pos + 1].toInt() and 0xFF else -1
                if (after == -1 || ws(after) || delimiter(after)) {
                    pos++
                    return PRef(number.toInt(), generation)
                }
            }
        }
        pos = save
        return number
    }

    private fun parseName(): PName {
        pos++ // '/'
        val out = StringBuilder()
        while (pos < buf.size) {
            val c = buf[pos].toInt() and 0xFF
            if (ws(c) || delimiter(c)) break
            if (c == '#'.code && pos + 2 < buf.size) {
                val hex = String(buf, pos + 1, 2, StandardCharsets.ISO_8859_1).toIntOrNull(16)
                if (hex != null) {
                    out.append(hex.toChar())
                    pos += 3
                    continue
                }
            }
            out.append(c.toChar())
            pos++
        }
        return PName(out.toString())
    }

    private fun parseLiteralString(): PString {
        pos++ // '('
        val out = ByteArrayOutputStream()
        var depth = 1
        while (true) {
            if (pos >= buf.size) throw PdfIncomplete()
            val c = buf[pos++].toInt() and 0xFF
            when (c) {
                '('.code -> { depth++; out.write(c) }
                ')'.code -> { depth--; if (depth == 0) return PString(out.toByteArray()); out.write(c) }
                '\\'.code -> {
                    if (pos >= buf.size) throw PdfIncomplete()
                    val e = buf[pos++].toInt() and 0xFF
                    when (e) {
                        'n'.code -> out.write(10)
                        'r'.code -> out.write(13)
                        't'.code -> out.write(9)
                        'b'.code -> out.write(8)
                        'f'.code -> out.write(12)
                        13 -> if (pos < buf.size && buf[pos] == 10.toByte()) pos++
                        10 -> Unit
                        in '0'.code..'7'.code -> {
                            var value = e - '0'.code
                            var digits = 1
                            while (digits < 3 && pos < buf.size && buf[pos] in '0'.code.toByte()..'7'.code.toByte()) {
                                value = value * 8 + (buf[pos++] - '0'.code.toByte())
                                digits++
                            }
                            out.write(value and 0xFF)
                        }
                        else -> out.write(e)
                    }
                }
                else -> out.write(c)
            }
        }
    }

    private fun parseHexString(): PString {
        pos++ // '<'
        val out = ByteArrayOutputStream()
        var high = -1
        while (true) {
            if (pos >= buf.size) throw PdfIncomplete()
            val c = buf[pos++].toInt() and 0xFF
            if (c == '>'.code) break
            val digit = Character.digit(c, 16)
            if (digit < 0) continue
            if (high < 0) high = digit else { out.write(high * 16 + digit); high = -1 }
        }
        if (high >= 0) out.write(high * 16)
        return PString(out.toByteArray())
    }

    private fun parseArray(): List<Any?> {
        pos++ // '['
        val list = ArrayList<Any?>()
        while (true) {
            skipWs()
            if (pos >= buf.size) throw PdfIncomplete()
            if (buf[pos] == ']'.code.toByte()) { pos++; return list }
            val item = parseValue()
            if (item is PKeyword) throw PdfSyntax("Keyword ${item.word} inside array")
            list.add(item)
        }
    }

    private fun parseDict(): Map<String, Any?> {
        pos += 2 // '<<'
        val map = LinkedHashMap<String, Any?>()
        while (true) {
            skipWs()
            if (pos >= buf.size) throw PdfIncomplete()
            if (buf[pos] == '>'.code.toByte()) {
                if (pos + 1 >= buf.size) throw PdfIncomplete()
                pos += 2
                return map
            }
            if (buf[pos] != '/'.code.toByte()) throw PdfSyntax("Expected name key at $pos")
            val key = parseName().value
            val value = parseValue()
            if (value is PKeyword) throw PdfSyntax("Keyword ${value.word} as dictionary value")
            map[key] = value
        }
    }
}

