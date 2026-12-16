package com.example.universalviewer

/** RFC-4180-style CSV/TSV parsing and light heuristics. Android-free. */
object CsvParser {

    const val MAX_ROWS = 200_000

    /** Comma, semicolon, tab or pipe: whichever is most consistent across the first lines. `.tsv` is always tab. */
    fun detectDelimiter(sample: String, extension: String): Char {
        if (extension == "tsv") return '\t'
        val lines = sample.lineSequence().filter { it.isNotBlank() }.take(20).toList()
        if (lines.isEmpty()) return ','
        var best = ','
        var bestScore = -1
        for (candidate in charArrayOf(',', ';', '\t', '|')) {
            val counts = lines.map { line -> countOutsideQuotes(line, candidate) }
            val first = counts.first()
            if (first == 0) continue
            val consistent = counts.count { it == first }
            val score = consistent * 100 + first
            if (score > bestScore) { bestScore = score; best = candidate }
        }
        return best
    }

    private fun countOutsideQuotes(line: String, delimiter: Char): Int {
        var quoted = false
        var count = 0
        for (c in line) {
            if (c == '"') quoted = !quoted else if (!quoted && c == delimiter) count++
        }
        return count
    }

    /** Rows of cells. Quoted fields may contain delimiters, doubled quotes and line breaks. Blank lines are skipped. */
    fun parse(source: String, delimiter: Char = ',', maxRows: Int = MAX_ROWS): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        val n = source.length
        fun endCell() { row.add(cell.toString()); cell.setLength(0) }
        fun endRow() {
            endCell()
            if (row.size > 1 || row[0].isNotEmpty()) rows.add(row)
            row = ArrayList()
        }
        // Skip a UTF-8 BOM that survived decoding.
        if (n > 0 && source[0] == '\uFEFF') i = 1
        while (i < n && rows.size < maxRows) {
            val c = source[i]
            when {
                quoted -> {
                    if (c == '"') {
                        if (i + 1 < n && source[i + 1] == '"') { cell.append('"'); i++ } else quoted = false
                    } else cell.append(c)
                }
                c == '"' && cell.isEmpty() -> quoted = true
                c == delimiter -> endCell()
                c == '\n' || c == '\r' -> {
                    if (c == '\r' && i + 1 < n && source[i + 1] == '\n') i++
                    endRow()
                }
                else -> cell.append(c)
            }
            i++
        }
        if (rows.size < maxRows && (cell.isNotEmpty() || row.isNotEmpty())) endRow()
        return rows
    }

    /** Rows whose cell count differs from the first row (a hint that the delimiter or quoting is not what was guessed). */
    fun raggedRows(rows: List<List<String>>): Int {
        if (rows.size < 2) return 0
        val width = rows[0].size
        var n = 0
        for (r in rows) if (r.size != width) n++
        return n
    }

    private fun isNumeric(value: String): Boolean = value.trim().toDoubleOrNull() != null

    /** Treat row 0 as a header only when every cell is a non-empty label and some later cell in the data is numeric. */
    fun looksLikeHeader(rows: List<List<String>>): Boolean {
        if (rows.size < 2) return false
        val first = rows[0]
        if (first.any { it.isBlank() || isNumeric(it) }) return false
        if (first.toSet().size != first.size) return false
        val next = rows[1]
        return next.any { isNumeric(it) } || next.size == first.size && next != first
    }
}
