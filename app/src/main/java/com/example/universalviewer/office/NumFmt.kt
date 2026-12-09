package com.example.universalviewer.office

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Locale

/** Excel number-format codes → display text. Handles dates and times, currency, percent, thousands, scientific, fractions and sections. */
object NumFmt {

    val BUILTIN: Map<Int, String> = mapOf(
        0 to "General", 1 to "0", 2 to "0.00", 3 to "#,##0", 4 to "#,##0.00", 9 to "0%", 10 to "0.00%", 11 to "0.00E+00", 12 to "# ?/?", 13 to "# ??/??",
        14 to "m/d/yyyy", 15 to "d-mmm-yy", 16 to "d-mmm", 17 to "mmm-yy", 18 to "h:mm AM/PM", 19 to "h:mm:ss AM/PM", 20 to "h:mm", 21 to "h:mm:ss",
        22 to "m/d/yyyy h:mm", 37 to "#,##0 ;(#,##0)", 38 to "#,##0 ;[Red](#,##0)", 39 to "#,##0.00;(#,##0.00)", 40 to "#,##0.00;[Red](#,##0.00)",
        41 to "_(* #,##0_);_(* (#,##0);_(* \"-\"_);_(@_)", 42 to "_(\$* #,##0_);_(\$* (#,##0);_(\$* \"-\"_);_(@_)",
        43 to "_(* #,##0.00_);_(* (#,##0.00);_(* \"-\"??_);_(@_)", 44 to "_(\$* #,##0.00_);_(\$* (#,##0.00);_(\$* \"-\"??_);_(@_)",
        45 to "mm:ss", 46 to "[h]:mm:ss", 47 to "mmss.0", 48 to "##0.0E+0", 49 to "@"
    )

    private val MONTHS = arrayOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val DAYS = arrayOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

    fun isDate(code: String): Boolean {
        val sec = splitSections(code).firstOrNull() ?: return false
        var i = 0
        while (i < sec.length) {
            val c = sec[i]
            when {
                c == '"' -> { i = sec.indexOf('"', i + 1).let { if (it < 0) sec.length else it + 1 }; continue }
                c == '\\' || c == '_' || c == '*' -> { i += 2; continue }
                c == '[' -> {
                    val end = sec.indexOf(']', i).let { if (it < 0) sec.length - 1 else it }
                    val inner = sec.substring(i + 1, end).lowercase(Locale.US)
                    if (inner.startsWith("h") || inner.startsWith("m") || inner.startsWith("s")) if (inner.all { it == 'h' || it == 'm' || it == 's' }) return true
                    i = end + 1; continue
                }
                c.lowercaseChar() in "ymdhs" -> return true
                sec.regionMatches(i, "AM/PM", 0, 5, true) || sec.regionMatches(i, "A/P", 0, 3, true) -> return true
            }
            i++
        }
        return false
    }

    fun format(code: String, value: Double, date1904: Boolean = false): String {
        if (value.isNaN()) return "#NUM!"
        if (value.isInfinite()) return "#DIV/0!"
        if (code.isBlank() || code.equals("General", true)) return general(value)
        val sections = splitSections(code)
        val sec: String
        var negativeSign = false
        var v = value
        when {
            sections.size == 1 -> { sec = sections[0]; if (v < 0) { negativeSign = true; v = -v } }
            v < 0 -> { sec = sections[1]; v = -v }
            v == 0.0 && sections.size >= 3 -> sec = sections[2]
            else -> sec = sections[0]
        }
        if (sec.equals("General", true) || sec.replace(Regex("\\[[^\\]]*\\]"), "").trim().equals("General", true)) return (if (negativeSign) "-" else "") + general(v)
        val out = if (isDate(sec)) date(sec, value, date1904) else number(sec, v)
        return (if (negativeSign && !isDate(sec)) "-" else "") + out
    }

    fun general(v: Double): String {
        if (v == Math.rint(v) && Math.abs(v) < 1e11) return v.toLong().toString()
        val bd = BigDecimal(v).round(MathContext(10, RoundingMode.HALF_UP))
        val abs = Math.abs(v)
        return if (abs >= 1e11 || abs < 1e-9) {
            String.format(Locale.US, "%.5E", v).replace(Regex("0+E"), "E").replace(".E", "E").replace("E+0", "E+").replace("E-0", "E-")
        } else bd.stripTrailingZeros().toPlainString()
    }

    private fun splitSections(code: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder()
        var i = 0; var inQ = false; var inB = false
        while (i < code.length) {
            val c = code[i]
            when {
                c == '"' -> { inQ = !inQ; sb.append(c) }
                c == '\\' && !inQ && i + 1 < code.length -> { sb.append(c).append(code[i + 1]); i++ }
                c == '[' && !inQ -> { inB = true; sb.append(c) }
                c == ']' && !inQ -> { inB = false; sb.append(c) }
                c == ';' && !inQ && !inB -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    // ------------------------------------------------------------------ dates

    private fun date(sec: String, v: Double, date1904: Boolean): String {
        var serial = v
        if (date1904) serial += 1462.0
        var days = Math.floor(serial).toLong()
        var secs = Math.round((serial - days) * 86400.0)
        if (secs >= 86400) { secs -= 86400; days++ }
        val d: LocalDate = try { if (days >= 61) LocalDate.of(1899, 12, 30).plusDays(days) else LocalDate.of(1899, 12, 31).plusDays(days) } catch (_: Exception) { return "#####" }
        val hh = (secs / 3600).toInt(); val mm = ((secs % 3600) / 60).toInt(); val ss = (secs % 60).toInt()
        val totalHours = Math.floor(serial * 24.0 + 1e-9).toLong()
        val ampm = Regex("AM/PM|A/P", RegexOption.IGNORE_CASE).containsMatchIn(sec)

        // tokenise
        class Tok(val kind: Char, val text: String)  // k=keyword, l=literal
        val toks = ArrayList<Tok>()
        var i = 0
        while (i < sec.length) {
            val c = sec[i]
            when {
                c == '"' -> { val e = sec.indexOf('"', i + 1).let { if (it < 0) sec.length else it }; toks.add(Tok('l', sec.substring(i + 1, e))); i = e + 1 }
                c == '\\' && i + 1 < sec.length -> { toks.add(Tok('l', sec[i + 1].toString())); i += 2 }
                c == '_' && i + 1 < sec.length -> { toks.add(Tok('l', " ")); i += 2 }
                c == '*' -> i += 2
                c == '[' -> {
                    val e = sec.indexOf(']', i).let { if (it < 0) sec.length - 1 else it }
                    val inner = sec.substring(i + 1, e)
                    val l = inner.lowercase(Locale.US)
                    when {
                        l.isNotEmpty() && l.all { it == 'h' } -> toks.add(Tok('k', "[h"))
                        l.isNotEmpty() && l.all { it == 'm' } -> toks.add(Tok('k', "[m"))
                        l.isNotEmpty() && l.all { it == 's' } -> toks.add(Tok('k', "[s"))
                        inner.startsWith("$") -> { val sym = inner.substring(1).substringBefore('-'); if (sym.isNotEmpty()) toks.add(Tok('l', sym)) }
                    }
                    i = e + 1
                }
                sec.regionMatches(i, "AM/PM", 0, 5, true) -> { toks.add(Tok('k', "ampm")); i += 5 }
                sec.regionMatches(i, "A/P", 0, 3, true) -> { toks.add(Tok('k', "ap")); i += 3 }
                c.lowercaseChar() in "ymdhs" -> { var j = i; while (j < sec.length && sec[j].lowercaseChar() == c.lowercaseChar()) j++; toks.add(Tok('k', c.lowercaseChar().toString().repeat(j - i))); i = j }
                c == '.' && i + 1 < sec.length && sec[i + 1] == '0' -> { var j = i + 1; while (j < sec.length && sec[j] == '0') j++; toks.add(Tok('k', "." + "0".repeat(j - i - 1))); i = j }
                else -> { toks.add(Tok('l', c.toString())); i++ }
            }
        }
        val sb = StringBuilder()
        for ((n, t) in toks.withIndex()) {
            if (t.kind == 'l') { sb.append(t.text); continue }
            val k = t.text
            when {
                k.startsWith("y") -> sb.append(if (k.length <= 2) String.format("%02d", d.year % 100) else String.format("%04d", d.year))
                k.startsWith("d") -> sb.append(when (k.length) { 1 -> d.dayOfMonth.toString(); 2 -> String.format("%02d", d.dayOfMonth); 3 -> DAYS[d.dayOfWeek.value - 1].take(3); else -> DAYS[d.dayOfWeek.value - 1] })
                k.startsWith("m") -> {
                    // minutes when next to h or s, else month
                    var prev: String? = null; for (p in n - 1 downTo 0) if (toks[p].kind == 'k') { prev = toks[p].text; break }
                    var next: String? = null; for (p in n + 1 until toks.size) if (toks[p].kind == 'k') { next = toks[p].text; break }
                    val minute = prev?.let { it.startsWith("h") || it == "[h" } == true || next?.startsWith("s") == true || next == "[s"
                    if (minute) sb.append(if (k.length >= 2) String.format("%02d", mm) else mm.toString())
                    else sb.append(when (k.length) { 1 -> d.monthValue.toString(); 2 -> String.format("%02d", d.monthValue); 3 -> MONTHS[d.monthValue - 1].take(3); 4 -> MONTHS[d.monthValue - 1]; else -> MONTHS[d.monthValue - 1].take(1) })
                }
                k.startsWith("h") -> { val h = if (ampm) (if (hh % 12 == 0) 12 else hh % 12) else hh; sb.append(if (k.length >= 2) String.format("%02d", h) else h.toString()) }
                k.startsWith("s") -> sb.append(if (k.length >= 2) String.format("%02d", ss) else ss.toString())
                k == "[h" -> sb.append(totalHours)
                k == "[m" -> sb.append(Math.floor(serial * 1440.0 + 1e-9).toLong())
                k == "[s" -> sb.append(Math.round(serial * 86400.0))
                k == "ampm" -> sb.append(if (hh < 12) "AM" else "PM")
                k == "ap" -> sb.append(if (hh < 12) "A" else "P")
                k.startsWith(".") -> { val digits = k.length - 1; val frac = (serial - Math.floor(serial)) * 86400.0; sb.append('.').append(String.format("%0${digits}d", (((frac - Math.floor(frac)) * Math.pow(10.0, digits.toDouble())).toLong())).take(digits)) }
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ numbers

    private val FRACTION = Regex("([#0?]+ +)?([#0?]+)/([#0?]+|[0-9]+)")

    private fun number(sec: String, absValue: Double): String {
        // Fraction formats ("# ?/?", "?/8") are matched as a whole: the whole-number part and the slash belong together.
        FRACTION.find(sec)?.let { m ->
            fun lit(t: String) = t.replace("\"", "").replace("\\", "").replace("_", "")
            val shown = fraction(m.value, absValue)
            return lit(sec.substring(0, m.range.first)) + shown + lit(sec.substring(m.range.last + 1))
        }
        // Pull out literals and locate the numeric pattern.
        class Part(val kind: Char, val text: String) // 'l' literal, 'n' numeric placeholder run, 'p' percent, 'e' exponent marker, 't' text @
        val parts = ArrayList<Part>()
        var i = 0
        val run = StringBuilder()
        fun flushRun() { if (run.isNotEmpty()) { parts.add(Part('n', run.toString())); run.setLength(0) } }
        while (i < sec.length) {
            val c = sec[i]
            when {
                c == '"' -> { flushRun(); val e = sec.indexOf('"', i + 1).let { if (it < 0) sec.length else it }; parts.add(Part('l', sec.substring(i + 1, e))); i = e + 1 }
                c == '\\' && i + 1 < sec.length -> { flushRun(); parts.add(Part('l', sec[i + 1].toString())); i += 2 }
                c == '_' && i + 1 < sec.length -> { flushRun(); parts.add(Part('l', " ")); i += 2 }
                c == '*' -> { flushRun(); i += 2 }
                c == '[' -> {
                    flushRun()
                    val e = sec.indexOf(']', i).let { if (it < 0) sec.length - 1 else it }
                    val inner = sec.substring(i + 1, e)
                    if (inner.startsWith("$")) { val sym = inner.substring(1).substringBefore('-'); if (sym.isNotEmpty()) parts.add(Part('l', sym)) }
                    i = e + 1
                }
                c == '0' || c == '#' || c == '?' -> { run.append(c); i++ }
                (c == '.' || c == ',') && (run.isNotEmpty() || (i + 1 < sec.length && sec[i + 1] in "0#?")) -> { run.append(c); i++ }
                c == '/' && run.isNotEmpty() -> { run.append(c); i++ }
                c == '%' -> { flushRun(); parts.add(Part('p', "%")); i++ }
                (c == 'E' || c == 'e') && i + 1 < sec.length && (sec[i + 1] == '+' || sec[i + 1] == '-') -> { flushRun(); parts.add(Part('e', sec.substring(i, i + 2))); i += 2 }
                c == '@' -> { flushRun(); parts.add(Part('t', "@")); i++ }
                else -> { flushRun(); parts.add(Part('l', c.toString())); i++ }
            }
        }
        flushRun()
        var v = absValue
        if (parts.any { it.kind == 'p' }) v *= 100.0
        if (parts.any { it.kind == 't' } && parts.none { it.kind == 'n' }) return parts.joinToString("") { if (it.kind == 't') general(absValue) else if (it.kind == 'l') it.text else "" }
        val pattern = parts.firstOrNull { it.kind == 'n' }?.text
        val expPart = parts.firstOrNull { it.kind == 'e' }
        val sb = StringBuilder()
        var numberDone = false
        // scientific needs the exponent pattern (digits after E+)
        var expDigits = 0
        if (expPart != null) { val idx = parts.indexOf(expPart); parts.getOrNull(idx + 1)?.takeIf { it.kind == 'n' }?.let { expDigits = it.text.count { ch -> ch == '0' } } }
        var skipNext = false
        for ((idx, p) in parts.withIndex()) {
            if (skipNext) { skipNext = false; continue }
            when (p.kind) {
                'l' -> sb.append(p.text)
                'p' -> sb.append('%')
                't' -> sb.append(general(absValue))
                'n' -> if (!numberDone) {
                    numberDone = true
                    sb.append(if (p.text.contains('/')) fraction(p.text, v) else if (expPart != null) scientific(p.text, v, expPart.text[1] == '+', expDigits) else plain(p.text, v))
                    if (expPart != null) { skipNext = false }
                }
                'e' -> {}
            }
            if (p.kind == 'n' && expPart != null && idx < parts.indexOf(expPart)) { /* exponent appended in scientific() */ }
        }
        // drop the exponent digit run that followed the E marker
        return if (expPart != null) sb.toString().let { s -> s } else sb.toString()
    }

    private fun plain(pattern: String, v: Double): String {
        val dot = pattern.indexOf('.')
        val intPat = if (dot >= 0) pattern.substring(0, dot) else pattern
        val fracPat = if (dot >= 0) pattern.substring(dot + 1).replace(",", "") else ""
        var scaleDown = 0
        var trimmed = intPat
        while (trimmed.endsWith(",")) { scaleDown++; trimmed = trimmed.dropLast(1) }
        val grouping = trimmed.contains(',')
        val digitsPat = trimmed.replace(",", "")
        var value = v
        repeat(scaleDown) { value /= 1000.0 }
        val bd = BigDecimal(value).setScale(fracPat.length, RoundingMode.HALF_UP)
        val s = bd.abs().toPlainString()
        var ip = s.substringBefore('.'); var fp = if (s.contains('.')) s.substringAfter('.') else ""
        val minInt = digitsPat.count { it == '0' }
        val qInt = digitsPat.count { it == '?' }
        if (ip == "0" && digitsPat.isNotEmpty() && minInt == 0) ip = if (qInt > 0) "" else ""
        while (ip.length < minInt) ip = "0$ip"
        if (qInt > 0) while (ip.length < minInt + qInt) ip = " $ip"
        if (grouping) {
            val digitsOnly = ip.trimStart(' ')
            val pad = ip.length - digitsOnly.length
            val g = StringBuilder()
            for ((k, ch) in digitsOnly.withIndex()) { if (k > 0 && (digitsOnly.length - k) % 3 == 0) g.append(','); g.append(ch) }
            ip = " ".repeat(pad) + g
        }
        // fraction digits: # drops trailing zeros, ? pads with spaces
        val fb = StringBuilder()
        for (k in fracPat.indices) {
            val ch = fp.getOrElse(k) { '0' }
            when (fracPat[k]) { '0' -> fb.append(ch); '#' -> fb.append(ch); '?' -> fb.append(ch) }
        }
        var frac = fb.toString()
        for (k in fracPat.indices.reversed()) {
            if (frac.length > k && frac[k] == '0') { if (fracPat[k] == '#') frac = frac.substring(0, k) else if (fracPat[k] == '?') frac = frac.substring(0, k) + " " + frac.substring(k + 1) } else break
        }
        frac = frac.trimEnd().let { if (fracPat.contains('?')) frac else it }
        return if (dot >= 0 && frac.isNotEmpty()) "$ip.$frac" else if (dot >= 0 && frac.isEmpty() && fracPat.contains('0')) "$ip." else ip
    }

    private fun scientific(pattern: String, v: Double, plusAlways: Boolean, expDigits: Int): String {
        val dot = pattern.indexOf('.')
        val decimals = if (dot >= 0) pattern.substring(dot + 1).count { it in "0#?" } else 0
        val intDigits = (if (dot >= 0) pattern.substring(0, dot) else pattern).count { it in "0#?" }.coerceAtLeast(1)
        if (v == 0.0) return String.format(Locale.US, "%.${decimals}f", 0.0) + "E+" + "0".repeat(expDigits.coerceAtLeast(2))
        var exp = Math.floor(Math.log10(v)).toInt() - (intDigits - 1)
        var mant = v / Math.pow(10.0, exp.toDouble())
        val rounded = BigDecimal(mant).setScale(decimals, RoundingMode.HALF_UP)
        if (rounded >= BigDecimal.TEN.pow(intDigits)) { exp += 1; mant = v / Math.pow(10.0, exp.toDouble()) }
        val m = BigDecimal(mant).setScale(decimals, RoundingMode.HALF_UP).toPlainString()
        val sign = if (exp < 0) "-" else if (plusAlways) "+" else ""
        return m + "E" + sign + String.format("%0${expDigits.coerceAtLeast(1)}d", Math.abs(exp))
    }

    private fun fraction(pattern: String, v: Double): String {
        val slash = pattern.indexOf('/')
        val denPat = pattern.substring(slash + 1).count { it in "0#?" }.coerceAtLeast(1)
        val maxDen = Math.pow(10.0, denPat.toDouble()).toInt() - 1
        val whole = Math.floor(v).toLong()
        val frac = v - whole
        var bestN = 0; var bestD = 1; var err = Double.MAX_VALUE
        for (d in 1..maxDen) { val n = Math.round(frac * d).toInt(); val e = Math.abs(frac - n.toDouble() / d); if (e < err - 1e-12) { err = e; bestN = n; bestD = d } }
        val hasWhole = pattern.substring(0, slash).trim().let { it.contains(' ') || it.count { c -> c in "0#?" } > 1 }
        if (bestN == bestD) return (if (hasWhole) (whole + 1).toString() else (whole + 1).toString())
        return if (hasWhole) (if (bestN == 0) whole.toString() else (if (whole > 0) "$whole " else "") + "$bestN/$bestD") else "${whole * bestD + bestN}/$bestD"
    }
}
