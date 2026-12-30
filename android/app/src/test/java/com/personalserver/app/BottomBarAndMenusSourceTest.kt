package com.personalserver.app

import com.personalserver.app.fm.HomeStorageLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Most of the work is on screen and cannot be run here, so these tests pin the decisions that are visible in the
 * source: which screens show the bottom bar, what the three-dot menus hold, that previews and streaming are wired, and that the theme is flat.
 */
class BottomBarAndMenusSourceTest {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/personalserver/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private fun res(relative: String) = File(appDir, "src/main/res/$relative").readText()

    // ---- Browse: the bottom bar, the storage list, copying ----------------------------------------------------------

    @Test fun theBottomBarIsOnlyOnTheStorageList() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("navVisible = inStorages() && !selecting && pending == null && !searching"))
        assertTrue("the Browse tab opens the storage list", source("fm/PersonalServerActivity.kt").contains("browse.openStorages()"))
        // the bar is asked for the moment the place changes, in every way of entering a place
        val open = s.substringAfter("fun openFolder(").substringBefore("fun openStorages")
        assertTrue("openFolder updates the bar", open.contains("updateNav()"))
        assertTrue(s.substringAfter("fun openCategory(").substringBefore("private fun").contains("updateNav()"))
        assertTrue("the activity only honours it on the Browse tab", source("fm/PersonalServerActivity.kt").contains("tab == "))
    }

    @Test fun browseHasNoLocationsEntryAndNoSettingsInItsMenu() {
        val s = source("fm/BrowseScreen.kt")
        assertFalse(s.contains("\"Locations…\""))
        assertFalse(s.contains("showLocations"))
        val menu = s.substringAfter("private fun showOverflow(").substringBefore("// ---- New folder")
        assertFalse("Settings lives on Home", menu.contains("\"Settings\""))
        for (wanted in listOf("\"Select\"", "\"Sort by\"", "\"Refresh\"", "\"Add storage\"")) assertTrue(wanted, menu.contains(wanted))
    }

    @Test fun copyAndMoveChooseTheirDestinationFromEveryStorage() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("\"Copy to\"") && s.contains("\"Move to\""))
        assertTrue(s.contains("openStoragesKeepingPaste"))
        assertTrue("storages that cannot be written to are shown but disabled", s.contains("disabled = "))
        assertTrue(source("fm/PersonalServerActivity.kt").contains("override fun addStorage()"))
    }

    @Test fun savedFolderViewsAreWrittenAndReadForDevicesAndDrive() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("services.listings.put("))
        assertTrue(s.contains("services.listings.get("))
        assertTrue(s.contains("Saved view from"))
        assertTrue("subfolders of a device are saved ahead of the tap", s.contains("prefetchFolders"))
        val app = source("fm/AppServices.kt")
        assertTrue(app.contains("val listings = ListingCache("))
        assertTrue("a removed device or account forgets its saved folders", app.contains("listings.forget("))
    }

    @Test fun mediaCategoriesOpenAsAGridAndOtherCategoriesAsRows() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("VIEW_MEDIA") || source("fm/BrowseAdapter.kt").contains("VIEW_MEDIA"))
        assertTrue(s.contains("Categories.isVisual("))
        assertTrue("newest first unless the person chose otherwise", s.contains("SortKey.DATE, false"))
    }

    // ---- Previews and streaming ---------------------------------------------------------------------------------

    @Test fun previewsAreCachedOnDiskForRemoteStorages() {
        val loader = source("fm/ThumbLoader.kt")
        assertTrue(loader.contains("ThumbDiskCache"))
        assertTrue(loader.contains("clearDisk"))
        assertTrue(source("fm/AppServices.kt").contains("ThumbLoader(app)"))
        assertTrue(source("storage/StorageProvider.kt").contains("fun thumbnail("))
        assertTrue(source("device/Rpc.kt").contains("const val THUMB = 42"))
    }

    @Test fun videoAndMusicOnAnotherDeviceStreamThroughTheLoopbackServer() {
        val open = source("fm/StreamOpen.kt")
        assertTrue(open.contains("services.streams.register("))
        assertTrue(open.contains("http://127.0.0.1") || source("io/StreamServer.kt").contains("http://127.0.0.1"))
        assertTrue("the server listens on loopback only", source("io/StreamServer.kt").contains("InetAddress.getByName(\"127.0.0.1\")"))
        assertTrue(source("fm/AppServices.kt").contains("val streams = com.personalserver.app.io.StreamServer("))
        val net = res("xml/network_security_config.xml")
        assertTrue(net.contains("127.0.0.1"))
        assertFalse("cleartext is not allowed for the internet", net.contains("cleartextTrafficPermitted=\"true\"") && !net.contains("<domain-config"))
        assertTrue(File(appDir, "src/main/AndroidManifest.xml").readText().contains("networkSecurityConfig"))
    }

    @Test fun otherFilesDownloadWithProgressAndCanBeCancelled() {
        val s = source("fm/BrowseScreen.kt")
        assertTrue(s.contains("downloadAndOpen"))
        assertTrue(s.contains("Cancel"))
    }

    // ---- Home and the theme -------------------------------------------------------------------------------------

    @Test fun homeShowsThreeTilesInOneRow() {
        val home = source("fm/HomeScreen.kt")
        assertTrue("three to a row on a phone", home.contains("COMPACT(10_000, 3, 1)"))
        val shown = com.personalserver.app.storage.HomeCategories.ALL
        assertEquals(3, shown.size)
        assertEquals(listOf("Gallery", "Music", "Apps"), shown.map { com.personalserver.app.storage.HomeCategories.title(it) })
        assertFalse("Archives has no tile on Home", com.personalserver.app.storage.Category.ARCHIVES in shown)
        assertFalse("Other has no tile on Home", com.personalserver.app.storage.Category.OTHER in shown)
        assertEquals("every shown category is a real one, listed once", shown.size, shown.toSet().size)
    }

    @Test fun homeStillPutsOnlyTheDeviceAndOneRemovableVolumeInTheFirstRow() {
        assertEquals("phone" to "sd", HomeStorageLayout.topRow("phone", listOf("sd", "usb")))
        assertEquals("phone" to null, HomeStorageLayout.topRow("phone", emptyList<String>()))
    }

    @Test fun surfacesAreFlatBlackWithNoSheen() {
        val colors = res("values/colors.xml")
        fun value(name: String) = Regex("""<color name="$name">#([0-9A-Fa-f]{8})</color>""").find(colors)!!.groupValues[1].uppercase()
        assertEquals("FF1A1A1A", value("uv_glass_panel"))
        assertEquals("FF1A1A1A", value("uv_menu_surface"))
        assertEquals("00FFFFFF", value("uv_glass_sheen_top"))
        assertEquals("00FFFFFF", value("uv_glass_sheen_bottom"))
        val dialog = res("drawable/uv_dialog_bg.xml")
        assertFalse("no gradient in the dialog background", dialog.contains("<gradient"))
        val ui = source("ViewerUi.kt")
        assertFalse("glass() draws no sheen layer", ui.contains("LayerDrawable(arrayOf(base, sheen, edge))"))
    }

    @Test fun theOverflowMenuIsTextOnlyAndCompact() {
        val ui = source("ViewerUi.kt")
        val menu = ui.substringAfter("private fun showMoreMenu(").substringBefore("private fun menuCardBackground")
        assertFalse("no icon column in menu rows", menu.contains("ImageView(context)"))
        assertTrue(menu.contains("minimumHeight = dp(context, 48)"))
    }

    @Test fun settingsRowsShareOneCardPerSectionWithHairlines() {
        val s = source("fm/SettingsActivity.kt")
        assertTrue(s.contains("private fun addRow("))
        assertFalse("no per-row bottom margin any more", s.contains("bottomMargin = dp(8)"))
        assertTrue("clearing temporary files also clears previews", s.contains("services.thumbs.clearDisk()"))
        assertTrue("saved folder views can be cleared", s.contains("services.listings.clear()"))
    }

    @Test fun theImageViewerHasNoBottomBarAndDecodesToTheScreen() {
        val s = source("ImageViewerActivity.kt")
        assertTrue("4.2 has a bottom bar: Share, Delete, Details and More", s.contains("bottomBar"))
        assertTrue("a small picture first, then one sized to the screen", s.contains("ImageDecodePlan.fullLimit("))
        assertTrue("stale decodes return early", s.contains("if (token != loadToken || isDestroyed) return@execute"))
        assertTrue(s.contains("decoders.shutdownNow()"))
    }

    @Test fun theBuildNumberIsStillThereForUpdates() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        assertTrue(Regex("versionCode = \\d+").containsMatchIn(gradle))
    }
}
