package com.personalserver.app.drive

/** A small strict JSON reader and writer (the Drive replies are plain JSON), so the client can be tested on a plain JVM without Android's org.json. */
object Json {
    class JsonException(message: String) : Exception(message)

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skip()
        val v = p.value(0)
        p.skip()
        if (!p.end()) throw JsonException("Unexpected text after the value")
        return v
    }

    @Suppress("UNCHECKED_CAST") fun obj(text: String): Map<String, Any?> = parse(text) as? Map<String, Any?> ?: throw JsonException("Object expected")

    fun write(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(v)
            is Number -> sb.append(v.toString())
            is String -> quote(sb, v)
            is Map<*, *> -> { sb.append('{'); var first = true; for ((k, x) in v) { if (!first) sb.append(','); first = false; quote(sb, k.toString()); sb.append(':'); write(sb, x) }; sb.append('}') }
            is Iterable<*> -> { sb.append('['); var first = true; for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }; sb.append(']') }
            else -> quote(sb, v.toString())
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var i = 0
        fun end() = i >= s.length
        fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(depth: Int): Any? {
            if (depth > 64) throw JsonException("Too deeply nested")
            skip()
            if (end()) throw JsonException("Unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw JsonException("Unexpected '$c' at $i")
            }
        }
        fun lit(word: String, v: Any?): Any? { if (!s.startsWith(word, i)) throw JsonException("Bad literal at $i"); i += word.length; return v }
        fun obj(depth: Int): Map<String, Any?> {
            i++; val m = LinkedHashMap<String, Any?>(); skip()
            if (peek() == '}') { i++; return m }
            while (true) {
                skip(); if (peek() != '"') throw JsonException("Key expected at $i")
                val k = str(); skip(); if (peek() != ':') throw JsonException("':' expected at $i"); i++
                m[k] = value(depth + 1); skip()
                when (peek()) { ',' -> i++; '}' -> { i++; return m }; else -> throw JsonException("',' or '}' expected at $i") }
            }
        }
        fun arr(depth: Int): List<Any?> {
            i++; val l = ArrayList<Any?>(); skip()
            if (peek() == ']') { i++; return l }
            while (true) {
                l += value(depth + 1); skip()
                when (peek()) { ',' -> i++; ']' -> { i++; return l }; else -> throw JsonException("',' or ']' expected at $i") }
            }
        }
        fun peek(): Char = if (i < s.length) s[i] else throw JsonException("Unexpected end")
        fun str(): String {
            i++; val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw JsonException("Unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw JsonException("Bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> { if (i + 4 > s.length) throw JsonException("Bad escape"); sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: throw JsonException("Bad escape")); i += 4 }
                            else -> throw JsonException("Bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun num(): Any {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw JsonException("Bad number '$t'")
        }
    }
}

@Suppress("UNCHECKED_CAST") fun Map<String, Any?>.map(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>
@Suppress("UNCHECKED_CAST") fun Map<String, Any?>.list(key: String): List<Map<String, Any?>> = (this[key] as? List<Any?>)?.filterIsInstance<Map<String, Any?>>() ?: emptyList()
fun Map<String, Any?>.str(key: String): String? = this[key] as? String
fun Map<String, Any?>.long(key: String): Long? = when (val v = this[key]) { is Long -> v; is Number -> v.toLong(); is String -> v.toLongOrNull(); else -> null }
fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
