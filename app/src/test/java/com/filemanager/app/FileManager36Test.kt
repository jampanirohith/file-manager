package com.filemanager.app

import com.filemanager.app.drive.DriveProvider
import com.filemanager.app.fm.CategoryRepository
import com.filemanager.app.fm.HomeStorageLayout
import com.filemanager.app.storage.PathUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.util.Locale

/**
 * Tests for 3.6, the final build. Screens cannot be started on the JVM, so alongside the pure pieces (menu placement, the Home grid,
 * path arithmetic, the image window) these pin the decisions that are visible in the source.
 */
class FileManager36Test {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private fun allSources() = pkgDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    // ---- Version and clean-up ------------------------------------------------------------------------------------

    @Test fun theVersionIsAtLeast36() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        val code = Regex("versionCode = (\\d+)").find(gradle)!!.groupValues[1].toInt()
        assertTrue("3.6 was build 18; later builds only go up", code >= 18)
        assertTrue(Regex("versionName = \"\\d+\\.\\d+\"").containsMatchIn(gradle))
        assertTrue(gradle.contains("applicationId = \"com.filemanager.app\""))
    }

    @Test fun theDriveHelpIsGoneEverywhere() {
        assertFalse(File(pkgDir, "fm/DriveHelp.kt").exists())
        for (f in allSources()) {
            val text = f.readText()
            assertFalse("${f.name} still mentions the Drive sign-in help", text.contains("Drive sign-in help") || text.contains("DriveHelp"))
        }
    }

    @Test fun theSigningFactsStayForDiagnostics() {
        assertTrue(source("fm/SigningInfo.kt").contains("fun fingerprint("))
        assertTrue(source("fm/DiagReport.kt").contains("SigningInfo"))
    }

    // ---- Font ------------------------------------------------------------------------------------------------------

    @Test fun oneTypefaceFamilyWithFiveWeightsShipsWithItsLicense() {
        val res = File(appDir, "src/main/res/font")
        for (w in listOf("light", "regular", "medium", "semibold", "bold")) assertTrue("uv_sans_$w.ttf", File(res, "uv_sans_$w.ttf").length() > 10_000)
        val family = File(res, "uv_sans.xml").readText()
        for (w in listOf(300, 400, 500, 600, 700)) assertTrue(family.contains("android:fontWeight=\"$w\""))
        val notices = File(appDir, "src/main/res/raw/notices.txt").readText()
        assertTrue("the font's licence is in the app's notices", notices.contains("Plus Jakarta Sans") && notices.contains("Open Font License"))
        assertTrue(source("UvTheme.kt").contains("UvFont.install("))
    }

    @Test fun theLicencesAreReadableInsideTheApp() {
        val s = source("fm/SettingsActivity.kt")
        assertTrue(s.contains("R.raw.notices"))
        assertTrue(s.contains("Open-source licences"))
    }

    @Test fun noViewAsksForAnAndroidSystemSansFamily() {
        val system = Regex("Typeface\\.create\\(\"sans-serif")
        for (f in allSources()) {
            if (f.name == "UvFont.kt") continue
            assertFalse("${f.name} uses a system typeface", system.containsMatchIn(f.readText()))
        }
    }

    // ---- Menus ----------------------------------------------------------------------------------------------------------

    @Test fun aMenuFromTheBottomBarOpensAboveItNeverOverTheBarOrTheGestureArea() {
        val density = 3
        fun dp(v: Int) = v * density
        // A 780 dp tall window; the selection bar's top edge is at 724 dp, its More button ends at 780 dp.
        val r = MenuPlacement.placeAbove(anchorBottom = dp(780), clearTop = dp(724), visibleTop = dp(24), measuredHeight = dp(300), bottomPad = dp(5), gap = dp(6), margin = dp(8), minHeight = dp(160))
        assertEquals(dp(300), r.popupHeight)
        assertTrue("the card ends above the bar", r.cardTop + r.popupHeight <= dp(724))
        assertTrue("and starts below the status bar", r.cardTop >= dp(24))
    }

    @Test fun aTallMenuAboveTheBarIsCappedAndScrollsInsteadOfRunningUnderTheStatusBar() {
        val density = 3
        fun dp(v: Int) = v * density
        val r = MenuPlacement.placeAbove(dp(360), dp(304), visibleTop = dp(24), measuredHeight = dp(700), bottomPad = dp(5), gap = dp(6), margin = dp(8), minHeight = dp(160))
        assertTrue("card top ${r.cardTop} stays below the top edge", r.cardTop >= dp(24))
        assertTrue(r.popupHeight < dp(700))
    }

    @Test fun aTinyWindowStillShowsAFewRows() {
        val r = MenuPlacement.placeAbove(300, 280, visibleTop = 200, measuredHeight = 900, bottomPad = 5, gap = 6, margin = 8, minHeight = 160)
        assertEquals(160, r.popupHeight)
    }

    @Test fun theSelectionMoreMenuIsAnchoredToTheMoreButtonAndClearsTheBar() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("clear = selectBar"))
        val ui = source("ViewerUi.kt")
        assertTrue(ui.contains("MenuPlacement.placeAbove("))
    }

    // ---- Home --------------------------------------------------------------------------------------------------------------

    @Test fun homeStorageCardsFillRowsOfTheColumnsTheWindowHas() {
        val cards = listOf("a", "b", "c", "d", "e")
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d"), listOf("e")), HomeStorageLayout.rows(cards))
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d"), listOf("e")), HomeStorageLayout.rows(cards, 2))
        assertEquals(listOf(listOf("a", "b", "c", "d", "e")), HomeStorageLayout.rows(cards, 9))
        assertEquals(5, HomeStorageLayout.rows(cards, 0).size)
        assertTrue(HomeStorageLayout.rows(emptyList<String>(), 3).isEmpty())
    }

    @Test fun homeRearrangesForTheWindowItIsInNotTheScreen() {
        val s = source("fm/HomeScreen.kt")
        assertTrue(s.contains("enum class Size("))
        assertTrue(s.contains("fun relayoutForSize()"))
        assertFalse("Home never reads the display width", s.contains("displayMetrics.widthPixels"))
    }

    @Test fun theTabsMoveToARailWhenTheWindowIsWideOrShort() {
        val s = source("fm/FileManagerActivity.kt")
        assertTrue(s.contains("private fun isWide()"))
        assertTrue(s.contains("override fun onConfigurationChanged("))
        assertTrue(s.contains("RAIL_SHORT_MIN_DP"))
        assertTrue("the open tab sits in a pill", s.contains("item.pill.background"))
    }

    // ---- Opening a storage -------------------------------------------------------------------------------------------------

    @Test fun aHomeCardOpensItsOwnStorageOrSaysWhyItCannot() {
        val s = source("fm/FileManagerActivity.kt")
        val go = s.substring(s.indexOf("private fun go("), s.indexOf("private val extraActions"))
        assertTrue("the storage must exist before Browse is shown", go.indexOf("registry.get(storageId) == null") in 0 until go.indexOf("showBrowse()"))
        assertTrue(go.contains("isn't available right now"))
        assertTrue("Browse opens the folder after it is shown", go.indexOf("showBrowse()") < go.indexOf("browse.openFolder(storageId)"))
    }

    @Test fun aDriveCardAndItsProviderUseTheSameIdWhateverTheCapitalLetters() {
        assertEquals("drive:me@gmail.com", DriveProvider.idFor("Me@Gmail.com"))
        assertEquals(DriveProvider.idFor("me@gmail.com"), DriveProvider.idFor("ME@GMAIL.COM"))
        assertTrue(source("fm/ExtraCards.kt").contains("DriveProvider.idFor(e)"))
    }

    // ---- Several Google accounts ------------------------------------------------------------------------------------------

    @Test fun everyGoogleAccountIsShownByItsAddress() {
        assertTrue(source("drive/DriveProvider.kt").contains("override val label: String = account"))
        assertTrue(source("fm/ExtraCards.kt").contains("status = \"Google Drive\""))
        assertTrue(source("fm/BrowseScreen.kt").contains("LocationKind.DRIVE -> \"Google Drive\""))
    }

    @Test fun addingAnotherAccountAsksWhichOneInsteadOfReusingTheFirst() {
        val g = source("hub/GoogleDrive.kt")
        assertTrue(g.contains("newChooseAccountIntent"))
        assertTrue(g.contains("setAlwaysShowAccountPicker(true)"))
        assertTrue(g.contains("fun has(email: String)"))
        val a = source("fm/DriveSignInActivity.kt")
        assertTrue(a.contains("DriveSignIn.chooserIntent"))
        assertTrue(source("fm/AddStorageDialog.kt").contains("Add another Google account"))
        assertTrue(source("fm/SettingsActivity.kt").contains("Add another Google account"))
    }

    // ---- Saved structure, speed ----------------------------------------------------------------------------------------------

    @Test fun aPathIsInsideARootOnlyAtAFolderBoundary() {
        assertTrue(CategoryRepository.underRoot("/storage/emulated/0/DCIM/a.jpg", "/storage/emulated/0"))
        assertTrue(CategoryRepository.underRoot("/storage/emulated/0", "/storage/emulated/0"))
        assertTrue(CategoryRepository.underRoot("/storage/emulated/0/a", "/storage/emulated/0/"))
        assertFalse(CategoryRepository.underRoot("/storage/emulated/01/a.jpg", "/storage/emulated/0"))
        assertFalse(CategoryRepository.underRoot("/sdcard/a", ""))
    }

    @Test fun theImageWindowKeepsTheOpenedPictureInsideIt() {
        assertEquals(0 to 40, com.filemanager.app.CollectionPolicy.window(40, 12))
        val (from, to) = com.filemanager.app.CollectionPolicy.window(1000, 500, 300)
        assertEquals(300, to - from)
        assertTrue(500 in from until to)
        assertEquals(0 to 300, com.filemanager.app.CollectionPolicy.window(1000, 3, 300))
        assertEquals(700 to 1000, com.filemanager.app.CollectionPolicy.window(1000, 999, 300))
    }

    @Test fun datesAreFormattedTheSameWhetherOrNotTheFormatterWasCached() {
        val zone = ZoneId.of("Asia/Calcutta")
        val now = java.time.ZonedDateTime.of(2026, 12, 18, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val earlier = java.time.ZonedDateTime.of(2026, 3, 5, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val old = java.time.ZonedDateTime.of(2024, 3, 5, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        repeat(3) {
            assertEquals("5 March", PathUtil.formatDate(earlier, now, zone, Locale.ENGLISH))
            assertEquals("5 Mar 2024", PathUtil.formatDate(old, now, zone, Locale.ENGLISH))
        }
        assertEquals("", PathUtil.formatDate(0, now, zone, Locale.ENGLISH))
    }

    @Test fun savedViewsAreClearedWithTheTemporaryFiles() {
        val s = source("fm/SettingsActivity.kt")
        assertTrue(s.contains("services.categoryIndex.clear()"))
        assertTrue(s.contains("Saved offline"))
        assertTrue("copies the person saved are removed only by the person", s.contains("Remove all offline copies"))
    }

    // ---- Other devices: opening a file never freezes ------------------------------------------------------------------------

    @Test fun openingARemoteFileNeverRunsOnTheThreadThatListsFolders() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("openPool"))
        assertTrue(s.contains("downloadAndOpen("))
        val c = source("fm/RemoteContentProvider.kt")
        assertTrue(c.contains("authority") || c.contains("AUTHORITY") || c.contains("SUFFIX"))
    }

    @Test fun theImageViewerPreparesTheNeighboursSoAPageTurnNeverShowsABlank() {
        val s = source("ImageViewerActivity.kt")
        assertTrue(s.contains("private fun prefetchNeighbours()"))
        assertTrue(s.contains("previews.get("))
        assertTrue("the next picture slides in beside the finger", s.contains("preparePeek("))
        assertTrue(s.contains("replaceDrawable("))
        assertTrue(s.contains("prefetcher.shutdownNow()"))
        assertFalse("the old fade-out transition is gone", s.contains("private fun slideTo("))
    }

    @Test fun windowSizedLayoutsFollowTheWindowNotTheScreen() {
        assertTrue("the error screen re-measures its text and buttons against the window", source("ViewerUi.kt").contains("right - left - dp(context, 48)"))
        assertTrue(source("fm/TrashActivity.kt").contains("WidthCap.install(root, list)"))
        assertTrue(source("MediaViewerActivity.kt").contains("override fun onConfigurationChanged("))
        assertTrue(source("CbzViewerActivity.kt").contains("override fun onConfigurationChanged("))
    }
}
