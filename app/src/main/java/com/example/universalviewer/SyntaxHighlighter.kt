package com.example.universalviewer

import android.graphics.Color
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import com.example.universalviewer.text.CodeLexer
import com.example.universalviewer.text.Family
import com.example.universalviewer.text.Languages
import com.example.universalviewer.text.Tok
import java.util.Locale

object SyntaxHighlighter {

    private data class Palette(
        val keyword: Int,
        val string: Int,
        val comment: Int,
        val number: Int,
        val function: Int,
        val type: Int,
        val annotation: Int,
        val tag: Int
    )

    private val light = Palette(
        Color.rgb(125, 40, 160),
        Color.rgb(45, 120, 70),
        Color.rgb(105, 105, 105),
        Color.rgb(170, 85, 20),
        Color.rgb(0, 105, 92),
        Color.rgb(135, 75, 25),
        Color.rgb(180, 70, 30),
        Color.rgb(145, 50, 100)
    )

    // Soft pastel set tuned for a true-black background.
    private val dark = Palette(
        Color.rgb(201, 167, 255),
        Color.rgb(154, 230, 180),
        Color.rgb(118, 118, 118),
        Color.rgb(255, 199, 153),
        Color.rgb(134, 226, 208),
        Color.rgb(255, 213, 138),
        Color.rgb(255, 158, 128),
        Color.rgb(255, 143, 184)
    )

    private val commonKeywords = mapOf(
        "python" to setOf("and", "as", "assert", "async", "await", "break", "case", "class", "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in", "is", "lambda", "match", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield", "True", "False", "None"),
        "kotlin" to setOf("as", "break", "class", "const", "continue", "data", "do", "else", "false", "for", "fun", "if", "in", "interface", "is", "null", "object", "open", "override", "package", "private", "protected", "public", "return", "sealed", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while", "by", "constructor", "companion", "suspend", "inline", "noinline", "reified", "crossinline"),
        "java" to setOf("abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum", "extends", "false", "final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "null", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "true", "try", "void", "volatile", "while", "record", "sealed", "permits"),
        "c" to setOf("auto", "break", "case", "char", "const", "continue", "default", "do", "double", "else", "enum", "extern", "float", "for", "goto", "if", "inline", "int", "long", "register", "restrict", "return", "short", "signed", "sizeof", "static", "struct", "switch", "typedef", "union", "unsigned", "void", "volatile", "while", "nullptr", "true", "false"),
        "javascript" to setOf("as", "async", "await", "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else", "export", "extends", "false", "finally", "for", "from", "function", "get", "if", "import", "in", "instanceof", "let", "new", "null", "of", "return", "set", "static", "super", "switch", "this", "throw", "true", "try", "typeof", "undefined", "var", "void", "while", "with", "yield"),
        "rust" to setOf("as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum", "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod", "move", "mut", "pub", "ref", "return", "self", "Self", "static", "struct", "super", "trait", "true", "type", "unsafe", "use", "where", "while", "dyn", "async"),
        "go" to setOf("break", "default", "func", "interface", "select", "case", "defer", "go", "map", "struct", "chan", "else", "goto", "package", "switch", "const", "fallthrough", "if", "range", "type", "continue", "for", "import", "return", "var", "true", "false", "nil"),
        "swift" to setOf("associatedtype", "class", "deinit", "enum", "extension", "fileprivate", "func", "import", "init", "inout", "internal", "let", "open", "operator", "private", "protocol", "public", "static", "struct", "subscript", "typealias", "var", "break", "case", "continue", "default", "defer", "do", "else", "fallthrough", "for", "guard", "if", "in", "repeat", "return", "switch", "where", "while", "as", "Any", "catch", "false", "is", "nil", "rethrows", "super", "self", "throw", "throws", "true", "try"),
        "sql" to setOf("select", "from", "where", "insert", "into", "values", "update", "delete", "create", "alter", "drop", "table", "database", "index", "join", "left", "right", "inner", "outer", "on", "group", "by", "order", "having", "limit", "offset", "union", "all", "distinct", "as", "and", "or", "not", "null", "is", "like", "between", "case", "when", "then", "else", "end", "primary", "key", "foreign", "references"),
        "php" to setOf("abstract", "and", "array", "as", "break", "callable", "case", "catch", "class", "clone", "const", "continue", "declare", "default", "die", "do", "echo", "else", "elseif", "empty", "enddeclare", "endfor", "endforeach", "endif", "endswitch", "endwhile", "eval", "exit", "extends", "final", "finally", "fn", "for", "foreach", "function", "global", "if", "implements", "include", "include_once", "instanceof", "insteadof", "interface", "isset", "list", "match", "namespace", "new", "or", "print", "private", "protected", "public", "readonly", "require", "require_once", "return", "static", "switch", "throw", "trait", "try", "unset", "use", "var", "while", "xor", "yield", "true", "false", "null"),
        "ruby" to setOf("alias", "and", "begin", "break", "case", "class", "def", "defined?", "do", "else", "elsif", "end", "ensure", "false", "for", "if", "in", "module", "next", "nil", "not", "or", "redo", "rescue", "retry", "return", "self", "super", "then", "true", "undef", "unless", "until", "when", "while", "yield"),
        "lua" to setOf("and", "break", "do", "else", "elseif", "end", "false", "for", "function", "goto", "if", "in", "local", "nil", "not", "or", "repeat", "return", "then", "true", "until", "while"),
        "dart" to setOf("abstract", "as", "assert", "async", "await", "break", "case", "catch", "class", "const", "continue", "covariant", "default", "deferred", "do", "dynamic", "else", "enum", "export", "extends", "extension", "external", "factory", "false", "final", "finally", "for", "Function", "get", "hide", "if", "implements", "import", "in", "interface", "is", "late", "library", "mixin", "new", "null", "on", "operator", "part", "required", "rethrow", "return", "set", "show", "show", "static", "super", "switch", "sync", "this", "throw", "true", "try", "typedef", "var", "void", "while", "with", "yield"),
        "shell" to setOf("if", "then", "else", "elif", "fi", "for", "in", "do", "done", "case", "esac", "while", "function", "select", "until", "time", "true", "false")
    )

    fun languageFor(extension: String): String {
        return when (extension.lowercase(Locale.ROOT)) {
            "py", "pyw", "pyi" -> "python"
            "kt", "kts" -> "kotlin"
            "java" -> "java"
            "c", "h", "cc", "hh", "cpp", "hpp", "cxx", "hxx" -> "c"
            "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue", "svelte" -> "javascript"
            "rs" -> "rust"
            "go" -> "go"
            "swift" -> "swift"
            "sql" -> "sql"
            "php" -> "php"
            "rb", "rake" -> "ruby"
            "lua" -> "lua"
            "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd" -> "shell"
            "html", "htm", "xhtml" -> "html"
            "xml", "xsd", "xsl", "xslt", "svg" -> "xml"
            "css", "scss", "sass", "less" -> "css"
            "json", "json5", "geojson", "map" -> "json"
            "yaml", "yml" -> "yaml"
            "tex", "ltx", "sty", "cls", "bib", "dtx" -> "latex"
            "dart" -> "dart"
            else -> "plain"
        }
    }

    /**
     * Colours [source]. Languages the line lexer knows ([Languages]) are lexed line by line with carried state, so
     * multi-line comments and strings colour correctly; anything else falls back to the older pattern-based colouring.
     */
    fun highlight(source: String, extension: String, darkTheme: Boolean, fileName: String = ""): SpannableString {
        val result = SpannableString(source)
        if (source.length > 300_000) return result

        val palette = if (darkTheme) dark else light
        val spec = Languages.forFile(fileName.ifEmpty { "x.$extension" }, extension.lowercase(Locale.ROOT))
        if (spec != null) {
            if (spec.family != Family.PLAIN) lexInto(result, source, spec, palette, darkTheme)
            return result
        }
        val language = languageFor(extension)
        val occupied = BooleanArray(source.length)

        fun applyRegex(regex: Regex, color: Int, markOccupied: Boolean = true) {
            for (match in regex.findAll(source)) {
                val start = match.range.first
                val end = match.range.last + 1
                if (start < 0 || end > source.length) continue
                var overlaps = false
                for (i in start until end) {
                    if (occupied[i]) { overlaps = true; break }
                }
                if (overlaps) continue
                result.setSpan(ForegroundColorSpan(color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (markOccupied) for (i in start until end) occupied[i] = true
            }
        }

        when (language) {
            "html", "xml" -> {
                applyRegex(Regex("<!--(?s:.*?)-->"), palette.comment)
                applyRegex(Regex("\"(?:\\.|[^\"])*\"|'(?:\\.|[^'])*'"), palette.string)
                applyRegex(Regex("</?[A-Za-z][^>]*>"), palette.tag, markOccupied = false)
                applyRegex(Regex("@[A-Za-z_][A-Za-z0-9_.-]*"), palette.annotation)
            }
            "css" -> {
                applyRegex(Regex("/\\*(?s:.*?)\\*/"), palette.comment)
                applyRegex(Regex("\"(?:\\.|[^\"])*\"|'(?:\\.|[^'])*'"), palette.string)
                applyRegex(Regex("#[0-9A-Fa-f]{3,8}"), palette.number)
                applyRegex(Regex("\\b[0-9]+(?:\\.[0-9]+)?(?:px|em|rem|vh|vw|%|s|ms)?\\b"), palette.number)
            }
            "shell" -> applyRegex(Regex("(^|\\s)#.*$", RegexOption.MULTILINE), palette.comment)
            "sql" -> applyRegex(Regex("(--|#).*?$", RegexOption.MULTILINE), palette.comment)
            else -> {
                when (language) {
                    "python", "yaml" -> applyRegex(Regex("(^|\\s)#.*$", RegexOption.MULTILINE), palette.comment)
                    "latex" -> applyRegex(Regex("%.*$", RegexOption.MULTILINE), palette.comment)
                    "plain" -> {}
                    else -> applyRegex(Regex("//.*$", RegexOption.MULTILINE), palette.comment)
                }
                applyRegex(Regex("/\\*(?s:.*?)\\*/"), palette.comment)
            }
        }

        applyRegex(Regex("\"\"\"(?s:.*?)\"\"\"|'\'\'(?s:.*?)'\'\'"), palette.string)
        applyRegex(Regex("\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|`(?:\\\\.|[^`\\\\])*`"), palette.string)
        applyRegex(Regex("\\b(?:0x[0-9A-Fa-f]+|0b[01]+|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)\\b"), palette.number)
        applyRegex(Regex("@[A-Za-z_][A-Za-z0-9_]*"), palette.annotation)

        val keywords = commonKeywords[language] ?: emptySet()
        if (keywords.isNotEmpty()) {
            val keywordRegex = Regex("\\b(?:" + keywords.joinToString("|") { Regex.escape(it) } + ")\\b")
            applyRegex(keywordRegex, palette.keyword)
        }

        if (language in setOf("python", "kotlin", "java", "c", "javascript", "rust", "go", "swift", "dart", "ruby", "lua", "php")) {
            applyRegex(Regex("\\b[A-Za-z_][A-Za-z0-9_]*(?=\\s*\\()"), palette.function, markOccupied = false)
        }

        return result
    }

    private fun lexInto(result: SpannableString, source: String, spec: com.example.universalviewer.text.LanguageSpec,
                        palette: Palette, darkTheme: Boolean) {
        val red = if (darkTheme) Color.rgb(255, 128, 128) else Color.rgb(190, 40, 40)
        val amber = if (darkTheme) Color.rgb(255, 213, 138) else Color.rgb(150, 100, 0)
        val green = palette.string
        val lexer = CodeLexer(spec)
        var state = 0
        var lineStart = 0
        val n = source.length
        while (lineStart <= n) {
            var lineEnd = source.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = n
            val line = source.substring(lineStart, lineEnd)
            val base = lineStart
            state = lexer.lexLine(line, state) { start, end, kind ->
                val a = base + start
                val b = base + end
                if (a >= 0 && b <= n && a < b) {
                    val color = when (kind) {
                        Tok.KEYWORD, Tok.HEADING -> palette.keyword
                        Tok.TYPE, Tok.PROPERTY -> palette.type
                        Tok.STRING -> palette.string
                        Tok.COMMENT -> palette.comment
                        Tok.NUMBER, Tok.CONSTANT -> palette.number
                        Tok.FUNCTION, Tok.INFO -> palette.function
                        Tok.ANNOTATION -> palette.annotation
                        Tok.TAG -> palette.tag
                        Tok.ERROR, Tok.REMOVED -> red
                        Tok.WARN -> amber
                        Tok.ADDED -> green
                        else -> 0
                    }
                    if (color != 0) result.setSpan(ForegroundColorSpan(color), a, b, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (kind == Tok.HEADING) result.setSpan(StyleSpan(android.graphics.Typeface.BOLD), a, b, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (kind == Tok.EMPHASIS) result.setSpan(StyleSpan(android.graphics.Typeface.ITALIC), a, b, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (lineEnd >= n) break
            lineStart = lineEnd + 1
        }
    }

    fun numbered(source: SpannableString): SpannableString {
        val output = SpannableStringBuilderCompat()
        val raw = source.toString()
        val lines = raw.split("\n", limit = -1)
        val width = lines.size.toString().length
        var rawOffset = 0
        for (index in lines.indices) {
            val number = (index + 1).toString().padStart(width, ' ')
            val numberStart = output.length
            output.append(number)
            output.append("  ")
            output.setSpan(
                ForegroundColorSpan(Color.rgb(125, 125, 125)),
                numberStart,
                output.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val lineStart = rawOffset
            val lineEnd = rawOffset + lines[index].length
            if (lineEnd > lineStart) {
                output.append(source.subSequence(lineStart, lineEnd))
            }
            rawOffset = lineEnd + 1
            if (index < lines.lastIndex) output.append("\n")
        }
        return output.toSpannable()
    }

    private class SpannableStringBuilderCompat {
        private val builder = android.text.SpannableStringBuilder()
        val length get() = builder.length
        fun append(value: CharSequence): SpannableStringBuilderCompat { builder.append(value); return this }
        fun setSpan(what: Any, start: Int, end: Int, flags: Int) = builder.setSpan(what, start, end, flags)
        fun toSpannable() = SpannableString(builder)
    }
}
