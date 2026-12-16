package com.example.universalviewer

/**
 * Text-only extraction from DOCX, XLSX, PPTX and OpenDocument (ODT/ODS/ODP) packages. Android-free.
 *
 * This is a reader, not a renderer: paragraphs, headings, simple lists, tables, slide text and spreadsheet cell
 * values come out; layout, fonts, images, charts, comments, footnotes and formulas (only their cached values) do not.
 */
object OfficeText {

    sealed class Block {
        /** [heading] 0 = body text, 1..6 = heading level. */
        data class Para(val text: String, val heading: Int = 0, val bullet: Boolean = false) : Block()
        data class Table(val rows: List<List<String>>) : Block()
    }

    class Sheet(val name: String, val rows: List<List<String>>)

    sealed class Result {
        class Text(val blocks: List<Block>) : Result()
        class Spreadsheet(val sheets: List<Sheet>) : Result()
        class Failed(val reason: String) : Result()
    }

    const val MAX_SHEET_ROWS = 100_000
    const val MAX_SHEET_COLUMNS = 500
    const val MAX_PART_BYTES = 32 * 1024 * 1024

    /** Every variant of a format reads like its base format: ".dotm" like ".docx", ".potx" like ".pptx", ".xltx" like ".xlsx". */
    private fun readerKey(extension: String): String = when (com.example.universalviewer.office.OfficeFormats.familyOf(extension)) {
        com.example.universalviewer.office.OfficeFormats.Family.WORD -> "docx"
        com.example.universalviewer.office.OfficeFormats.Family.SHEET -> "xlsx"
        com.example.universalviewer.office.OfficeFormats.Family.SLIDES -> "pptx"
        com.example.universalviewer.office.OfficeFormats.Family.ODT -> "odt"
        com.example.universalviewer.office.OfficeFormats.Family.ODS -> "ods"
        com.example.universalviewer.office.OfficeFormats.Family.ODP -> "odp"
        else -> extension
    }

    /** Which package entries [parse] needs for [extension]; lets the caller read only those from the ZIP. */
    fun wanted(extension: String, entryName: String): Boolean {
        val n = entryName.replace('\\', '/')
        return when (readerKey(extension)) {
            "docx" -> n == "word/document.xml"
            "pptx" -> n.startsWith("ppt/slides/slide") && n.endsWith(".xml")
            "xlsx" -> n == "xl/workbook.xml" || n == "xl/_rels/workbook.xml.rels" ||
                n == "xl/sharedStrings.xml" || (n.startsWith("xl/worksheets/") && n.endsWith(".xml"))
            "odt", "ods", "odp" -> n == "content.xml"
            else -> false
        }
    }

    fun isSupported(extension: String) = readerKey(extension) in setOf("docx", "pptx", "xlsx", "odt", "ods", "odp")

    /** True when [result] holds at least one visible character, i.e. a text view would show something. */
    fun hasContent(result: Result?): Boolean = when (result) {
        is Result.Text -> result.blocks.any { b ->
            when (b) {
                is Block.Para -> b.text.isNotBlank()
                is Block.Table -> b.rows.any { row -> row.any { it.isNotBlank() } }
            }
        }
        is Result.Spreadsheet -> result.sheets.any { sheet -> sheet.rows.any { row -> row.any { it.isNotBlank() } } }
        else -> false
    }

    /** What reading a package for its text produced, and why it may have produced nothing. */
    class Extraction(val result: Result?, val notAZip: Boolean, val tooLarge: Boolean)

    /**
     * Reads only the parts [parse] needs from [archive] (each under [MAX_PART_BYTES], all together under [maxTotalBytes]) and
     * parses them. Shared by the text-only reader and by the layout viewer's "is a text view possible?" check, so both always agree.
     */
    fun extract(archive: com.example.universalviewer.zip.ZipArchive, extension: String, maxTotalBytes: Long = 128L * 1024 * 1024): Extraction {
        val parts = LinkedHashMap<String, String>()
        var total = 0L
        var notAZip = false
        var tooLarge = false
        for (entry in archive.entries) {
            val name = ArchivePolicy.safeRelativePath(entry.name)
            if (name == null || entry.isDirectory || !wanted(extension, name)) continue
            if (entry.encrypted) { notAZip = true; continue }
            val bytes = try {
                archive.readBytes(entry, MAX_PART_BYTES.toLong())
            } catch (e: com.example.universalviewer.zip.ZipLimitException) { tooLarge = true; break }
            total += bytes.size
            if (total > maxTotalBytes) { tooLarge = true; break }
            parts[name] = String(bytes, Charsets.UTF_8)
        }
        if (tooLarge || parts.isEmpty()) return Extraction(null, notAZip, tooLarge)
        return Extraction(parse(extension, parts), notAZip, false)
    }

    /** [parts] maps entry names (as in the package) to their decoded XML text. */
    fun parse(extension: String, parts: Map<String, String>): Result {
        return try {
        when (readerKey(extension)) {
            "docx" -> {
                val xml = parts["word/document.xml"] ?: return Result.Failed("word/document.xml is missing")
                Result.Text(parseDocx(xml))
            }
            "pptx" -> {
                val slides = parts.keys.filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
                    .sortedWith { a, b -> NaturalSort.compare(a, b) }
                if (slides.isEmpty()) return Result.Failed("The presentation has no slides")
                val blocks = ArrayList<Block>()
                slides.forEachIndexed { i, name ->
                    blocks.add(Block.Para("Slide ${i + 1}", heading = 2))
                    blocks.addAll(parsePptxSlide(parts.getValue(name)))
                }
                Result.Text(blocks)
            }
            "xlsx" -> {
                val sheets = parseXlsx(parts)
                if (sheets.isEmpty()) Result.Failed("The workbook has no readable sheets") else Result.Spreadsheet(sheets)
            }
            "ods" -> {
                val xml = parts["content.xml"] ?: return Result.Failed("content.xml is missing")
                val sheets = parseOdfSheets(xml)
                if (sheets.isEmpty()) Result.Failed("The spreadsheet has no readable sheets") else Result.Spreadsheet(sheets)
            }
            "odt", "odp" -> {
                val xml = parts["content.xml"] ?: return Result.Failed("content.xml is missing")
                Result.Text(parseOdfText(xml))
            }
            else -> Result.Failed("Unsupported format")
        }
        } catch (e: Exception) {
            Result.Failed("The document structure could not be read (${e.javaClass.simpleName})")
        }
    }

    // ---- DOCX ---------------------------------------------------------------------------------------------

    fun parseDocx(xml: String): List<Block> {
        val blocks = ArrayList<Block>()
        val text = StringBuilder()
        var heading = 0
        var bullet = false
        var inText = false
        var tableDepth = 0
        var rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        var cell = ArrayList<String>()

        fun endParagraph() {
            val value = text.toString().trim('\n', ' ', '\t')
            text.setLength(0)
            val level = heading
            val isBullet = bullet
            heading = 0
            bullet = false
            if (value.isEmpty()) return
            if (tableDepth > 0) cell.add(value) else blocks.add(Block.Para(value, level, isBullet))
        }

        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "w:p" -> { text.setLength(0); heading = 0; bullet = false }
                    "w:pStyle" -> heading = headingLevel(t.attrs["w:val"].orEmpty())
                    "w:numPr" -> bullet = true
                    "w:t" -> inText = true
                    "w:tab" -> text.append('\t')
                    "w:br", "w:cr" -> text.append('\n')
                    "w:noBreakHyphen" -> text.append('-')
                    "w:tbl" -> {
                        if (tableDepth == 0) rows = ArrayList()
                        tableDepth++
                    }
                    "w:tr" -> if (tableDepth == 1) row = ArrayList()
                    "w:tc" -> if (tableDepth == 1) cell = ArrayList()
                }
                is MiniXml.Token.End -> when (t.name) {
                    "w:t" -> inText = false
                    "w:p" -> endParagraph()
                    "w:tc" -> if (tableDepth == 1) row.add(cell.joinToString(" ").trim())
                    "w:tr" -> if (tableDepth == 1) rows.add(row)
                    "w:tbl" -> {
                        tableDepth--
                        if (tableDepth == 0 && rows.isNotEmpty()) blocks.add(Block.Table(rows))
                    }
                }
                is MiniXml.Token.Text -> if (inText) text.append(t.text)
            }
        }
        return blocks
    }

    private fun headingLevel(styleId: String): Int {
        val lower = styleId.lowercase()
        if (lower == "title") return 1
        if (lower == "subtitle") return 2
        val m = Regex("^heading\\s*(\\d)").find(lower) ?: return 0
        return m.groupValues[1].toInt().coerceIn(1, 6)
    }

    // ---- PPTX ---------------------------------------------------------------------------------------------

    fun parsePptxSlide(xml: String): List<Block> {
        val blocks = ArrayList<Block>()
        val text = StringBuilder()
        var inText = false
        var inTitleShape = false
        var titleOfShape = false

        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "p:sp" -> inTitleShape = false
                    "p:ph" -> {
                        val type = t.attrs["type"]
                        if (type == "title" || type == "ctrTitle") inTitleShape = true
                    }
                    "a:p" -> { text.setLength(0); titleOfShape = inTitleShape }
                    "a:t" -> inText = true
                    "a:br" -> text.append('\n')
                    "a:tab" -> text.append('\t')
                }
                is MiniXml.Token.End -> when (t.name) {
                    "a:t" -> inText = false
                    "a:p" -> {
                        val value = text.toString().trim()
                        text.setLength(0)
                        if (value.isNotEmpty()) blocks.add(Block.Para(value, if (titleOfShape) 3 else 0))
                    }
                    "p:sp" -> inTitleShape = false
                }
                is MiniXml.Token.Text -> if (inText) text.append(t.text)
            }
        }
        return blocks
    }

    // ---- XLSX ---------------------------------------------------------------------------------------------

    fun parseXlsx(parts: Map<String, String>): List<Sheet> {
        val shared = parts["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val ordered = ArrayList<Pair<String, String>>() // display name to part path

        val workbook = parts["xl/workbook.xml"]
        if (workbook != null) {
            val targets = HashMap<String, String>()
            parts["xl/_rels/workbook.xml.rels"]?.let { rels ->
                MiniXml.parse(rels) { t ->
                    if (t is MiniXml.Token.Start && t.name == "Relationship") {
                        val id = t.attrs["Id"]
                        val target = t.attrs["Target"]
                        if (id != null && target != null) targets[id] = resolveXlTarget(target)
                    }
                }
            }
            MiniXml.parse(workbook) { t ->
                if (t is MiniXml.Token.Start && t.name == "sheet") {
                    val name = t.attrs["name"] ?: "Sheet"
                    val path = targets[t.attrs["r:id"].orEmpty()]
                    if (path != null && parts.containsKey(path)) ordered.add(name to path)
                }
            }
        }
        if (ordered.isEmpty()) {
            parts.keys.filter { it.startsWith("xl/worksheets/") && it.endsWith(".xml") }
                .sortedWith { a, b -> NaturalSort.compare(a, b) }
                .forEachIndexed { i, path -> ordered.add("Sheet ${i + 1}" to path) }
        }
        return ordered.map { (name, path) -> Sheet(name, parseXlsxSheet(parts.getValue(path), shared)) }
    }

    private fun resolveXlTarget(target: String): String =
        if (target.startsWith("/")) target.removePrefix("/") else "xl/" + target.removePrefix("./")

    fun parseSharedStrings(xml: String): List<String> {
        val result = ArrayList<String>()
        val text = StringBuilder()
        var inSi = false
        var inT = false
        var phonetic = 0
        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "si" -> { inSi = true; text.setLength(0) }
                    "rPh" -> phonetic++
                    "t" -> if (inSi && phonetic == 0) inT = true
                }
                is MiniXml.Token.End -> when (t.name) {
                    "t" -> inT = false
                    "rPh" -> phonetic--
                    "si" -> { result.add(text.toString()); inSi = false }
                }
                is MiniXml.Token.Text -> if (inT) text.append(t.text)
            }
        }
        return result
    }

    /** `AB12` -> column index 27 (0-based), or -1. */
    fun columnIndex(reference: String): Int {
        var col = 0
        var seen = false
        for (c in reference) {
            if (c in 'A'..'Z') { col = col * 26 + (c - 'A' + 1); seen = true }
            else if (c in 'a'..'z') { col = col * 26 + (c - 'a' + 1); seen = true }
            else break
        }
        return if (seen) col - 1 else -1
    }

    fun parseXlsxSheet(xml: String, shared: List<String>): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var currentRow = ArrayList<String>()
        var rowIndex = -1
        var nextRow = 0
        var nextCol = 0
        var cellType = ""
        var cellCol = 0
        val value = StringBuilder()
        val inline = StringBuilder()
        var inV = false
        var inInlineT = false
        var inCell = false

        fun setCell(col: Int, text: String) {
            if (col < 0 || col >= OfficeText.MAX_SHEET_COLUMNS) return
            while (currentRow.size <= col) currentRow.add("")
            currentRow[col] = text
        }

        fun finishRow() {
            if (rowIndex < 0) return
            while (rows.size < rowIndex && rows.size < MAX_SHEET_ROWS) rows.add(emptyList())
            if (rows.size < MAX_SHEET_ROWS) {
                var last = currentRow.size
                while (last > 0 && currentRow[last - 1].isEmpty()) last--
                rows.add(currentRow.subList(0, last).toList())
            }
            rowIndex = -1
        }

        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "row" -> {
                        finishRow()
                        currentRow = ArrayList()
                        rowIndex = (t.attrs["r"]?.toIntOrNull()?.minus(1)) ?: nextRow
                        nextRow = rowIndex + 1
                        nextCol = 0
                    }
                    "c" -> {
                        inCell = true
                        cellType = t.attrs["t"].orEmpty()
                        val ref = t.attrs["r"]
                        cellCol = if (ref != null && columnIndex(ref) >= 0) columnIndex(ref) else nextCol
                        nextCol = cellCol + 1
                        value.setLength(0)
                        inline.setLength(0)
                    }
                    "v" -> if (inCell) inV = true
                    "t" -> if (inCell && cellType == "inlineStr") inInlineT = true
                }
                is MiniXml.Token.End -> when (t.name) {
                    "v" -> inV = false
                    "t" -> inInlineT = false
                    "c" -> {
                        if (inCell) {
                            val text = when (cellType) {
                                "s" -> value.toString().trim().toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                                "inlineStr" -> inline.toString()
                                "b" -> if (value.toString().trim() == "1") "TRUE" else "FALSE"
                                else -> value.toString()
                            }
                            if (text.isNotEmpty()) setCell(cellCol, text)
                        }
                        inCell = false
                    }
                    "sheetData" -> finishRow()
                }
                is MiniXml.Token.Text -> {
                    if (inV) value.append(t.text)
                    if (inInlineT) inline.append(t.text)
                }
            }
        }
        finishRow()
        return rows
    }

    // ---- OpenDocument -------------------------------------------------------------------------------------

    fun parseOdfText(xml: String): List<Block> {
        val blocks = ArrayList<Block>()
        val text = StringBuilder()
        var paraDepth = 0
        var headingLevel = 0
        var listDepth = 0
        var tableDepth = 0
        var rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        var cell = ArrayList<String>()
        var cellRepeat = 1
        var slide = 0

        fun endParagraph() {
            val value = text.toString().trim('\n', ' ', '\t')
            text.setLength(0)
            val level = headingLevel
            headingLevel = 0
            if (value.isEmpty()) return
            if (tableDepth > 0) cell.add(value) else blocks.add(Block.Para(value, level, listDepth > 0 && level == 0))
        }

        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "draw:page" -> {
                        slide++
                        blocks.add(Block.Para(t.attrs["draw:name"]?.takeIf { it.isNotBlank() }?.let { "Slide $slide · $it" } ?: "Slide $slide", 2))
                    }
                    "text:h" -> {
                        if (paraDepth == 0) { text.setLength(0); headingLevel = (t.attrs["text:outline-level"]?.toIntOrNull() ?: 1).coerceIn(1, 6) }
                        paraDepth++
                    }
                    "text:p" -> {
                        if (paraDepth == 0) { text.setLength(0); headingLevel = 0 }
                        paraDepth++
                    }
                    "text:list" -> listDepth++
                    "text:s" -> if (paraDepth > 0) repeat((t.attrs["text:c"]?.toIntOrNull() ?: 1).coerceIn(1, 200)) { text.append(' ') }
                    "text:tab" -> if (paraDepth > 0) text.append('\t')
                    "text:line-break" -> if (paraDepth > 0) text.append('\n')
                    "table:table" -> {
                        if (tableDepth == 0) rows = ArrayList()
                        tableDepth++
                    }
                    "table:table-row" -> if (tableDepth == 1) row = ArrayList()
                    "table:table-cell", "table:covered-table-cell" -> if (tableDepth == 1) {
                        cell = ArrayList()
                        cellRepeat = (t.attrs["table:number-columns-repeated"]?.toIntOrNull() ?: 1).coerceIn(1, 20)
                    }
                }
                is MiniXml.Token.End -> when (t.name) {
                    "text:h", "text:p" -> {
                        paraDepth--
                        if (paraDepth <= 0) { paraDepth = 0; endParagraph() }
                    }
                    "text:list" -> listDepth = maxOf(0, listDepth - 1)
                    "table:table-cell", "table:covered-table-cell" -> if (tableDepth == 1) {
                        val value = cell.joinToString(" ").trim()
                        repeat(if (value.isEmpty()) 1 else cellRepeat) { row.add(value) }
                    }
                    "table:table-row" -> if (tableDepth == 1) {
                        if (row.any { it.isNotEmpty() }) rows.add(row)
                    }
                    "table:table" -> {
                        tableDepth--
                        if (tableDepth == 0 && rows.isNotEmpty()) blocks.add(Block.Table(rows))
                    }
                }
                is MiniXml.Token.Text -> if (paraDepth > 0) text.append(t.text)
            }
        }
        return blocks
    }

    fun parseOdfSheets(xml: String): List<Sheet> {
        val sheets = ArrayList<Sheet>()
        var name = ""
        var rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        var rowRepeat = 1
        var tableDepth = 0
        var cellText = StringBuilder()
        var cellValue = ""
        var cellRepeat = 1
        var inCell = false
        var paraDepth = 0
        var paraCount = 0

        fun finishSheet() {
            var last = rows.size
            while (last > 0 && rows[last - 1].isEmpty()) last--
            sheets.add(Sheet(name.ifBlank { "Sheet ${sheets.size + 1}" }, rows.subList(0, last).toList()))
        }

        MiniXml.parse(xml) { t ->
            when (t) {
                is MiniXml.Token.Start -> when (t.name) {
                    "table:table" -> {
                        tableDepth++
                        if (tableDepth == 1) { name = t.attrs["table:name"].orEmpty(); rows = ArrayList() }
                    }
                    "table:table-row" -> if (tableDepth == 1) {
                        row = ArrayList()
                        rowRepeat = (t.attrs["table:number-rows-repeated"]?.toIntOrNull() ?: 1).coerceIn(1, 50)
                    }
                    "table:table-cell", "table:covered-table-cell" -> if (tableDepth == 1) {
                        inCell = true
                        cellText = StringBuilder()
                        paraCount = 0
                        cellValue = t.attrs["office:value"] ?: t.attrs["office:string-value"] ?: t.attrs["office:date-value"] ?: t.attrs["office:time-value"] ?: ""
                        cellRepeat = (t.attrs["table:number-columns-repeated"]?.toIntOrNull() ?: 1).coerceIn(1, 20)
                    }
                    "text:p" -> if (inCell) {
                        if (paraDepth == 0 && paraCount++ > 0) cellText.append('\n')
                        paraDepth++
                    }
                    "text:s" -> if (inCell && paraDepth > 0) repeat((t.attrs["text:c"]?.toIntOrNull() ?: 1).coerceIn(1, 200)) { cellText.append(' ') }
                    "text:tab" -> if (inCell && paraDepth > 0) cellText.append('\t')
                }
                is MiniXml.Token.End -> when (t.name) {
                    "text:p" -> if (inCell) paraDepth = maxOf(0, paraDepth - 1)
                    "table:table-cell", "table:covered-table-cell" -> if (tableDepth == 1 && inCell) {
                        // The formatted text shown in the spreadsheet is preferred over the raw stored value.
                        val value = cellText.toString().ifEmpty { cellValue }
                        val times = if (value.isEmpty()) 1 else cellRepeat
                        repeat(times) { if (row.size < MAX_SHEET_COLUMNS) row.add(value) }
                        inCell = false
                    }
                    "table:table-row" -> if (tableDepth == 1) {
                        var last = row.size
                        while (last > 0 && row[last - 1].isEmpty()) last--
                        val trimmed = row.subList(0, last).toList()
                        // Huge runs of repeated empty rows are layout padding: keep one, never thousands.
                        repeat(if (trimmed.isEmpty()) 1 else rowRepeat) { if (rows.size < MAX_SHEET_ROWS) rows.add(trimmed) }
                    }
                    "table:table" -> {
                        if (tableDepth == 1) finishSheet()
                        tableDepth = maxOf(0, tableDepth - 1)
                    }
                }
                is MiniXml.Token.Text -> if (inCell && paraDepth > 0) cellText.append(t.text)
            }
        }
        return sheets
    }
}
