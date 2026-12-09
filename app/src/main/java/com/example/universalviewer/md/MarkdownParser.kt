package com.example.universalviewer.md

/**
 * Block-level Markdown (CommonMark core plus GFM tables, task lists, strike-through, and `$$` math blocks).
 * A line-oriented container parser: block quotes and list items collect their lines, strip their prefix and recurse.
 * Hard limits keep hostile input bounded: nesting depth, block count and table size.
 */
class MarkdownParser private constructor() {

    private var refs: Map<String, Pair<String, String?>> = emptyMap()
    private lateinit var inline: MarkdownInlineParser
    private var blocksLeft = MAX_BLOCKS
    private var truncated = false

    companion object {
        const val MAX_BLOCKS = 40_000
        const val MAX_DEPTH = 24
        const val MAX_TABLE_COLUMNS = 64

        fun parse(source: String): MarkdownDocument {
            val parser = MarkdownParser()
            return parser.run(source)
        }

        private val FENCE = Regex("^( {0,3})(`{3,}|~{3,})[ \\t]*(.*)$")
        private val ATX = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?[ \\t]*$")
        private val ITEM = Regex("^( {0,3})([-+*]|\\d{1,9}[.)])(?:( +)(.*))?$")
        private val QUOTE = Regex("^ {0,3}>")
        private val TABLE_DELIM = Regex("^[ \\t]*\\|?[ \\t]*:?-+:?[ \\t]*(?:\\|[ \\t]*:?-+:?[ \\t]*)*\\|?[ \\t]*$")
        private val SETEXT = Regex("^ {0,3}(=+|-+)[ \\t]*$")
        private val REF_DEF = Regex("^ {0,3}\\[([^\\]\\[]+)]:[ \\t]*(<[^>]*>|\\S+)(?:[ \\t]+(?:\"([^\"]*)\"|'([^']*)'|\\(([^)]*)\\)))?[ \\t]*$")
        private val TASK = Regex("^\\[([ xX])][ \\t]+")
        private val BLOCK_HTML = Regex(
            "^ {0,3}<(?:!--|/?(?:address|article|aside|blockquote|body|center|dd|details|div|dl|dt|fieldset|figcaption|figure|" +
                "footer|form|h[1-6]|head|header|hr|html|iframe|img|li|link|main|nav|ol|p|picture|pre|script|section|source|" +
                "style|summary|table|tbody|td|tfoot|th|thead|title|tr|ul|video|audio)(?:[\\s/>]|$))", RegexOption.IGNORE_CASE)
        private val YAML_KEY = Regex("^[\\w.-]+\\s*:")

        /** Thematic break test without backtracking, so a 100 000-character line of stars can't blow the stack. */
        fun isRule(line: String): Boolean {
            var k = 0
            while (k < line.length && line[k] == ' ') k++
            if (k > 3 || k >= line.length) return false
            val ch = line[k]
            if (ch != '-' && ch != '*' && ch != '_') return false
            var count = 0
            while (k < line.length) {
                val c = line[k]
                if (c == ch) count++ else if (c != ' ' && c != '\t') return false
                k++
            }
            return count >= 3
        }

        fun expandTabs(line: String): String {
            if (line.indexOf('\t') < 0) return line
            val b = StringBuilder()
            var col = 0
            for (ch in line) {
                if (ch == '\t') { val add = 4 - col % 4; repeat(add) { b.append(' ') }; col += add }
                else { b.append(ch); col++ }
            }
            return b.toString()
        }

        fun indentOf(line: String): Int { var k = 0; while (k < line.length && line[k] == ' ') k++; return k }
        private fun stripIndent(line: String, n: Int): String {
            var k = 0
            while (k < n && k < line.length && line[k] == ' ') k++
            return line.substring(k)
        }

        fun splitRow(line: String): List<String> {
            var s = line.trim()
            if (s.startsWith("|")) s = s.substring(1)
            if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
            val cells = ArrayList<String>()
            val cur = StringBuilder()
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '\\' && i + 1 < s.length && s[i + 1] == '|') { cur.append('|'); i += 2; continue }
                if (ch == '|') { cells.add(cur.toString().trim()); cur.setLength(0); i++; continue }
                cur.append(ch); i++
            }
            cells.add(cur.toString().trim())
            return cells
        }

        /** GitHub-style heading anchor. */
        fun slug(text: String): String {
            val b = StringBuilder()
            for (ch in text.trim().lowercase()) {
                when {
                    ch.isLetterOrDigit() || ch == '_' || ch == '-' -> b.append(ch)
                    ch == ' ' -> b.append('-')
                }
            }
            return b.toString()
        }
    }

    private fun run(source: String): MarkdownDocument {
        val text = source.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').replace('\u0000', '\uFFFD')
        val all = text.split('\n').map { expandTabs(it) }
        val body = ArrayList<String>(all.size)
        var start = 0
        val front = frontMatterEnd(all)
        val blocks = ArrayList<Block>()
        if (front > 0) {
            blocks.add(Block.FrontMatter(all.subList(1, front).joinToString("\n")))
            start = front + 1
        }
        // Link reference definitions are document-wide; take them out before block parsing (never from inside fences).
        val defs = HashMap<String, Pair<String, String?>>()
        var fenceChar = '\u0000'
        var fenceLen = 0
        for (k in start until all.size) {
            val line = all[k]
            val f = FENCE.find(line)
            if (f != null) {
                val marker = f.groupValues[2]
                if (fenceChar == '\u0000') { fenceChar = marker[0]; fenceLen = marker.length }
                else if (marker[0] == fenceChar && marker.length >= fenceLen && f.groupValues[3].isBlank()) fenceChar = '\u0000'
                body.add(line); continue
            }
            if (fenceChar == '\u0000') {
                val m = REF_DEF.find(line)
                if (m != null && !m.groupValues[1].startsWith("^")) {
                    val dest = m.groupValues[2].removePrefix("<").removeSuffix(">")
                    val title = listOf(m.groupValues[3], m.groupValues[4], m.groupValues[5]).firstOrNull { it.isNotEmpty() }
                    defs.putIfAbsent(MarkdownInlineParser.normalizeLabel(m.groupValues[1]), dest to title)
                    continue
                }
            }
            body.add(line)
        }
        refs = defs
        inline = MarkdownInlineParser(refs)
        blocks.addAll(parseBlocks(body, 0))
        return MarkdownDocument(blocks, truncated)
    }

    private fun frontMatterEnd(lines: List<String>): Int {
        if (lines.isEmpty() || lines[0].trimEnd() != "---") return -1
        for (k in 1 until minOf(lines.size, 300)) {
            val t = lines[k].trimEnd()
            if (t == "---" || t == "...") {
                val inner = lines.subList(1, k)
                return if (inner.any { YAML_KEY.containsMatchIn(it) }) k else -1
            }
        }
        return -1
    }

    // ---- blocks -------------------------------------------------------------------------------------------

    private fun isListStart(line: String, interruptingParagraph: Boolean): Boolean {
        val m = ITEM.matchEntire(line) ?: return false
        if (isRule(line)) return false
        if (!interruptingParagraph) return true
        val content = m.groupValues[4]
        if (m.groups[4] == null || content.isBlank()) return false
        val marker = m.groupValues[2]
        return !(marker[0].isDigit() && !marker.startsWith("1"))
    }

    private fun startsBlock(lines: List<String>, i: Int): Boolean {
        val l = lines[i]
        if (FENCE.matches(l) || ATX.matches(l) || isRule(l) || QUOTE.containsMatchIn(l)) return true
        if (isListStart(l, true)) return true
        if (BLOCK_HTML.containsMatchIn(l)) return true
        if (l.trimStart().startsWith("$$")) return true
        return isTableStart(lines, i)
    }

    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        if (i + 1 >= lines.size) return false
        val head = lines[i]
        val delim = lines[i + 1]
        if (!head.contains('|') || !delim.contains('|') && !delim.contains(':')) return false
        if (!TABLE_DELIM.matches(delim) || !delim.contains('-')) return false
        val h = splitRow(head)
        val d = splitRow(delim)
        return h.size == d.size && h.size in 1..MAX_TABLE_COLUMNS && head.isNotBlank()
    }

    private fun parseBlocks(lines: List<String>, depth: Int): List<Block> {
        if (depth > MAX_DEPTH) {
            val flat = lines.joinToString("\n") { it.trim() }.trim()
            return if (flat.isEmpty()) emptyList() else listOf(Block.Paragraph(listOf(Inline.Text(flat))))
        }
        val out = ArrayList<Block>()
        val n = lines.size
        var i = 0
        while (i < n) {
            if (blocksLeft <= 0) { truncated = true; break }
            val line = lines[i]
            if (line.isBlank()) { i++; continue }
            val indent = indentOf(line)

            // fenced code
            val fence = FENCE.find(line)
            if (fence != null && !(fence.groupValues[2][0] == '`' && fence.groupValues[3].contains('`'))) {
                val marker = fence.groupValues[2]
                val fenceIndent = fence.groupValues[1].length
                val info = fence.groupValues[3].trim()
                val language = info.split(' ', '{').firstOrNull().orEmpty()
                val code = StringBuilder()
                var j = i + 1
                var first = true
                while (j < n) {
                    val l = lines[j]
                    val close = FENCE.find(l)
                    if (close != null && close.groupValues[2][0] == marker[0] && close.groupValues[2].length >= marker.length &&
                        close.groupValues[3].isBlank()) { j++; break }
                    if (!first) code.append('\n')
                    code.append(stripIndent(l, fenceIndent)); first = false
                    j++
                }
                out.add(Block.Code(language, code.toString())); blocksLeft--
                i = j
                continue
            }

            // indented code
            if (indent >= 4) {
                val code = ArrayList<String>()
                var j = i
                while (j < n && (lines[j].isBlank() || indentOf(lines[j]) >= 4)) { code.add(stripIndent(lines[j], 4)); j++ }
                while (code.isNotEmpty() && code.last().isBlank()) code.removeAt(code.size - 1)
                out.add(Block.Code("", code.joinToString("\n"))); blocksLeft--
                i = j
                continue
            }

            // ATX heading
            val atx = ATX.find(line)
            if (atx != null) {
                var content = atx.groupValues[2]
                content = content.replace(Regex("[ \\t]+#+$"), "").let { if (it.all { c -> c == '#' }) "" else it }
                out.add(Block.Heading(atx.groupValues[1].length, inline.parse(content.trim()))); blocksLeft--
                i++
                continue
            }

            if (isRule(line)) { out.add(Block.Rule); blocksLeft--; i++; continue }

            // block quote
            if (QUOTE.containsMatchIn(line)) {
                val inner = ArrayList<String>()
                var j = i
                while (j < n) {
                    val l = lines[j]
                    if (QUOTE.containsMatchIn(l)) {
                        inner.add(l.replaceFirst(Regex("^ {0,3}> ?"), ""))
                    } else if (l.isNotBlank() && inner.isNotEmpty() && inner.last().isNotBlank() && !startsBlock(lines, j)) {
                        inner.add(l.trimStart())
                    } else break
                    j++
                }
                out.add(Block.Quote(parseBlocks(inner, depth + 1))); blocksLeft--
                i = j
                continue
            }

            // math block
            if (line.trimStart().startsWith("$$")) {
                val t = line.trim()
                if (t.length > 4 && t.endsWith("$$")) {
                    out.add(Block.Math(t.substring(2, t.length - 2).trim())); blocksLeft--
                    i++
                    continue
                }
                val tex = StringBuilder(t.substring(2))
                var j = i + 1
                var closed = false
                while (j < n && j - i < 2000) {
                    val l = lines[j]
                    val close = l.indexOf("$$")
                    if (close >= 0) { tex.append('\n').append(l.substring(0, close)); closed = true; j++; break }
                    tex.append('\n').append(l)
                    j++
                }
                if (closed) { out.add(Block.Math(tex.toString().trim())); blocksLeft--; i = j; continue }
                // not closed: fall through and read it as ordinary text
            }

            // list
            if (isListStart(line, false)) {
                val (block, next) = parseList(lines, i, depth)
                out.add(block); blocksLeft--
                i = next
                continue
            }

            // table
            if (isTableStart(lines, i)) {
                val header = splitRow(lines[i])
                val aligns = splitRow(lines[i + 1]).map {
                    val l = it.startsWith(":"); val r = it.endsWith(":")
                    when { l && r -> Align.CENTER; l -> Align.LEFT; r -> Align.RIGHT; else -> Align.NONE }
                }
                val rows = ArrayList<List<List<Inline>>>()
                var j = i + 2
                while (j < n && lines[j].isNotBlank() && !FENCE.matches(lines[j]) && !ATX.matches(lines[j]) &&
                    !QUOTE.containsMatchIn(lines[j]) && rows.size < 20_000) {
                    val cells = splitRow(lines[j])
                    rows.add(List(header.size) { c -> inline.parse(cells.getOrElse(c) { "" }) })
                    j++
                }
                out.add(Block.Table(aligns, header.map { inline.parse(it) }, rows)); blocksLeft--
                i = j
                continue
            }

            // raw HTML: never rendered; comments and scripts vanish, other text stays
            if (BLOCK_HTML.containsMatchIn(line)) {
                val chunk = StringBuilder()
                var j = i
                if (line.trimStart().startsWith("<!--")) {
                    while (j < n && !lines[j].contains("-->")) j++
                    i = minOf(j + 1, n)
                    continue
                }
                val tag = Regex("^ {0,3}<(script|style)", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.lowercase()
                if (tag != null) {
                    while (j < n && !lines[j].contains("</$tag", ignoreCase = true)) j++
                    i = minOf(j + 1, n)
                    continue
                }
                while (j < n && lines[j].isNotBlank()) { chunk.append(lines[j].trim()).append('\n'); j++ }
                val content = inline.parse(chunk.toString().trim())
                if (content.isNotEmpty()) { out.add(Block.Paragraph(content)); blocksLeft-- }
                i = j
                continue
            }

            // paragraph / setext heading
            val para = ArrayList<String>()
            var j = i
            var heading = 0
            while (j < n) {
                val l = lines[j]
                if (l.isBlank()) break
                if (j > i) {
                    val s = SETEXT.matchEntire(l)
                    if (s != null) { heading = if (s.groupValues[1][0] == '=') 1 else 2; j++; break }
                    if (startsBlock(lines, j)) break
                }
                para.add(l.trimStart())
                j++
            }
            if (para.isEmpty()) { i++; continue }
            val joined = para.joinToString("\n").trimEnd()
            val content = inline.parse(joined)
            out.add(if (heading > 0) Block.Heading(heading, content) else Block.Paragraph(content)); blocksLeft--
            i = maxOf(j, i + 1)
        }
        return out
    }

    private fun parseList(lines: List<String>, from: Int, depth: Int): Pair<Block, Int> {
        val n = lines.size
        val first = ITEM.matchEntire(lines[from])!!
        val marker0 = first.groupValues[2]
        val ordered = marker0[0].isDigit()
        val bullet = marker0.last()
        val start = if (ordered) marker0.dropLast(1).toIntOrNull() ?: 1 else 1
        val items = ArrayList<Block.Item>()
        var loose = false
        var i = from

        fun sameList(m: MatchResult): Boolean {
            val marker = m.groupValues[2]
            return if (ordered) marker[0].isDigit() && marker.last() == bullet else !marker[0].isDigit() && marker[0] == bullet
        }

        while (i < n) {
            val m = ITEM.matchEntire(lines[i]) ?: break
            if (!sameList(m) || isRule(lines[i])) break
            val marker = m.groupValues[2]
            val lead = m.groupValues[1].length
            val spaces = m.groupValues[3].length
            val rest = m.groupValues[4]
            val empty = m.groups[4] == null || rest.isEmpty()
            val gap = when { empty -> 1; spaces >= 5 -> 1; else -> spaces }
            val contentIndent = lead + marker.length + gap
            val itemLines = ArrayList<String>()
            itemLines.add(if (!empty && spaces >= 5) " ".repeat(spaces - 1) + rest else rest)
            var j = i + 1
            var blankInside = false
            while (j < n) {
                val l = lines[j]
                if (l.isBlank()) {
                    var k = j
                    while (k < n && lines[k].isBlank()) k++
                    if (k >= n) break
                    if (itemLines.size == 1 && itemLines[0].isEmpty()) break
                    if (indentOf(lines[k]) >= contentIndent) {
                        for (b in j until k) itemLines.add("")
                        blankInside = true
                        j = k
                        continue
                    }
                    break
                }
                if (indentOf(l) >= contentIndent) { itemLines.add(stripIndent(l, contentIndent)); j++; continue }
                // lazy continuation of the item's last paragraph line
                val lastLine = itemLines.last()
                if (lastLine.isNotBlank() && !startsBlock(lines, j) && !ITEM.matches(l) && !FENCE.matches(lastLine)) {
                    itemLines.add(l.trimStart()); j++; continue
                }
                break
            }
            var task = false
            var checked = false
            val firstLine = itemLines[0]
            TASK.find(firstLine)?.let {
                task = true; checked = it.groupValues[1] != " "
                itemLines[0] = firstLine.substring(it.value.length)
            }
            if (blankInside) loose = true
            items.add(Block.Item(task, checked, parseBlocks(itemLines, depth + 1)))
            i = j
            // sibling after optional blank lines?
            var k = i
            while (k < n && lines[k].isBlank()) k++
            if (k < n) {
                val sib = ITEM.matchEntire(lines[k])
                if (sib != null && sameList(sib) && !isRule(lines[k]) && indentOf(lines[k]) < 4) {
                    if (k > i) loose = true
                    i = k
                    continue
                }
            }
            break
        }
        return Block.ListBlock(ordered, start, !loose, items) to i
    }
}
