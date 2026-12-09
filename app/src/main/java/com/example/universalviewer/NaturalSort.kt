package com.example.universalviewer

import java.util.Locale

/** Natural ("page2" before "page10") ordering and comic page selection. Android-free. */
object NaturalSort {

    val comparator: Comparator<String> = Comparator { a, b -> compare(a, b) }

    fun compare(a: String, b: String): Int {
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
