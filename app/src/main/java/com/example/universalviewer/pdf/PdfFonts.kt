package com.example.universalviewer.pdf

import com.example.universalviewer.PName
import com.example.universalviewer.PRef
import com.example.universalviewer.PString
import com.example.universalviewer.PStream
import com.example.universalviewer.PdfLexer
import com.example.universalviewer.PKeyword
import com.example.universalviewer.PdfReaderImpl

/** One decoded character code of a shown string. */
internal class PdfGlyph(val text: String, val width: Float, val isSpaceCode: Boolean)

/**
 * Maps the bytes of a PDF string to Unicode text and advance widths for one font resource.
 * Supports simple fonts (base encodings, /Differences, /ToUnicode, /Widths) and Type0 composite fonts
 * (2-byte codes, /W, /DW, /ToUnicode). Fonts that cannot be mapped yield empty text but still advance.
 */
internal class PdfFont private constructor(
    private val composite: Boolean,
    private val table: Array<String?>?,
    private val toUnicode: ToUnicodeMap?,
    private val widths: FloatArray?,
    private val firstChar: Int,
    private val missingWidth: Float,
    private val cidWidths: Map<Int, Float>?,
    private val defaultWidth: Float,
    private val baseFont: String,
    private val hasWidths: Boolean,
    private val codeBytes: Int
) {
    val ascent: Float = 0.8f
    val descent: Float = -0.2f

    fun decode(bytes: ByteArray): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>(bytes.size)
        if (composite) {
            var i = 0
            val step = codeBytes.coerceIn(1, 4)
            while (i + step <= bytes.size) {
                var code = 0
                for (k in 0 until step) code = (code shl 8) or (bytes[i + k].toInt() and 0xFF)
                i += step
                val text = toUnicode?.lookup(code, step) ?: ""
                val w = (cidWidths?.get(code) ?: defaultWidth) / 1000f
                out.add(PdfGlyph(text, w, false))
            }
            return out
        }
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            val mapped = toUnicode?.lookup(code, 1) ?: table?.get(code) ?: ""
            val w = when {
                widths != null && code >= firstChar && code - firstChar < widths.size -> widths[code - firstChar]
                hasWidths -> missingWidth
                else -> PdfEncodings.standardWidth(baseFont, code).toFloat()
            } / 1000f
            out.add(PdfGlyph(mapped, w, code == 32))
        }
        return out
    }

    companion object {
        private val FALLBACK = PdfFont(false, PdfEncodings.baseTable("WinAnsiEncoding"), null, null, 0, 0f, null, 1000f, "Helvetica", false, 1)

        fun load(reader: PdfReaderImpl, fontValue: Any?): PdfFont {
            return try { build(reader, fontValue) } catch (_: Exception) { FALLBACK }
        }

        private fun num(reader: PdfReaderImpl, v: Any?): Float? = (reader.resolve(v) as? Number)?.toFloat()
        private fun name(reader: PdfReaderImpl, v: Any?): String? = (reader.resolve(v) as? PName)?.value

        private fun build(reader: PdfReaderImpl, fontValue: Any?): PdfFont {
            val dict = reader.asDict(reader.resolve(fontValue)) ?: return FALLBACK
            val subtype = name(reader, dict["Subtype"])
            val baseFont = name(reader, dict["BaseFont"]).orEmpty().substringAfter('+')
            val toUni = (reader.streamBytes(dict["ToUnicode"], 4 * 1024 * 1024))?.let { ToUnicodeMap.parse(it) }

            if (subtype == "Type0") {
                val desc = (reader.resolve(dict["DescendantFonts"]) as? List<*>)?.firstOrNull()
                val cid = reader.asDict(reader.resolve(desc)) ?: return FALLBACK
                val dw = num(reader, cid["DW"]) ?: 1000f
                val widths = HashMap<Int, Float>()
                val w = reader.resolve(cid["W"]) as? List<*>
                if (w != null) {
                    var i = 0
                    while (i < w.size) {
                        val first = (reader.resolve(w[i]) as? Number)?.toInt() ?: break
                        val second = reader.resolve(w.getOrNull(i + 1))
                        if (second is List<*>) {
                            for ((k, item) in second.withIndex()) num(reader, item)?.let { widths[first + k] = it }
                            i += 2
                        } else {
                            val last = (second as? Number)?.toInt() ?: break
                            val width = num(reader, w.getOrNull(i + 2)) ?: break
                            if (last - first in 0..65535) for (c in first..last) widths[c] = width
                            i += 3
                        }
                    }
                }
                var bytes = toUni?.codeBytes ?: 2
                val enc = reader.resolve(dict["Encoding"])
                if (enc is PName && !enc.value.startsWith("Identity") && toUni == null) bytes = 2
                return PdfFont(true, null, toUni, null, 0, 0f, widths, dw, baseFont, true, bytes)
            }

            // Simple fonts.
            val table = encodingTable(reader, dict, subtype)
            val first = (reader.resolve(dict["FirstChar"]) as? Number)?.toInt() ?: 0
            val widthList = reader.resolve(dict["Widths"]) as? List<*>
            val widths = widthList?.let { l -> FloatArray(l.size) { num(reader, l[it]) ?: 0f } }
            val descriptor = reader.asDict(reader.resolve(dict["FontDescriptor"]))
            val missing = num(reader, descriptor?.get("MissingWidth")) ?: 0f
            return PdfFont(false, table, toUni, widths, first, missing, null, 1000f, baseFont, widths != null, 1)
        }

        private fun encodingTable(reader: PdfReaderImpl, dict: Map<String, Any?>, subtype: String?): Array<String?> {
            val enc = reader.resolve(dict["Encoding"])
            var base: String? = null
            var differences: List<*>? = null
            when (enc) {
                is PName -> base = enc.value
                else -> reader.asDict(enc)?.let { e ->
                    base = name(reader, e["BaseEncoding"])
                    differences = reader.resolve(e["Differences"]) as? List<*>
                }
            }
            if (base == null) base = if (subtype == "TrueType") "WinAnsiEncoding" else "StandardEncoding"
            val table = PdfEncodings.baseTable(base)
            val diffs = differences
            if (diffs != null) {
                var code = 0
                for (item in diffs) {
                    val v = reader.resolve(item)
                    if (v is Number) code = v.toInt()
                    else if (v is PName) {
                        if (code in 0..255) table[code] = PdfEncodings.glyphToText(v.value) ?: table[code]
                        code++
                    }
                }
            }
            return table
        }
    }
}

/** A /ToUnicode CMap: bfchar and bfrange sections, plus the byte length of its code space. */
internal class ToUnicodeMap private constructor(
    private val singles: HashMap<Int, String>,
    private val ranges: List<Range>,
    val codeBytes: Int
) {
    class Range(val lo: Int, val hi: Int, val start: String?, val list: List<String>?)

    fun lookup(code: Int, bytes: Int): String? {
        singles[code]?.let { return it }
        for (r in ranges) {
            if (code < r.lo || code > r.hi) continue
            if (r.list != null) return r.list.getOrNull(code - r.lo)
            val s = r.start ?: continue
            if (s.isEmpty()) continue
            val lastCp = s.codePointBefore(s.length)
            val offset = code - r.lo
            return s.substring(0, s.length - Character.charCount(lastCp)) + String(Character.toChars(lastCp + offset))
        }
        return null
    }

    companion object {
        fun parse(data: ByteArray): ToUnicodeMap? {
            val lexer = PdfLexer(data)
            val singles = HashMap<Int, String>()
            val ranges = ArrayList<Range>()
            var codeBytes = 0
            val operands = ArrayList<Any?>()
            fun hex(v: Any?): ByteArray? = (v as? PString)?.bytes
            fun int(b: ByteArray): Int { var r = 0; for (x in b) r = (r shl 8) or (x.toInt() and 0xFF); return r }
            fun utf16(b: ByteArray): String = if (b.size == 1) (b[0].toInt() and 0xFF).toChar().toString() else String(b, Charsets.UTF_16BE)
            var mode = 0 // 1 = bfchar, 2 = bfrange, 3 = codespacerange
            var guard = 0
            while (guard++ < 2_000_000) {
                val v = try { lexer.parseValue() } catch (_: com.example.universalviewer.PdfIncomplete) { break } catch (_: com.example.universalviewer.PdfSyntax) { lexer.pos++; continue }
                if (v is PKeyword) {
                    when (v.word) {
                        "beginbfchar" -> { mode = 1; operands.clear() }
                        "beginbfrange" -> { mode = 2; operands.clear() }
                        "begincodespacerange" -> { mode = 3; operands.clear() }
                        "endbfchar", "endbfrange", "endcodespacerange" -> { mode = 0; operands.clear() }
                        else -> operands.clear()
                    }
                    continue
                }
                operands.add(v)
                when (mode) {
                    1 -> if (operands.size == 2) {
                        val src = hex(operands[0]); val dst = hex(operands[1])
                        if (src != null && dst != null) singles[int(src)] = utf16(dst)
                        operands.clear()
                    }
                    2 -> if (operands.size == 3) {
                        val lo = hex(operands[0]); val hi = hex(operands[1]); val third = operands[2]
                        if (lo != null && hi != null) {
                            if (third is List<*>) ranges.add(Range(int(lo), int(hi), null, third.mapNotNull { hex(it)?.let(::utf16) }))
                            else hex(third)?.let { ranges.add(Range(int(lo), int(hi), utf16(it), null)) }
                        }
                        operands.clear()
                    }
                    3 -> if (operands.size == 2) {
                        val lo = hex(operands[0])
                        if (lo != null) codeBytes = maxOf(codeBytes, lo.size)
                        operands.clear()
                    }
                }
            }
            if (singles.isEmpty() && ranges.isEmpty()) return null
            return ToUnicodeMap(singles, ranges, if (codeBytes == 0) 2 else codeBytes)
        }
    }
}
