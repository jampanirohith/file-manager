package com.filemanager.app

import com.filemanager.app.fm.DriveHelp
import com.filemanager.app.fm.HomeStorageLayout
import com.filemanager.app.fm.WidthCap
import com.filemanager.app.hub.DriveAccounts
import com.filemanager.app.hub.Diag
import com.filemanager.app.hub.NsdDirectory
import com.filemanager.app.storage.AndroidFolderRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Inet4Address

/** Tests for the pieces added in 3.2: the Android folder rule, Drive help and error text, width cap, diagnostics, LAN addresses. */
class FileManager32Test {

    // ---- Android/data and Android/obb --------------------------------------------------------------------

    private val own = "com.filemanager.app"

    @Test fun androidDataAndObbAreRestrictedFromAndroid11() {
        assertTrue(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/data", 30, own))
        assertTrue(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/obb", 34, own))
        assertTrue(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/data/com.other.app/files", 33, own))
        assertTrue(AndroidFolderRule.isRestricted("/sdcard/Android/data", 35, own))
        assertTrue(AndroidFolderRule.isRestricted("/storage/1A2B-3C4D/Android/obb/com.game", 31, own))
    }

    @Test fun nothingIsRestrictedBeforeAndroid11() {
        assertFalse(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/data", 29, own))
        assertFalse(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/obb", 28, own))
    }

    @Test fun theAppsOwnFolderAndOtherFoldersStayOpen() {
        assertFalse(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/data/$own", 34, own))
        assertFalse(AndroidFolderRule.isRestricted("/storage/emulated/0/Android/data/$own/files/x", 34, own))
        assertFalse("Android itself lists data, obb and media", AndroidFolderRule.isRestricted("/storage/emulated/0/Android", 34, own))
        assertFalse("media is open with all files access", AndroidFolderRule.isRestricted("/storage/emulated/0/Android/media/com.x", 34, own))
        assertFalse("a user folder that happens to be called Android", AndroidFolderRule.isRestricted("/storage/emulated/0/Backup/Android/data", 34, own))
        assertFalse(AndroidFolderRule.isRestricted("/storage/emulated/0/Download", 34, own))
        assertFalse(AndroidFolderRule.isRestricted("", 34, own))
    }

    @Test fun theDocumentIdPointsAtTheRightVolume() {
        assertEquals("primary:Android/data", AndroidFolderRule.documentId("/storage/emulated/0/Android/data"))
        assertEquals("primary:Android/obb", AndroidFolderRule.documentId("/sdcard/Android/obb/com.game/x"))
        assertEquals("1A2B-3C4D:Android/data", AndroidFolderRule.documentId("/storage/1A2B-3C4D/Android/data/com.x"))
        assertNull(AndroidFolderRule.documentId("/data/local/tmp"))
    }

    // ---- Drive help --------------------------------------------------------------------------------------

    @Test fun fingerprintsArePrintedTheWayGoogleCloudConsoleExpectsThem() {
        assertEquals("A9:99:3E:36:47:06:81:6A:BA:3E:25:71:78:50:C2:6C:9C:D0:D8:9D", DriveHelp.fingerprint("abc".toByteArray(), "SHA-1"))
        assertEquals("00:0F:A0", DriveHelp.colonHex(byteArrayOf(0x00, 0x0F, 0xA0.toByte())))
    }

    @Test fun theHelpTextNamesThePackageAndEveryKey() {
        val text = DriveHelp.text(own, listOf("AA:BB", "CC:DD"))
        assertTrue(text.contains(own)); assertTrue(text.contains("AA:BB")); assertTrue(text.contains("CC:DD"))
        assertTrue("explains that more than one key needs registering", text.contains("register each"))
        assertTrue("says what to do when Android won't tell the key", DriveHelp.text(own, emptyList()).contains("signingReport"))
    }

    @Test fun driveErrorsSayWhatToDoAndKeepTheCode() {
        assertTrue(DriveAccounts.explainCode(10, "").contains("(code 10)"))
        assertTrue(DriveAccounts.explainCode(10, "").contains("Drive sign-in help"))
        assertTrue("an old-style message with the code in the text", DriveAccounts.explainCode(null, "10: Developer console is not set up correctly").contains("(code 10)"))
        assertTrue(DriveAccounts.explainCode(7, "").contains("Couldn't reach Google"))
        assertEquals("Sign-in was cancelled", DriveAccounts.explainCode(16, ""))
        assertEquals("Sign-in was cancelled", DriveAccounts.explainCode(12501, ""))
        assertTrue(DriveAccounts.explainCode(8, "INTERNAL_ERROR").contains("(code 8)"))
        assertEquals("Google sign-in failed", DriveAccounts.explainCode(null, ""))
    }

    // ---- Width cap, diagnostics, addresses ---------------------------------------------------------------

    @Test fun contentIsCentredOnlyWhenTheWindowIsWiderThanTheCap() {
        assertEquals(0, WidthCap.side(1080, 1800))
        assertEquals(0, WidthCap.side(1800, 1800))
        assertEquals(500, WidthCap.side(2800, 1800))
        assertEquals(0, WidthCap.side(0, 1800))
    }

    @Test fun diagnosticsKeepTheNewestLinesAndShowTheCause() {
        Diag.clear()
        repeat(300) { Diag.log("test", "line $it") }
        val lines = Diag.lines()
        assertEquals(250, lines.size)
        assertTrue(lines.last().endsWith("line 299"))
        assertFalse(lines.any { it.endsWith("line 10") })
        Diag.clear()
        Diag.log("drive", "failed", java.io.IOException("no route", IllegalStateException("inner")))
        val line = Diag.lines().single()
        assertTrue(line, line.contains("IOException: no route") && line.contains("IllegalStateException: inner"))
        Diag.clear()
        assertTrue(Diag.lines().isEmpty())
    }

    @Test fun lanAddressesIncludePrivateRangesAndCarrierGradeNat() {
        fun ip(s: String) = InetAddress.getByName(s) as Inet4Address
        assertTrue(NsdDirectory.isLanAddress(ip("192.168.1.5")))
        assertTrue(NsdDirectory.isLanAddress(ip("10.0.0.7")))
        assertTrue(NsdDirectory.isLanAddress(ip("172.20.1.1")))
        assertTrue("some hotspots and routers hand out 100.64/10", NsdDirectory.isLanAddress(ip("100.72.3.4")))
        assertFalse(NsdDirectory.isLanAddress(ip("100.128.0.1")))
        assertFalse(NsdDirectory.isLanAddress(ip("127.0.0.1")))
        assertFalse(NsdDirectory.isLanAddress(ip("169.254.10.10")))
        assertFalse(NsdDirectory.isLanAddress(ip("8.8.8.8")))
    }

    // ---- Source checks: the faults that made Drive and devices fail silently ------------------------------

    private val pkgDir get() = listOf("src/main/java/com/filemanager/app", "app/src/main/java/com/filemanager/app").map(::File).first { it.exists() }
    private fun source(relative: String) = File(pkgDir, relative).readText()

    @Test fun googleDriveDoesNotWaitForTheDeviceHub() {
        val services = source("fm/AppServices.kt")
        val ensureHub = services.substringAfter("fun ensureHub()").substringBefore("private fun defaultDeviceName")
        assertFalse("drive.restore() must not live inside ensureHub()", ensureHub.contains("drive.restore()"))
        assertTrue("saved accounts are restored when the services are created", services.contains("init { try { drive.restore() }"))
        val activity = source("fm/DriveSignInActivity.kt")
        assertFalse("adding an account must not go through the hub", activity.substringAfter("private fun added").substringBefore("private fun failed").contains("ensureHub"))
    }

    @Test fun backgroundTasksNeverFailSilently() {
        val services = source("fm/AppServices.kt")
        val inBackground = services.lineSequence().first { it.contains("fun inBackground") }
        assertFalse("an exception must be recorded, not dropped", inBackground.contains("catch (_: Exception) { }"))
        assertTrue(inBackground.contains("Diag.log"))
    }

    @Test fun theAccountIsReadFromDriveBecauseGoogleDoesNotNameIt() {
        val s = source("hub/GoogleDrive.kt")
        assertTrue(s.contains("DriveApi({ token }).about().email"))
        assertFalse("3.0 stopped here whenever Google gave no name", s.substringAfter("object DriveSignIn").contains("Google did not say which account was chosen"))
    }

    @Test fun homeHasOneAddStorageButtonAndNoSeparateAddCards() {
        val cards = source("fm/ExtraCards.kt")
        assertFalse(cards.contains("\"drive-add\"")); assertFalse(cards.contains("\"add-device\""))
        val home = source("fm/HomeScreen.kt")
        assertTrue(home.contains("fun addStorage()")); assertTrue(home.contains("\"Add storage\""))
    }

    @Test fun homePutsOnlyTheDeviceAndOneRemovableVolumeInTheFirstRow() {
        val none = HomeStorageLayout.topRow("phone", emptyList<String>())
        assertEquals("phone" to null, none)
        val sd = HomeStorageLayout.topRow("phone", listOf("sd", "usb"))
        assertEquals("phone" to "sd", sd)
        assertEquals(listOf("usb"), HomeStorageLayout.below(listOf("sd", "usb")))
        assertEquals("one card to a row below the first row", listOf(listOf("a"), listOf("b"), listOf("c")), HomeStorageLayout.rows(listOf("a", "b", "c")))
        assertEquals(emptyList<List<String>>(), HomeStorageLayout.rows(emptyList<String>()))
    }
}
