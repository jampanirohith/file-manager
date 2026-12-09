package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Test

class NaturalSortTest {
    private fun sorted(vararg names: String) = names.toList().sortedWith(NaturalSort.comparator)

    @Test fun pageTenComesAfterPageTwo() {
        assertEquals(listOf("page1.jpg", "page2.jpg", "page10.jpg"), sorted("page10.jpg", "page2.jpg", "page1.jpg"))
    }

    @Test fun leadingZerosAndMixedCase() {
        assertEquals(listOf("img_001.jpg", "img_2.jpg", "IMG_10.jpg"), sorted("IMG_10.jpg", "img_2.jpg", "img_001.jpg"))
    }

    @Test fun foldersSortByComponent() {
        assertEquals(
            listOf("ch1/p1.png", "ch1/p2.png", "ch2/p1.png", "ch10/p1.png"),
            sorted("ch10/p1.png", "ch2/p1.png", "ch1/p2.png", "ch1/p1.png")
        )
    }

    @Test fun veryLongDigitRunsDoNotOverflow() {
        assertEquals(listOf("a99999999999999999999", "a100000000000000000000"), sorted("a100000000000000000000", "a99999999999999999999"))
    }

    @Test fun orderIsTotalAndStable() {
        assertEquals(sorted("A", "a"), sorted("a", "A")) // same result whatever the input order
        val same = listOf("x01", "x1")
        assertEquals(same.sortedWith(NaturalSort.comparator), same.reversed().sortedWith(NaturalSort.comparator))
    }

    @Test fun comicPagesFilterAndOrder() {
        val names = listOf("__MACOSX/._1.jpg", "10.jpg", "ComicInfo.xml", "2.jpg", "1.jpg", "sub/", "Thumbs.db", ".hidden.jpg")
        assertEquals(listOf("1.jpg", "2.jpg", "10.jpg"), NaturalSort.comicPages(names))
    }
}
