package com.personalserver.app

import java.util.Locale

/** Natural ("page2" before "page10") ordering and comic page selection. Android-free. */
object NaturalSort {

    val comparator: Comparator<String> = Comparator { a, b -> compare(a, b) }

    /**
     * Sorting a folder of thousands of names asks for this hundreds of thousands of times, and every ask used to make two lower-case copies of
     * the names. Names made only of plain ASCII characters (nearly all of them) are compared in place; as soon as a character outside ASCII
     * is looked at, the comparison starts over in [compareGeneral], so the order is exactly the same as before.
     */
    fun compare(a: String, b: String): Int = compareAscii(a, b) ?: compareGeneral(a, b)

    private fun lower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

    /** The order of [compareGeneral] for two ASCII names; null when a character outside ASCII was met (the caller then uses [compareGeneral]). */
    private fun compareAscii(a: String, b: String): Int? {
        val n = a.length
        val m = b.length
        var i = 0
        var j = 0
        while (i < n && j < m) {
            val ra = a[i]
            val rb = b[j]
            if (ra.code >= 0x80 || rb.code >= 0x80) return null
            val cx = lower(ra)
            val cy = lower(rb)
            if (cx in '0'..'9' && cy in '0'..'9') {
                var ie = i
                while (ie < n && a[ie].code < 0x80 && a[ie] in '0'..'9') ie++
                if (ie < n && a[ie].code >= 0x80) return null
                var je = j
                while (je < m && b[je].code < 0x80 && b[je] in '0'..'9') je++
                if (je < m && b[je].code >= 0x80) return null
                // Leading zeros do not count, a longer number is the bigger one, equal lengths compare digit by digit.
                var si = i; while (si < ie && a[si] == '0') si++
                var sj = j; while (sj < je && b[sj] == '0') sj++
                val lx = ie - si
                val ly = je - sj
                if (lx != ly) return lx - ly
                for (k in 0 until lx) { val d = a[si + k] - b[sj + k]; if (d != 0) return d }
                // Equal value: fewer leading zeros first ("2" before "02"), keeps the order total.
                val zx = (si - i)
                val zy = (sj - j)
                if (zx != zy) return zx - zy
                i = ie
                j = je
            } else {
                if (cx != cy) return cx.compareTo(cy)
                i++
                j++
            }
        }
        val rest = (n - i) - (m - j)
        if (rest != 0) return rest
        // Characters past the point where the shorter name ended were never looked at: only the sign of [rest] and the plain comparison decide.
        return a.compareTo(b)
    }

    /** The comparison for any name: both are lower-cased first, so a letter in another script or with an accent is handled by the platform. */
    fun compareGeneral(a: String, b: String): Int {
        val x = a.lowercase(Locale.ROOT)
        val y = b.lowercase(Locale.ROOT)
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            val cx = x[i]
            val cy = y[j]
            if (cx.isDigit() && cy.isDigit()) {
                var ie = i
                while (ie < x.length && x[ie].isDigit()) ie++
                var je = j
                while (je < y.length && y[je].isDigit()) je++
                val nx = x.substring(i, ie).trimStart('0')
                val ny = y.substring(j, je).trimStart('0')
                if (nx.length != ny.length) return nx.length - ny.length
                val c = nx.compareTo(ny)
                if (c != 0) return c
                // Equal value: fewer leading zeros first ("2" before "02"), keeps the order total.
                val zx = (ie - i) - nx.length
                val zy = (je - j) - ny.length
                if (zx != zy) return zx - zy
                i = ie
                j = je
            } else {
                if (cx != cy) return cx.compareTo(cy)
                i++
                j++
            }
        }
        val rest = (x.length - i) - (y.length - j)
        if (rest != 0) return rest
        return a.compareTo(b)
    }

    /** Page entries of a CBZ in reading order: images only, no macOS resource forks or hidden files. */
    fun comicPages(entryNames: List<String>): List<String> =
        entryNames.filter { FileClassifier.isComicPageName(it) }.sortedWith(comparator)
}
