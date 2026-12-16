package com.example.universalviewer.text

/**
 * Re-indents JSON and JSON5 without changing what the file says: number and literal text is copied exactly (no
 * 1.0 -> 1, no precision loss on big integers), strings keep their escapes and quotes, and comments survive.
 * It checks structure (matching brackets, closed strings and comments) but is not a full validator, so the viewer
 * says "formatted", never "valid".
 */
object JsonFormatter {

    class Result(val text: String, val ok: Boolean, val problem: String?, val json5Features: Set<String>)

    private const val MAX_DEPTH = 512

    fun format(source: String, indent: Int = 2): Result {
        val pad = " ".repeat(indent)
        val out = StringBuilder(source.length + source.length / 4)
        val features = LinkedHashSet<String>()
        val stack = ArrayList<Char>()
        var i = 0
        val n = source.length
        var lineStart = true            // output is at the start of a line (after newline + indentation pending)
        var needIndent = false
        var afterComma = false
        var lastSignificant = ' '

        fun newline() { out.append('\n'); needIndent = true }
        fun writeIndent() { if (needIndent) { repeat(stack.size) { out.append(pad) }; needIndent = false } }
        fun lineOf(pos: Int): Int { var l = 1; for (k in 0 until minOf(pos, n)) if (source[k] == '\n') l++; return l }
        fun fail(message: String, pos: Int) = Result(source, false, "$message (line ${lineOf(pos)})", features)

        if (source.startsWith("\uFEFF")) i = 1
        while (i < n) {
            val c = source[i]
            when {
                c.isWhitespace() -> {
                    // A blank line between top-level values is kept as a single newline.
                    i++
                }
                c == '"' || c == '\'' -> {
                    if (c == '\'') features.add("single-quoted strings")
                    var j = i + 1
                    while (j < n && source[j] != c) {
                        if (source[j] == '\\') j++
                        if (j < n && source[j] == '\n' && c == '"') return fail("A string is not closed", i)
                        j++
                    }
                    if (j >= n) return fail("A string is not closed", i)
                    if (lastSignificant == ',' && afterComma) afterComma = false
                    writeIndent(); out.append(source, i, j + 1)
                    i = j + 1; lastSignificant = '"'; lineStart = false
                }
                c == '/' && i + 1 < n && source[i + 1] == '/' -> {
                    features.add("comments")
                    var j = i
                    while (j < n && source[j] != '\n') j++
                    // line comment: stays on the current line when something precedes it, else on its own line
                    if (out.isNotEmpty() && out.last() != '\n' && !needIndent) out.append("  ") else writeIndent()
                    out.append(source, i, j).trimEndInPlace()
                    newline(); i = j
                }
                c == '/' && i + 1 < n && source[i + 1] == '*' -> {
                    features.add("comments")
                    val end = source.indexOf("*/", i + 2)
                    if (end < 0) return fail("A comment is not closed", i)
                    if (out.isNotEmpty() && out.last() != '\n' && !needIndent) out.append(' ') else writeIndent()
                    out.append(source, i, end + 2)
                    if (end + 2 < n && source[end + 2] == '\n') newline() else out.append(' ')
                    i = end + 2
                }
                c == '{' || c == '[' -> {
                    if (stack.size >= MAX_DEPTH) return fail("Nesting is deeper than $MAX_DEPTH levels", i)
                    writeIndent(); out.append(c)
                    // empty container stays on one line: skip whitespace/comments to see the closer
                    var j = i + 1
                    while (j < n && source[j].isWhitespace()) j++
                    val closer = if (c == '{') '}' else ']'
                    if (j < n && source[j] == closer) { out.append(closer); i = j + 1; lastSignificant = closer; continue }
                    stack.add(c); newline(); i++; lastSignificant = c; afterComma = false
                }
                c == '}' || c == ']' -> {
                    val want = if (c == '}') '{' else '['
                    if (stack.isEmpty() || stack.last() != want) return fail("Unexpected '$c'", i)
                    if (lastSignificant == ',') features.add("trailing commas")
                    stack.removeAt(stack.size - 1)
                    if (out.isNotEmpty() && out.last() != '\n') newline()
                    writeIndent(); out.append(c)
                    i++; lastSignificant = c
                    if (stack.isEmpty()) newline()
                }
                c == ',' -> {
                    if (stack.isEmpty()) return fail("Unexpected ','", i)
                    out.append(','); newline(); i++; lastSignificant = ','; afterComma = true
                }
                c == ':' -> { out.append(": "); i++; lastSignificant = ':' }
                else -> {
                    // number, true/false/null, or a bare identifier key (JSON5)
                    var j = i
                    while (j < n && !source[j].isWhitespace() && source[j] !in ",:[]{}\"'/") j++
                    if (j == i) return fail("Unexpected character '${c}'", i)
                    val token = source.substring(i, j)
                    writeIndent(); out.append(token)
                    if (j < n && source[j] == ':' && token.firstOrNull()?.let { it.isLetter() || it == '_' || it == '$' } == true &&
                        token != "true" && token != "false" && token != "null") features.add("unquoted keys")
                    if (token.startsWith("0x") || token.startsWith("0X") || token == "NaN" || token == "Infinity" ||
                        token == "-Infinity" || token.startsWith("+") || token.startsWith(".")) features.add("JSON5 numbers")
                    i = j; lastSignificant = 'v'; afterComma = false
                }
            }
        }
        if (stack.isNotEmpty()) return Result(source, false, "The file ends before ${stack.size} bracket(s) are closed", features)
        while (out.isNotEmpty() && (out.last() == '\n' || out.last() == ' ')) out.setLength(out.length - 1)
        return Result(out.toString(), true, null, features)
    }

    private fun StringBuilder.trimEndInPlace() {
        while (isNotEmpty() && (last() == ' ' || last() == '\r' || last() == '\t')) setLength(length - 1)
    }
}
