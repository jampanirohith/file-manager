package com.personalserver.app.pdf

import com.personalserver.app.ByteArrayPdfSource
import com.personalserver.app.PdfOutlineReader
import com.personalserver.app.PdfOutlineResult
import com.personalserver.app.util.StatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PdfBookmarksTest {
    private fun bm(page: Int, y: Float = 0f, label: String = "", at: Long = 1L) = PdfBookmark(page, y, label, at)

    @Test fun bookmarksRoundTripInPageOrder() {
        val list = listOf(bm(9, 0.5f, "Late"), bm(2, 0.25f, "Early"), bm(2, 0.9f, "Same page, lower"))
        val back = PdfBookmarks.decode(PdfBookmarks.encode(list))
        assertEquals(3, back.size)
        assertEquals(listOf(2 to "Early", 2 to "Same page, lower", 9 to "Late"), PdfBookmarks.decode(PdfBookmarks.encode(list)).map { it.page to it.label }.sortedBy { it.first })
        assertEquals(0.25f, back[0].yFraction, 0.0001f)
    }

    @Test fun aLabelWithTabsAndNewlinesDoesNotBreakTheLineFormat() {
        val back = PdfBookmarks.decode(PdfBookmarks.encode(listOf(bm(1, 0.1f, "a\tb\nc\r\nd"), bm(2, 0.2f, "next"))))
        assertEquals(2, back.size)
        assertEquals("a b c  d", back[0].label); assertEquals("next", back[1].label)
    }

    @Test fun aLongLabelIsCutAndTitleFallsBackToThePageNumber() {
        assertEquals(PdfBookmarks.MAX_LABEL, PdfBookmarks.decode(PdfBookmarks.encode(listOf(bm(0, 0f, "x".repeat(500)))))[0].label.length)
        assertEquals("Page 5", bm(4).title()); assertEquals("Page 1", bm(0, 0f, "   ").title()); assertEquals("Intro", bm(0, 0f, "Intro").title())
    }

    @Test fun damagedLinesAreSkippedAndTheRestKept() {
        val text = listOf("3\t0.5000\t10\tGood", "garbage", "x\t0.5\t1\tbad page", "-1\t0.5\t1\tnegative", "4\tNaN\t1\tnan", "5\tInfinity\t1\tinf", "6\t7.5\t1\tclamped", "", "7\t0.1\tnot-a-number\tkept").joinToString("\n")
        val back = PdfBookmarks.decode(text)
        assertEquals(listOf(3, 6, 7), back.map { it.page })
        assertEquals(1f, back[1].yFraction, 0f); assertEquals(0L, back[2].createdAt)
    }

    @Test fun nothingOrBlankDecodesToNothing() {
        assertTrue(PdfBookmarks.decode(null).isEmpty()); assertTrue(PdfBookmarks.decode("").isEmpty()); assertTrue(PdfBookmarks.decode("  \n ").isEmpty())
        assertEquals("", PdfBookmarks.encode(emptyList()))
    }

    @Test fun thereIsAHardLimitBothWays() {
        val many = (0 until PdfBookmarks.MAX + 50).map { bm(it) }
        assertEquals(PdfBookmarks.MAX, PdfBookmarks.decode(PdfBookmarks.encode(many)).size)
        var list = emptyList<PdfBookmark>()
        for (p in 0 until PdfBookmarks.MAX + 10) list = PdfBookmarks.add(list, bm(p))
        assertEquals(PdfBookmarks.MAX, list.size)
        val flood = (0 until 1000).joinToString("\n") { "$it\t0.1\t1\tx" }
        assertEquals(PdfBookmarks.MAX, PdfBookmarks.decode(flood).size)
    }

    @Test fun markingTheSameSpotTwiceKeepsOneAndANearbySpotCounts() {
        var list = PdfBookmarks.add(emptyList(), bm(3, 0.50f, "first"))
        list = PdfBookmarks.add(list, bm(3, 0.52f, "second"))
        assertEquals(listOf("second"), list.map { it.label })
        list = PdfBookmarks.add(list, bm(3, 0.90f, "far down")); list = PdfBookmarks.add(list, bm(4, 0.50f, "next page"))
        assertEquals(3, list.size)
        assertEquals(listOf(3, 3, 4), list.map { it.page }); assertEquals(listOf(0.52f, 0.90f), list.take(2).map { it.yFraction })
    }

    @Test fun anOutOfRangeHeightIsKeptOnThePage() {
        assertEquals(1f, PdfBookmarks.add(emptyList(), bm(0, 9f)).single().yFraction, 0f)
        assertEquals(0f, PdfBookmarks.add(emptyList(), bm(0, -3f)).single().yFraction, 0f)
    }

    @Test fun removeAndRenameWork() {
        val a = bm(1, 0.1f, "A"); val b = bm(2, 0.1f, "B")
        val list = listOf(a, b)
        assertEquals(listOf("B"), PdfBookmarks.remove(list, a).map { it.label })
        assertEquals(listOf("A"), PdfBookmarks.remove(list, bm(2, 0.12f)).map { it.label })
        val renamed = PdfBookmarks.rename(list, b, "  Chapter\t2 ")
        assertEquals(listOf("A", "Chapter 2"), renamed.map { it.label })
        assertEquals("the one renamed is the one chosen", 2, renamed[1].page)
    }

    @Test fun bookmarksOnAPageAndAfterTheEndOfAShorterFile() {
        val list = listOf(bm(0), bm(0, 0.8f), bm(5), bm(40))
        assertEquals(2, PdfBookmarks.onPage(list, 0).size)
        assertEquals(3, PdfBookmarks.withinPages(list, 10).size)
        assertEquals("unknown length keeps everything", 4, PdfBookmarks.withinPages(list, 0).size)
    }

    // ---- Chapters ----------------------------------------------------------------------------------------------------

    @Test fun theCurrentChapterIsTheLatestOneNotPastThePage() {
        val pages = listOf(0, 0, 3, 3, 8, -1)
        assertEquals(1, PdfOutlineLogic.currentIndex(pages, 2))
        assertEquals(3, PdfOutlineLogic.currentIndex(pages, 3))
        assertEquals(3, PdfOutlineLogic.currentIndex(pages, 7))
        assertEquals(4, PdfOutlineLogic.currentIndex(pages, 100))
        assertEquals(-1, PdfOutlineLogic.currentIndex(listOf(5, 6), 2))
        assertEquals(-1, PdfOutlineLogic.currentIndex(emptyList(), 2))
    }

    @Test fun searchingChaptersIgnoresCaseAndSpacesAndABlankQueryShowsAll() {
        val titles = listOf("1 Introduction", "2 Methods", "3 More methods")
        assertEquals(listOf(1, 2), PdfOutlineLogic.matching(titles, "  METHODS "))
        assertEquals(listOf(0, 1, 2), PdfOutlineLogic.matching(titles, "  "))
        assertTrue(PdfOutlineLogic.matching(titles, "zzz").isEmpty())
    }

    // ---- Where a chapter or a link lands on the page ---------------------------------------------------------------------

    private val a4 = doubleArrayOf(0.0, 0.0, 595.0, 842.0)

    // ---- Chapters that open and close --------------------------------------------------------------------------------------

    /** Preface, Part I (Chapter 1 (Sections 1.1 and 1.2), Chapter 2), Part II (Chapter 3), Appendix. */
    private val depths = listOf(0, 0, 1, 2, 2, 1, 0, 1, 0)
    private val titles = listOf("Preface", "Part I", "Chapter 1", "Section 1.1", "Section 1.2", "Chapter 2", "Part II", "Chapter 3", "Appendix")

    @Test fun aChapterIsAnEntryFollowedByADeeperOne() {
        assertEquals(setOf(1, 2, 6), PdfOutlineLogic.withChildren(depths))
        assertTrue(PdfOutlineLogic.hasChildren(depths, 1)); assertTrue(PdfOutlineLogic.hasChildren(depths, 2))
        for (leaf in listOf(0, 3, 4, 5, 7, 8)) assertFalse("entry $leaf", PdfOutlineLogic.hasChildren(depths, leaf))
        assertFalse(PdfOutlineLogic.hasChildren(depths, -1)); assertFalse(PdfOutlineLogic.hasChildren(depths, 99))
        assertFalse(PdfOutlineLogic.hasChildren(emptyList(), 0))
    }

    @Test fun theChaptersAboveAnEntryAreNearestFirst() {
        assertEquals(listOf(2, 1), PdfOutlineLogic.ancestorsOf(depths, 4))
        assertEquals(listOf(1), PdfOutlineLogic.ancestorsOf(depths, 5))
        assertEquals(listOf(6), PdfOutlineLogic.ancestorsOf(depths, 7))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.ancestorsOf(depths, 0))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.ancestorsOf(depths, 8))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.ancestorsOf(depths, -1))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.ancestorsOf(depths, 42))
    }

    @Test fun onlyTheOpenChaptersShowTheirSections() {
        assertEquals(listOf(0, 1, 6, 8), PdfOutlineLogic.visibleIndices(depths, emptySet()))
        assertEquals(listOf(0, 1, 2, 5, 6, 8), PdfOutlineLogic.visibleIndices(depths, setOf(1)))
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 8), PdfOutlineLogic.visibleIndices(depths, setOf(1, 2)))
        assertEquals(depths.indices.toList(), PdfOutlineLogic.visibleIndices(depths, setOf(1, 2, 6)))
    }

    @Test fun closingAChapterHidesItsOpenSectionsAndOpeningItAgainBringsThemBack() {
        // Chapter 1 is open inside Part I; closing Part I hides both, but Chapter 1 is still remembered as open.
        val open = mutableSetOf(1, 2)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 8), PdfOutlineLogic.visibleIndices(depths, open))
        open.remove(1)
        assertEquals(listOf(0, 1, 6, 8), PdfOutlineLogic.visibleIndices(depths, open))
        open.add(1)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 8), PdfOutlineLogic.visibleIndices(depths, open))
    }

    @Test fun anOutlineWithNoChaptersListsEverythingAndAnEmptyOneListsNothing() {
        assertEquals(listOf(0, 1, 2), PdfOutlineLogic.visibleIndices(listOf(0, 0, 0), emptySet()))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.visibleIndices(emptyList(), emptySet()))
        assertEquals(emptySet<Int>(), PdfOutlineLogic.withChildren(emptyList()))
    }

    @Test fun theListStartsClosedExceptForTheChaptersAroundTheCurrentSection() {
        assertEquals(setOf(1, 2), PdfOutlineLogic.initiallyOpen(depths, 4))
        assertEquals(setOf(1), PdfOutlineLogic.initiallyOpen(depths, 5))
        assertEquals(emptySet<Int>(), PdfOutlineLogic.initiallyOpen(depths, 0))
        assertEquals("not reading any chapter yet", emptySet<Int>(), PdfOutlineLogic.initiallyOpen(depths, -1))
        assertEquals(listOf(0, 1, 2, 5, 6, 8), PdfOutlineLogic.visibleIndices(depths, PdfOutlineLogic.initiallyOpen(depths, 5)))
    }

    @Test fun aBookWrappedInOneEntryDoesNotOpenAsASingleClosedRow() {
        assertEquals(setOf(0), PdfOutlineLogic.initiallyOpen(listOf(0, 1, 1, 2, 1), -1))
        assertEquals(listOf(0, 1, 2, 4), PdfOutlineLogic.visibleIndices(listOf(0, 1, 1, 2, 1), setOf(0)))
        assertEquals("a wrapper holding one more chapter opens down to its first level of sections", setOf(0), PdfOutlineLogic.initiallyOpen(listOf(0, 1, 2), -1))
        assertEquals("a lone entry with nothing in it has nothing to open", emptySet<Int>(), PdfOutlineLogic.initiallyOpen(listOf(0), -1))
        assertEquals(emptySet<Int>(), PdfOutlineLogic.initiallyOpen(emptyList(), -1))
    }

    @Test fun aSearchShowsEachMatchWithTheChaptersAroundItInDocumentOrder() {
        assertEquals(listOf(1, 2, 4), PdfOutlineLogic.searchResults(titles, depths, "1.2"))
        assertEquals(listOf(1, 2, 5, 6, 7), PdfOutlineLogic.searchResults(titles, depths, "  CHAPTER "))
        assertEquals(listOf(8), PdfOutlineLogic.searchResults(titles, depths, "append"))
        assertEquals(emptyList<Int>(), PdfOutlineLogic.searchResults(titles, depths, "zzz"))
        assertEquals(titles.indices.toList(), PdfOutlineLogic.searchResults(titles, depths, "   "))
    }

    @Test fun aBookmarkSaysWhereItIsWithoutRepeatingItsOwnTitle() {
        assertEquals("Intro", PdfOutlineLogic.bookmarkDetail("", 4, "Intro"))
        assertNull(PdfOutlineLogic.bookmarkDetail("", 4, null))
        assertNull(PdfOutlineLogic.bookmarkDetail("   ", 4, "  "))
        assertEquals("Page 5 | Intro", PdfOutlineLogic.bookmarkDetail("My note", 4, "Intro"))
        assertEquals("Page 5", PdfOutlineLogic.bookmarkDetail("My note", 4, null))
    }

    @Test fun theContentsWindowIsATreeWithNoExplanationsAndThePdfMenuHasNoMoreStep() {
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
        val main = File(dir, "src/main/java/com/personalserver/app")
        val dialog = File(main, "PdfNavigationDialog.kt").readText()
        assertTrue(dialog.contains("PdfOutlineLogic.visibleIndices(depths, open)"))
        assertTrue(dialog.contains("PdfOutlineLogic.initiallyOpen("))
        assertTrue(dialog.contains("PdfOutlineLogic.searchResults("))
        assertTrue(dialog.contains("notifyItemRangeInserted") && dialog.contains("notifyItemRangeRemoved"))
        assertFalse("no instructions inside the list", dialog.contains("Press and hold") || dialog.contains("You can still add") || dialog.contains("Tap "))
        assertFalse(dialog.contains("setTitle("))
        val viewer = File(main, "PdfViewerActivity.kt").readText()
        assertFalse("contents and bookmarks are in the menu itself", viewer.contains("\"More…\"") || viewer.contains("private fun showMore("))
        for (row in listOf("Contents and bookmarks", "Print")) assertTrue(row, viewer.contains("\"$row\""))
        for (row in listOf("Bookmark this page", "Remove bookmark", "Go to page…")) assertFalse("$row is not a menu row any more", viewer.contains("\"$row\""))
        assertFalse("the page prompt is gone", File(main, "PdfContents.kt").readText().contains("fun askPage"))
        assertTrue("a bookmark is added from the Bookmarks tab", dialog.contains("Bookmark page "))
        assertFalse("no counts or hints under the rows", viewer.contains("None yet") || viewer.contains(" saved\""))
    }

    @Test fun aPointNearTheTopOfAPageIsNearZeroAndNearTheBottomIsNearOne() {
        assertEquals(0f, PdfDestinationMath.downFraction(a4, 0, 10.0, 842.0), 0.0001f)
        assertEquals(0.5f, PdfDestinationMath.downFraction(a4, 0, 10.0, 421.0), 0.0001f)
        assertEquals(1f, PdfDestinationMath.downFraction(a4, 0, 10.0, 0.0), 0.0001f)
        assertEquals("outside the page is clamped", 1f, PdfDestinationMath.downFraction(a4, 0, 10.0, -500.0), 0f)
        assertEquals(0f, PdfDestinationMath.downFraction(a4, 0, 10.0, 5000.0), 0f)
    }

    @Test fun aTurnedPageMapsTheSamePointToADifferentHeight() {
        val x = 148.75; val y = 842.0 // a quarter across, at the top edge of the unturned page
        assertEquals(0f, PdfDestinationMath.downFraction(a4, 0, x, y), 0.0001f)
        assertEquals(0.25f, PdfDestinationMath.downFraction(a4, 90, x, y), 0.0001f)
        assertEquals(1f, PdfDestinationMath.downFraction(a4, 180, x, y), 0.0001f)
        assertEquals(0.75f, PdfDestinationMath.downFraction(a4, 270, x, y), 0.0001f)
        assertEquals("a rotation of -90 is 270", PdfDestinationMath.downFraction(a4, 270, x, y), PdfDestinationMath.downFraction(a4, -90, x, y), 0f)
        assertEquals("450 is 90", PdfDestinationMath.downFraction(a4, 90, x, y), PdfDestinationMath.downFraction(a4, 450, x, y), 0f)
    }

    @Test fun aPageBoxNotStartingAtZeroAndADegenerateBoxAreHandled() {
        val box = doubleArrayOf(100.0, 200.0, 400.0, 600.0)
        assertEquals(0f, PdfDestinationMath.downFraction(box, 0, 150.0, 600.0), 0.0001f)
        assertEquals(1f, PdfDestinationMath.downFraction(box, 0, 150.0, 200.0), 0.0001f)
        assertEquals(0f, PdfDestinationMath.downFraction(doubleArrayOf(0.0, 0.0, 0.0, 0.0), 0, 1.0, 1.0), 0f)
    }

    @Test fun aDestinationWithoutAHeightGoesToTheTopAndOneWithAHeightLeavesTheHeadingInView() {
        assertEquals(0f, PdfDestinationMath.scrollFraction(PdfDestination(3, null, null), a4, 0), 0f)
        assertEquals(0f, PdfDestinationMath.scrollFraction(PdfDestination(3, 0.0, 842.0), a4, 0), 0f)
        val f = PdfDestinationMath.scrollFraction(PdfDestination(3, 0.0, 421.0), a4, 0)
        assertTrue(f > 0.48f && f < 0.5f)
    }

    // ---- The real files ----------------------------------------------------------------------------------------------

    private fun bytes(name: String) = javaClass.getResourceAsStream("/pdf/$name")!!.use { it.readBytes() }

    @Test fun everyChapterOfTheTestFilesPointsInsideItsPage() {
        for (name in listOf("mixed-outline.pdf", "compressed-outline.pdf", "linearized-outline.pdf", "latex-hyperref.pdf")) {
            val r = PdfOutlineReader.read(ByteArrayPdfSource(bytes(name)))
            assertTrue(name, r is PdfOutlineResult.Ready)
            val ready = r as PdfOutlineResult.Ready
            assertTrue(name, ready.entries.isNotEmpty())
            for (e in ready.entries) {
                assertTrue("$name '${e.title}' page ${e.pageIndex}", e.pageIndex in 0 until maxOf(ready.info.pageCount, 1))
                assertTrue("$name '${e.title}' y ${e.yFraction}", e.yFraction in 0f..1f)
            }
        }
    }

    @Test fun everyLinkOfTheTestFileHasAHeightInsideTheTargetPage() {
        val c = PdfContent.open(bytes("text-basic.pdf"))!!
        val internal = c.pageLinks(1).first { it.pageIndex >= 0 }
        assertTrue(internal.yFraction in 0f..1f)
    }

    // ---- Where bookmarks are kept ------------------------------------------------------------------------------------------

    @Test fun theKeyOfAReadersBookmarksIsNeverTakenForAnOldDocumentsPositionAndForgotten() {
        val hash = "a".repeat(64)
        assertNull(StatePolicy.documentHash("pdf_bookmarks_${hash}_v1"))
        assertEquals(hash, StatePolicy.documentHash("pdf_page_$hash"))
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
        val store = File(dir, "src/main/java/com/personalserver/app/ViewerStateStore.kt").readText()
        assertTrue(store.contains("\"pdf_bookmarks_\${keyFor(uri)}_v1\""))
        assertFalse(store.substringAfter("fun bookmarkKey").substringBefore("\n").contains("documentHash"))
    }
}
