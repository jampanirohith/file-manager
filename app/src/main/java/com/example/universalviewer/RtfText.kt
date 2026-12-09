package com.example.universalviewer

/** Plain-text extraction from RTF. Android-free. Layout, fonts, images and tables' structure are dropped. */
object RtfText {

    private val skippedDestinations = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object", "header", "footer", "headerl", "headerr",
        "footerl", "footerr", "footnote", "themedata", "colorschememapping", "datastore", "latentstyles", "listtable",
        "listoverridetable", "generator", "xmlnstbl", "rsidtbl", "fldinst", "private", "revtbl", "mmathPr"
    )

    fun looksLikeRtf(head: ByteArray): Boolean =
        head.size >= 5 && head[0] == '{'.code.toByte() && head[1] == '\\'.code.toByte() &&
            head[2] == 'r'.code.toByte() && head[3] == 't'.code.toByte() && head[4] == 'f'.code.toByte()

    fun extract(rtf: String): String {
        val out = StringBuilder()
        // Per group: are we skipping it, and how many characters follow a \uN that must be dropped.
        val skipStack = ArrayList<Boolean>()
        var skipping = false
        var ucSkip = 1
        var pendingSkip = 0
        var i = 0
        val n = rtf.length

        fun emit(text: String) {
            if (!skipping) out.append(text)
        }

        while (i < n) {
            val c = rtf[i]
            when (c) {
                '{' -> { skipStack.add(skipping); i++ }
                '}' -> {
                    if (skipStack.isNotEmpty()) skipping = skipStack.removeAt(skipStack.size - 1)
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= n) break
                    val d = rtf[i]
                    when {
                        d == '\\' || d == '{' || d == '}' -> { if (pendingSkip > 0) pendingSkip-- else emit(d.toString()); i++ }
                        d == '\'' -> {
                            val hex = if (i + 2 < n) rtf.substring(i + 1, i + 3) else ""
                            val v = hex.toIntOrNull(16)
                            if (v != null) {
                                if (pendingSkip > 0) pendingSkip-- else emit(String(byteArrayOf(v.toByte()), charset("windows-1252")))
                                i += 3
                            } else i++
                        }
                        d == '*' -> { skipping = true; i++ } // optional destination: ignore the whole group
                        d == '~' -> { emit(" "); i++ }
                        d == '-' || d == '_' -> { emit(if (d == '_') "‑" else ""); i++ }
                        d == '\n' || d == '\r' -> { emit("\n"); i++ }
                        d.isLetter() -> {
                            val start = i
                            while (i < n && rtf[i].isLetter()) i++
                            val word = rtf.substring(start, i)
                            var sign = 1
                            if (i < n && rtf[i] == '-') { sign = -1; i++ }
                            val numStart = i
                            while (i < n && rtf[i].isDigit()) i++
                            val number = if (i > numStart) rtf.substring(numStart, i).toIntOrNull()?.times(sign) else null
                            if (i < n && rtf[i] == ' ') i++ // a single delimiter space belongs to the control word
                            when {
                                word in skippedDestinations -> skipping = true
                                word == "par" || word == "line" || word == "sect" || word == "page" -> emit("\n")
                                word == "tab" -> emit("\t")
                                word == "emdash" -> emit("—")
                                word == "endash" -> emit("–")
                                word == "bullet" -> emit("•")
                                word == "lquote" -> emit("‘")
                                word == "rquote" -> emit("’")
                                word == "ldblquote" -> emit("“")
                                word == "rdblquote" -> emit("”")
                                word == "cell" -> emit("\t")
                                word == "row" -> emit("\n")
                                word == "uc" -> ucSkip = (number ?: 1).coerceIn(0, 8)
                                word == "u" && number != null -> {
                                    val cp = if (number < 0) number + 65536 else number
                                    if (pendingSkip > 0) pendingSkip-- else emit(String(Character.toChars(cp.coerceIn(0, 0xFFFF))))
                                    pendingSkip = ucSkip
                                }
                            }
                        }
                        else -> i++
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (pendingSkip > 0) pendingSkip-- else emit(c.toString())
                    i++
                }
            }
        }
        return out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
