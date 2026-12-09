package com.example.universalviewer.pdf

import java.nio.charset.Charset

/** Character encodings and glyph names needed to turn PDF string bytes into Unicode text. */
internal object PdfEncodings {

    private val cp1252: Charset = try { Charset.forName("windows-1252") } catch (_: Exception) { Charsets.ISO_8859_1 }

    /** 0x80..0xFF of MacRomanEncoding. */
    private const val MAC_HIGH =
        "ÄÅÇÉÑÖÜáàâäãåçéèêëíìîïñóòôöõúùûü†°¢£§•¶ß®©™´¨≠ÆØ∞±≤≥¥µ∂∑∏π∫ªºΩæø" +
        "¿¡¬√ƒ≈∆«»… ÀÃÕŒœ–—“”‘’÷◊ÿŸ⁄€‹›ﬁﬂ‡·‚„‰ÂÊÁËÈÍÎÏÌÓÔÒÚÛÙıˆ˜¯˘˙˚¸˝˛ˇ"

    private val STANDARD_HIGH: Map<Int, Char> = mapOf(
        0x27 to '’', 0x60 to '‘',
        0xA1 to '¡', 0xA2 to '¢', 0xA3 to '£', 0xA4 to '⁄', 0xA5 to '¥', 0xA6 to 'ƒ', 0xA7 to '§', 0xA8 to '¤',
        0xA9 to '\'', 0xAA to '“', 0xAB to '«', 0xAC to '‹', 0xAD to '›', 0xAE to 'ﬁ', 0xAF to 'ﬂ',
        0xB1 to '–', 0xB2 to '†', 0xB3 to '‡', 0xB4 to '·', 0xB6 to '¶', 0xB7 to '•', 0xB8 to '‚',
        0xB9 to '„', 0xBA to '”', 0xBB to '»', 0xBC to '…', 0xBD to '‰', 0xBF to '¿',
        0xC1 to '`', 0xC2 to '´', 0xC3 to 'ˆ', 0xC4 to '˜', 0xC5 to '¯', 0xC6 to '˘', 0xC7 to '˙', 0xC8 to '¨',
        0xCA to '˚', 0xCB to '¸', 0xCD to '˝', 0xCE to '˛', 0xCF to 'ˇ', 0xD0 to '—',
        0xE1 to 'Æ', 0xE3 to 'ª', 0xE8 to 'Ł', 0xE9 to 'Ø', 0xEA to 'Œ', 0xEB to 'º',
        0xF1 to 'æ', 0xF5 to 'ı', 0xF8 to 'ł', 0xF9 to 'ø', 0xFA to 'œ', 0xFB to 'ß'
    )

    /** A 256-entry code → text table for a named base encoding. */
    fun baseTable(name: String?): Array<String?> {
        val table = arrayOfNulls<String>(256)
        for (c in 0x20..0x7E) table[c] = c.toChar().toString()
        when (name) {
            "MacRomanEncoding" -> for (i in 0 until 128) table[0x80 + i] = MAC_HIGH[i].toString()
            "StandardEncoding" -> for ((c, ch) in STANDARD_HIGH) table[c] = ch.toString()
            else -> { // WinAnsiEncoding and anything unknown
                for (c in 0xA0..0xFF) table[c] = c.toChar().toString()
                val bytes = ByteArray(32) { (0x80 + it).toByte() }
                val mapped = String(bytes, cp1252)
                for (i in 0 until 32) {
                    val ch = mapped[i]
                    if (ch != '�' && ch.code >= 0x80) table[0x80 + i] = ch.toString()
                }
                table[0x95] = "•"
                table[0xA0] = " "
            }
        }
        return table
    }

    private val LATIN1_NAMES = ("Agrave Aacute Acircumflex Atilde Adieresis Aring AE Ccedilla Egrave Eacute Ecircumflex Edieresis " +
        "Igrave Iacute Icircumflex Idieresis Eth Ntilde Ograve Oacute Ocircumflex Otilde Odieresis multiply Oslash Ugrave Uacute " +
        "Ucircumflex Udieresis Yacute Thorn germandbls agrave aacute acircumflex atilde adieresis aring ae ccedilla egrave eacute " +
        "ecircumflex edieresis igrave iacute icircumflex idieresis eth ntilde ograve oacute ocircumflex otilde odieresis divide " +
        "oslash ugrave uacute ucircumflex udieresis yacute thorn ydieresis").split(' ')

    private val NAMES: Map<String, String> by lazy {
        val m = HashMap<String, String>(512)
        fun put(names: String, text: String) { val list = names.split(' '); for (i in list.indices) m[list[i]] = text.substring(i, i + 1) }
        put("space exclam quotedbl numbersign dollar percent ampersand quotesingle parenleft parenright asterisk plus comma hyphen period slash",
            " !\"#$%&'()*+,-./")
        put("zero one two three four five six seven eight nine colon semicolon less equal greater question at", "0123456789:;<=>?@")
        put("bracketleft backslash bracketright asciicircum underscore grave braceleft bar braceright asciitilde", "[\\]^_`{|}~")
        for (c in 'A'..'Z') m[c.toString()] = c.toString()
        for (c in 'a'..'z') m[c.toString()] = c.toString()
        for (i in LATIN1_NAMES.indices) m[LATIN1_NAMES[i]] = (0xC0 + i).toChar().toString()
        put("exclamdown cent sterling currency yen brokenbar section dieresis copyright ordfeminine guillemotleft logicalnot " +
            "registered macron degree plusminus twosuperior threesuperior acute mu paragraph periodcentered cedilla onesuperior " +
            "ordmasculine guillemotright onequarter onehalf threequarters questiondown",
            "¡¢£¤¥¦§¨©ª«¬®¯°±²³´µ¶·¸¹º»¼½¾¿")
        m["nbspace"] = " "; m["nonbreakingspace"] = " "; m["sfthyphen"] = "-"; m["softhyphen"] = "­"
        m["quoteright"] = "’"; m["quoteleft"] = "‘"; m["quotedblleft"] = "“"; m["quotedblright"] = "”"
        m["quotesinglbase"] = "‚"; m["quotedblbase"] = "„"; m["bullet"] = "•"; m["endash"] = "–"
        m["emdash"] = "—"; m["dagger"] = "†"; m["daggerdbl"] = "‡"; m["ellipsis"] = "…"
        m["perthousand"] = "‰"; m["guilsinglleft"] = "‹"; m["guilsinglright"] = "›"; m["trademark"] = "™"
        m["fi"] = "fi"; m["fl"] = "fl"; m["ff"] = "ff"; m["ffi"] = "ffi"; m["ffl"] = "ffl"
        m["Euro"] = "€"; m["florin"] = "ƒ"; m["fraction"] = "⁄"; m["minus"] = "−"
        m["circumflex"] = "ˆ"; m["tilde"] = "˜"; m["breve"] = "˘"; m["dotaccent"] = "˙"; m["ring"] = "˚"; m["hungarumlaut"] = "˝"
        m["ogonek"] = "˛"; m["caron"] = "ˇ"; m["dotlessi"] = "ı"; m["OE"] = "Œ"; m["oe"] = "œ"; m["Scaron"] = "Š"; m["scaron"] = "š"
        m["Zcaron"] = "Ž"; m["zcaron"] = "ž"; m["Ydieresis"] = "Ÿ"; m["Lslash"] = "Ł"; m["lslash"] = "ł"
        // Greek and common maths names
        val greekLower = "αβγδεζηθικλμνξοπρςστυφχψω"
        val greekNames = "alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigma1 sigma tau upsilon phi chi psi omega".split(' ')
        for (i in greekNames.indices) m[greekNames[i]] = greekLower.substring(i, i + 1)
        m["Delta"] = "Δ"; m["Omega"] = "Ω"; m["Sigma"] = "Σ"; m["Pi"] = "Π"; m["Gamma"] = "Γ"; m["Theta"] = "Θ"; m["Lambda"] = "Λ"
        m["Phi"] = "Φ"; m["Psi"] = "Ψ"; m["infinity"] = "∞"; m["summation"] = "∑"; m["product"] = "∏"; m["integral"] = "∫"
        m["radical"] = "√"; m["notequal"] = "≠"; m["lessequal"] = "≤"; m["greaterequal"] = "≥"; m["approxequal"] = "≈"
        m["partialdiff"] = "∂"; m["arrowright"] = "→"; m["arrowleft"] = "←"; m["arrowup"] = "↑"; m["arrowdown"] = "↓"
        m["lozenge"] = "◊"; m["emptyset"] = "∅"; m["element"] = "∈"; m["universal"] = "∀"; m["existential"] = "∃"
        m["proportional"] = "∝"; m["periodcentered"] = "·"
        m
    }

    /** Unicode text for a glyph name, or null when unknown. Handles uniXXXX / uXXXX forms and name suffixes (".alt"). */
    fun glyphToText(rawName: String): String? {
        val name = rawName.substringBefore('.')
        NAMES[name]?.let { return it }
        if (name.startsWith("uni") && name.length >= 7) {
            val sb = StringBuilder()
            var i = 3
            while (i + 4 <= name.length) {
                val v = name.substring(i, i + 4).toIntOrNull(16) ?: return null
                sb.append(v.toChar()); i += 4
            }
            return sb.toString().ifEmpty { null }
        }
        if (name.startsWith("u") && name.length in 5..7) {
            val v = name.substring(1).toIntOrNull(16) ?: return null
            return if (Character.isValidCodePoint(v)) String(Character.toChars(v)) else null
        }
        if (name.contains('_')) { // ligature names such as f_i
            val parts = name.split('_').map { glyphToText(it) ?: return null }
            return parts.joinToString("")
        }
        return null
    }

    /** Helvetica advance widths (1/1000 em) for 0x20..0x7E, used when a standard-14 font carries no /Widths. */
    private val HELVETICA = intArrayOf(
        278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278,
        556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556,
        1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778,
        667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556,
        333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556,
        556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584
    )

    fun standardWidth(baseFont: String, code: Int): Int {
        val lower = baseFont.lowercase()
        if (lower.contains("courier") || lower.contains("mono")) return 600
        if (code == 32) return if (lower.contains("times") || lower.contains("serif")) 250 else 278
        val base = if (code in 0x20..0x7E) HELVETICA[code - 0x20] else 556
        return if (lower.contains("times") || lower.contains("serif")) (base * 0.9).toInt() else base
    }
}
