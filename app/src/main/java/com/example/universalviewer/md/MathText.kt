package com.example.universalviewer.md

/**
 * A readable plain-text approximation of common LaTeX maths (Greek letters, operators, fractions, roots,
 * super/subscripts). It is NOT a TeX engine: layout-heavy constructs (matrices, aligned environments, stacked
 * limits) come out as linear text. The viewer says so rather than pretending to typeset.
 */
object MathText {

    private val SYMBOLS: Map<String, String> = mapOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ",
        "eta" to "η", "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ",
        "nu" to "ν", "xi" to "ξ", "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ",
        "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ",
        "Upsilon" to "Υ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓", "ast" to "∗", "star" to "⋆", "circ" to "∘",
        "bullet" to "•", "oplus" to "⊕", "otimes" to "⊗", "cup" to "∪", "cap" to "∩", "setminus" to "∖",
        "leq" to "≤", "le" to "≤", "geq" to "≥", "ge" to "≥", "neq" to "≠", "ne" to "≠", "approx" to "≈", "equiv" to "≡",
        "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝", "ll" to "≪", "gg" to "≫",
        "subset" to "⊂", "supset" to "⊃", "subseteq" to "⊆", "supseteq" to "⊇", "in" to "∈", "notin" to "∉", "ni" to "∋",
        "forall" to "∀", "exists" to "∃", "nexists" to "∄", "neg" to "¬", "lnot" to "¬", "land" to "∧", "lor" to "∨",
        "wedge" to "∧", "vee" to "∨", "emptyset" to "∅", "varnothing" to "∅",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "sum" to "∑", "prod" to "∏", "coprod" to "∐",
        "int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮", "sqrt" to "√",
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔", "Rightarrow" to "⇒",
        "Leftarrow" to "⇐", "Leftrightarrow" to "⇔", "implies" to "⇒", "iff" to "⇔", "mapsto" to "↦",
        "uparrow" to "↑", "downarrow" to "↓", "longrightarrow" to "⟶", "longleftarrow" to "⟵",
        "ldots" to "…", "dots" to "…", "cdots" to "⋯", "vdots" to "⋮", "ddots" to "⋱",
        "angle" to "∠", "perp" to "⊥", "parallel" to "∥", "degree" to "°", "prime" to "′", "hbar" to "ℏ", "ell" to "ℓ",
        "Re" to "ℜ", "Im" to "ℑ", "aleph" to "ℵ", "mathbb" to "", "langle" to "⟨", "rangle" to "⟩",
        "lfloor" to "⌊", "rfloor" to "⌋", "lceil" to "⌈", "rceil" to "⌉", "vert" to "|", "Vert" to "‖",
        "lbrace" to "{", "rbrace" to "}", "quad" to "  ", "qquad" to "    ", "dagger" to "†", "ddagger" to "‡",
    )

    private val FUNCTIONS = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "log", "ln", "lg",
        "exp", "lim", "max", "min", "sup", "inf", "det", "dim", "gcd", "ker", "arg", "deg", "mod",
    )

    private val BLACKBOARD = mapOf('R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ", 'C' to "ℂ", 'P' to "ℙ", 'H' to "ℍ")

    private val SUP = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾', 'n' to 'ⁿ', 'i' to 'ⁱ',
    )
    private val SUB = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎', 'a' to 'ₐ', 'e' to 'ₑ', 'o' to 'ₒ', 'x' to 'ₓ',
        'i' to 'ᵢ', 'j' to 'ⱼ', 'k' to 'ₖ', 'm' to 'ₘ', 'n' to 'ₙ', 'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ', 'v' to 'ᵥ',
    )

    const val MAX_INPUT = 20_000

    fun toText(tex: String): String {
        val src = if (tex.length > MAX_INPUT) tex.substring(0, MAX_INPUT) else tex
        val reader = Reader(src)
        return reader.sequence(null).replace(Regex("[ \\t]{3,}"), "  ").trim()
    }

    private class Reader(val s: String) {
        var i = 0
        var depth = 0

        /** Reads until [stop] (exclusive) or the end. */
        fun sequence(stop: Char?): String {
            val out = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (stop != null && c == stop) break
                when (c) {
                    '{' -> { i++; depth++; out.append(if (depth < 40) sequence('}') else ""); depth--; if (i < s.length && s[i] == '}') i++ }
                    '}' -> { i++ }
                    '\\' -> out.append(command())
                    '^' -> { i++; out.append(script(SUP, "^")) }
                    '_' -> { i++; out.append(script(SUB, "_")) }
                    '~' -> { out.append(' '); i++ }
                    '&' -> { out.append("  "); i++ }
                    '%' -> { while (i < s.length && s[i] != '\n') i++ }
                    else -> { out.append(c); i++ }
                }
            }
            return out.toString()
        }

        private fun argument(): String {
            while (i < s.length && s[i] == ' ') i++
            if (i >= s.length) return ""
            if (s[i] == '{') {
                i++; depth++
                val r = if (depth < 40) sequence('}') else ""
                depth--
                if (i < s.length && s[i] == '}') i++
                return r
            }
            if (s[i] == '\\') return command()
            return s[i++].toString()
        }

        private fun script(map: Map<Char, Char>, mark: String): String {
            val arg = argument()
            if (arg.isEmpty()) return ""
            val converted = StringBuilder()
            for (ch in arg) {
                val m = map[ch]
                if (m == null) { return if (arg.length == 1 || arg.all { it.isLetterOrDigit() }) "$mark$arg" else "$mark($arg)" }
                converted.append(m)
            }
            return converted.toString()
        }

        private fun command(): String {
            i++ // backslash
            if (i >= s.length) return ""
            val c = s[i]
            if (!c.isLetter()) {
                i++
                return when (c) {
                    '\\' -> "\n"
                    ',', ';', ':', '!' -> if (c == '!') "" else " "
                    '{' -> "{"
                    '}' -> "}"
                    '|' -> "‖"
                    ' ' -> " "
                    else -> c.toString()
                }
            }
            var j = i
            while (j < s.length && s[j].isLetter()) j++
            val name = s.substring(i, j)
            i = j
            return when (name) {
                "frac", "dfrac", "tfrac" -> {
                    val a = argument(); val b = argument()
                    "${wrap(a)}⁄${wrap(b)}".replace("⁄", "/")
                }
                "binom" -> { val a = argument(); val b = argument(); "C(${a}, ${b})" }
                "sqrt" -> {
                    var index = ""
                    if (i < s.length && s[i] == '[') {
                        val close = s.indexOf(']', i)
                        if (close > 0) { index = s.substring(i + 1, close); i = close + 1 }
                    }
                    val a = argument()
                    val root = when (index) { "" -> "√"; "3" -> "∛"; "4" -> "∜"; else -> "$index-root " }
                    if (a.length <= 1) "$root$a" else "$root($a)"
                }
                "text", "mathrm", "mathbf", "mathit", "mathsf", "mathtt", "mathcal", "mathscr", "mathfrak",
                "operatorname", "boldsymbol", "bm", "textbf", "textit", "rm", "bf", "it" -> argument()
                "mathbb" -> { val a = argument(); a.map { BLACKBOARD[it] ?: it.toString() }.joinToString("") }
                "left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "displaystyle", "textstyle", "limits", "nolimits" -> {
                    // \left( \right) etc.: keep the delimiter that follows, drop \left. and \right.
                    if (name == "left" || name == "right" || name.startsWith("big") || name.startsWith("Big")) {
                        if (i < s.length && s[i] == '.') { i++; "" } else ""
                    } else ""
                }
                "overline", "bar", "vec", "hat", "tilde", "dot", "ddot", "underline" -> {
                    val a = argument()
                    val mark = when (name) { "vec" -> "⃗"; "hat" -> "̂"; "tilde" -> "̃"; "dot" -> "̇"
                        "ddot" -> "̈"; "bar", "overline" -> "̄"; else -> "̲" }
                    if (a.length == 1) a + mark else "$a$mark"
                }
                "begin", "end" -> { argument(); "" }
                "label", "tag", "nonumber", "notag", "hline", "hfill" -> if (name == "label" || name == "tag") { argument(); "" } else ""
                else -> when {
                    name in FUNCTIONS -> name
                    SYMBOLS.containsKey(name) -> SYMBOLS.getValue(name)
                    else -> name
                }
            }
        }

        private fun wrap(v: String): String {
            val t = v.trim()
            return if (t.length <= 1 || t.all { it.isLetterOrDigit() } && t.length <= 3) t else "($t)"
        }
    }
}
