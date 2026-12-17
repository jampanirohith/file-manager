package com.filemanager.app

import com.filemanager.app.fm.DriveHelp
import com.filemanager.app.hub.DriveAccounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tests for 3.3: the Drive "not registered" answers, leftover files from older versions, sharing at pairing, and the Home grid. */
class FileManager33Test {

    // ---- Drive: both ways Google says "this app is not registered" -------------------------------------------

    @Test fun codeEightUnregisteredOnApiConsoleIsTheSetupProblem() {
        val text = DriveAccounts.explainCode(8, "8: [8] Unknown error [status=UNREGISTERED_ON_API_CONSOLE].")
        assertTrue(text, DriveAccounts.needsSetup(text))
        assertTrue(text, text.contains("(code 8)"))
        assertTrue(DriveAccounts.isUnregistered(8, "8: [8] Unknown error [status=UNREGISTERED_ON_API_CONSOLE]."))
    }

    @Test fun codeTenStillMeansTheSameThing() {
        val text = DriveAccounts.explainCode(10, "")
        assertTrue(DriveAccounts.needsSetup(text)); assertTrue(text.contains("(code 10)"))
        assertTrue(DriveAccounts.needsSetup(DriveAccounts.explainCode(null, "10: Developer console is not set up correctly")))
    }

    @Test fun otherGoogleErrorsDoNotSendThePersonToTheSetupHelp() {
        assertFalse(DriveAccounts.needsSetup(DriveAccounts.explainCode(8, "INTERNAL_ERROR")))
        assertFalse(DriveAccounts.needsSetup(DriveAccounts.explainCode(7, "")))
        assertFalse(DriveAccounts.needsSetup(DriveAccounts.explainCode(16, "")))
        assertFalse(DriveAccounts.needsSetup(DriveAccounts.explainCode(17, "")))
    }

    @Test fun theHelpNamesBothGoogleMessages() {
        val text = DriveHelp.text("com.filemanager.app", listOf("AA:BB"))
        assertTrue(text.contains("UNREGISTERED_ON_API_CONSOLE")); assertTrue(text.contains("DEVELOPER_ERROR")); assertTrue(text.contains("AA:BB"))
    }

    // ---- Leftover files of older versions -----------------------------------------------------------------

    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()

    @Test fun theSourceTreeHasNoNightQualifiedResources() {
        // The app always runs in night mode, so any res/values-night file would override the real palette.
        assertFalse(File(appDir, "src/main/res/values-night").exists())
    }

    @Test fun theBuildRemovesLeftoversFromOlderVersions() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        assertTrue(gradle.contains("removeObsoleteFiles"))
        assertTrue(gradle.contains("src/main/res/values-night/colors.xml"))
        assertTrue(gradle.contains("src/main/res/values-night/themes.xml"))
        assertTrue("it must run before resources are merged", gradle.contains("name.endsWith(\"Resources\")"))
    }

    @Test fun aStalePaletteIsReportedInDiagnostics() {
        assertTrue(source("UvTheme.kt").contains("fun looksStale"))
        assertTrue(source("fm/DiagReport.kt").contains("looksStale"))
    }

    @Test fun theShippedPaletteIsTheOneTheCodeExpects() {
        val colors = File(appDir, "src/main/res/values/colors.xml").readText()
        fun value(name: String) = Regex("name=\"$name\">(#[0-9A-Fa-f]{6,8})<").find(colors)!!.groupValues[1].uppercase()
        assertEquals("#0DDC96", value("uv_primary")); assertEquals("#00281A", value("uv_on_primary"))
        assertEquals("#1A1A1A", value("uv_surface_raised")); assertEquals("#000000", value("uv_surface"))
    }

    // ---- Pairing asks about sharing -------------------------------------------------------------------------

    @Test fun pairingAsksEachPhoneWhetherTheOtherMayBrowseIt() {
        val pair = source("fm/PairActivity.kt")
        assertEquals("both the phone that shows the code and the phone that scans it ask", 2, Regex("SharingSetup\\.ask\\(").findAll(pair).count())
        assertTrue(source("fm/SharingSetup.kt").contains("available = true"))
    }

    @Test fun aPhoneThatIsNotSharingAnswersFileRequestsInsteadOfStayingSilent() {
        val hub = source("hub/DeviceHub.kt")
        assertTrue(hub.contains("SharingOffHandler"))
        assertTrue(source("device/RemoteDeviceProvider.kt").contains("RemoteErrors.explain"))
        assertTrue(source("fm/BrowseScreen.kt").contains("That device isn't sharing its files"))
    }

    // ---- Dialog buttons and the Home grid -----------------------------------------------------------------------

    @Test fun dialogButtonsAreTintedNotLeftToThePlatformTheme() {
        val dialogs = source("fm/FmDialogs.kt")
        assertTrue(dialogs.contains("fun tint("))
        assertTrue("notice() and report() tint their buttons", Regex("tint\\(").findAll(dialogs).count() >= 4)
    }

    @Test fun homeUsesOneGridAndNoEmptyHalfSlot() {
        val home = source("fm/HomeScreen.kt")
        assertFalse("no empty place is left beside a lone card", home.contains("private fun slot("))
        for (c in listOf("GUTTER = 16", "GAP = 8", "RADIUS = 16", "CARD_HEIGHT = 100", "TILE_HEIGHT = 84", "HOME_MAX_DP = 600")) assertTrue(c, home.contains("const val $c"))
        assertFalse("no corner radius other than the shared one", Regex("ViewerUi\\.glass\\(activity, (?!RADIUS)\\d+,").containsMatchIn(home))
        assertFalse("no hard-coded tile or card height", home.contains("dp(108)") || home.contains("dp(136)"))
    }

    @Test fun aSyncUnderAMinuteAgoIsJustNowNotZeroMinutes() {
        assertTrue(com.filemanager.app.fm.SyncText.isJustNow(1_000, 30_000))
        assertTrue(com.filemanager.app.fm.SyncText.isJustNow(0, 59_999))
        assertFalse(com.filemanager.app.fm.SyncText.isJustNow(0, 60_000))
        assertTrue(source("fm/ExtraCards.kt").contains("SyncText.isJustNow"))
    }

    @Test fun browseLinesItsBarsUpWithItsCentredList() {
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("WidthCap.install(view, row)"))
        val line = browse.lines().first { it.contains("WidthCap.install(view, row)") }
        for (bar in listOf("normalRow", "selectionRow", "searchRow", "crumbRow", "scopeRow", "infoRow")) assertTrue(bar, line.contains(bar))
    }
}
