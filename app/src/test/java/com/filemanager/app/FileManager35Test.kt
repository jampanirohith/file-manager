package com.filemanager.app

import com.filemanager.app.fm.HomeStorageLayout
import com.filemanager.app.storage.Albums
import com.filemanager.app.storage.Category
import com.filemanager.app.storage.DocTab
import com.filemanager.app.storage.DurationText
import com.filemanager.app.storage.HomeCategories
import com.filemanager.app.storage.SizeGroups
import com.filemanager.app.storage.StorageItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tests for 3.5. The category screens (Photos albums, the Videos grid, Documents tabs, Audio artwork), the app's name and the sync wiring
 * are on screen and cannot be run here, so alongside the pure pieces these pin the decisions that are visible in the source.
 */
class FileManager35Test {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()

    private fun image(path: String, modified: Long, size: Long = 1000L): StorageItem {
        val file = File(path)
        return StorageItem("phone", path, file.parent, file.name, false, size, modified, "image/jpeg", relativePath = path.removePrefix("/storage/emulated/0/"), sourceLabel = "Phone")
    }

    // ---- Name and package ------------------------------------------------------------------------------------------

    @Test fun theAppIsCalledFileManagerEverywhereItIsInstalledFrom() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        assertTrue(gradle.contains("applicationId = \"com.filemanager.app\""))
        assertTrue(gradle.contains("namespace = \"com.filemanager.app\""))
        assertFalse("the old package name is not an application id any more", gradle.contains("com.example.universalviewer\""))
        assertTrue(File(pkgDir, "fm/FileManagerActivity.kt").exists())
        assertFalse("no source directory is left under the old package", File(appDir, "src/main/java/com/example/universalviewer").exists())
        val strings = File(appDir, "src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"app_name\">File Manager</string>"))
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("universalviewer"))
        assertTrue("the app name in the launcher", manifest.contains("@string/app_name"))
        val settings = File(appDir, "../settings.gradle.kts").readText()
        assertTrue(settings.contains("rootProject.name = \"FileManager\""))
    }

    // ---- Home --------------------------------------------------------------------------------------------------------

    @Test fun otherStoragesAreOnePerRowAndHomeLeavesOutArchivesAndOther() {
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), HomeStorageLayout.rows(listOf("a", "b", "c")))
        assertEquals(listOf(Category.IMAGES, Category.VIDEOS, Category.AUDIO, Category.DOCUMENTS, Category.DOWNLOADS, Category.APK), HomeCategories.ALL)
        assertFalse(HomeCategories.ALL.contains(Category.ARCHIVES)); assertFalse(HomeCategories.ALL.contains(Category.OTHER))
        val home = source("fm/HomeScreen.kt")
        assertTrue(home.contains("HomeCategories.ALL"))
        assertTrue("one full-width card per other storage", home.contains("wideCard("))
    }

    // ---- Photos albums, video durations, documents, audio --------------------------------------------------------

    @Test fun photosAreGroupedIntoAlbumsWithCameraAndScreenshotsFirst() {
        val items = listOf(
            image("/storage/emulated/0/WhatsApp/Images/a.jpg", 900), image("/storage/emulated/0/DCIM/Camera/1.jpg", 100), image("/storage/emulated/0/DCIM/Camera/2.jpg", 300),
            image("/storage/emulated/0/Pictures/Screenshots/s.png", 50), image("/storage/emulated/0/Download/d.jpg", 500)
        )
        val albums = Albums.group(items)
        assertEquals(listOf("Camera", "Screenshots", "Images", "Download"), albums.map { it.name })
        assertEquals(2, albums.first().count)
        assertEquals("the newest picture is the cover", "2.jpg", albums.first().cover.name)
        assertEquals(listOf("1.jpg", "2.jpg"), Albums.inFolder(items, albums.first().folder).map { it.name })
    }

    @Test fun aPictureInTheTopOfAStorageIsAnAlbumNamedAfterTheStorage() {
        val loose = image("/storage/emulated/0/loose.jpg", 10)
        assertEquals("Phone", Albums.group(listOf(loose)).single().name)
    }

    @Test fun videoLengthReadsLikeTheGridBadge() {
        assertEquals("00:19", DurationText.format(19_000)); assertEquals("00:00", DurationText.format(0))
        assertEquals("01:02", DurationText.format(62_400)); assertEquals("1:02:03", DurationText.format(3_723_000))
    }

    @Test fun sizeGroupsMatchTheSystemFileManagerHeadings() {
        assertEquals("1 MB–10 MB", SizeGroups.label(8L * 1024 * 1024))
        assertEquals("10 MB–100 MB", SizeGroups.label(10L * 1024 * 1024)); assertEquals("100 MB–1 GB", SizeGroups.label(500L * 1024 * 1024))
        assertEquals("1 GB or more", SizeGroups.label(3L * 1024 * 1024 * 1024)); assertEquals("100 KB–1 MB", SizeGroups.label(200L * 1024))
        assertEquals("Under 100 KB", SizeGroups.label(10)); assertEquals("Unknown size", SizeGroups.label(-1))
    }

    @Test fun documentTabsSplitWordExcelPowerPointPdfAndText() {
        assertEquals(DocTab.DOC, DocTab.of("a.DOCX")); assertEquals(DocTab.XLS, DocTab.of("b.xlsx")); assertEquals(DocTab.XLS, DocTab.of("c.csv"))
        assertEquals(DocTab.PPT, DocTab.of("d.pptx")); assertEquals(DocTab.PDF, DocTab.of("e.pdf")); assertEquals(DocTab.TXT, DocTab.of("f.md"))
        assertEquals(DocTab.TXT, DocTab.of("noextension"))
        assertTrue(DocTab.ALL.matches("anything.bin")); assertTrue(DocTab.PDF.matches("x.pdf")); assertFalse(DocTab.PDF.matches("x.docx"))
        assertEquals(listOf("All", "DOC", "XLS", "PPT", "PDF", "TXT"), DocTab.values().map { it.label })
    }

    @Test fun categoryScreensFollowTheReference() {
        val screen = source("fm/BrowseScreen.kt")
        assertTrue("Photos opens as albums first", screen.contains("Albums.group("))
        assertTrue("Documents has its tabs", screen.contains("DocTab.values()"))
        assertTrue("a list sorted by size gets size headings", screen.contains("SizeGroups.label"))
        assertTrue("a grid / list toggle in the top bar", screen.contains("private val viewButton"))
        val adapter = source("fm/BrowseAdapter.kt")
        assertTrue("a duration badge on videos", adapter.contains("DurationText.format"))
        assertTrue("an album card", adapter.contains("VIEW_ALBUM"))
        val repo = source("fm/CategoryRepository.kt")
        assertTrue("the length of a video comes from the media index", repo.contains("\"duration\""))
    }

    @Test fun musicShowsItsArtwork() {
        val loader = source("fm/ThumbLoader.kt")
        assertTrue("audio files ask for a picture", loader.contains("Category.AUDIO") || loader.contains("AUDIO"))
        assertTrue(loader.contains("songArt("))
        val decoder = source("fm/ThumbDecoder.kt")
        assertTrue("embedded art first", decoder.contains("embeddedPicture"))
        assertTrue("then the folder's cover picture", decoder.contains("folderCover("))
        assertTrue("a song on another device sends its art too", decoder.contains("class ThumbEncoder"))
    }

    // ---- Sync, connection, size ----------------------------------------------------------------------------------------

    @Test fun commonStorageSyncsAllTheTime() {
        val app = source("fm/AppServices.kt")
        assertTrue("a timer syncs while Common Storage is on", app.contains("scheduleWithFixedDelay({ autoSync() }"))
        assertTrue(app.contains("fun autoSync()"))
        assertTrue("the service runs for syncing, not only for sharing", app.contains("hub.backgroundWanted"))
        val service = source("hub/HostService.kt")
        assertTrue(service.contains("Keeping your devices in sync"))
        assertTrue("sharing and syncing each have their own notification text", service.contains("Available to your paired devices"))
        assertTrue(source("hub/SyncWorker.kt").contains("PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)"))
        assertTrue("opening the app syncs at once", source("fm/FileManagerActivity.kt").contains("services.syncSoon()"))
    }

    @Test fun aTabletCanReachAPhoneThatIsNotSharingYet() {
        val hub = source("hub/DeviceHub.kt")
        assertTrue("a paired device's session is accepted while the host runs", hub.contains("sharing = { true }"))
        assertTrue(hub.contains("pendingShareRequest"))
        assertTrue(source("fm/FileManagerActivity.kt").contains("showShareRequest"))
        assertTrue(source("fm/SharingSetup.kt").contains("Allow \${device.name} to browse this phone?"))
        assertTrue("the QR-showing phone learns where the scanner is", source("device/Lan.kt").contains("onPeerEndpoint"))
    }

    @Test fun textNeverGrowsPastTheCapOnAnyScreen() {
        assertEquals(1.2f, FontScale.capped(2.0f), 0f)
        assertEquals(1.0f, FontScale.capped(1.0f), 0f)
        assertEquals(1.15f, FontScale.capped(1.15f), 0f)
        assertEquals(0.85f, FontScale.capped(0.5f), 0f)
        assertEquals(1.0f, FontScale.capped(Float.NaN), 0f)
        val theme = source("UvTheme.kt")
        assertTrue("applied before an activity inflates anything", theme.contains("onActivityPreCreated"))
    }

    @Test fun theVideoPlayerGivesUpInsteadOfShowingABlackScreenForever() {
        val video = source("VideoViewerActivity.kt")
        assertTrue(video.contains("GIVE_UP_MS"))
        assertTrue(video.contains("engine.fail()"))
        assertTrue(source("fm/StreamOpen.kt").contains("StreamProbe.check("))
        assertNotNull(source("video/VlcEngine.kt").takeIf { it.contains("fun fail()") })
        assertNull("no resize loop: the player chrome is only arranged when its size changed", video.takeIf { !it.contains("arrangedW") })
    }

    // ---- Storage loading and speed ---------------------------------------------------------------------------------------

    @Test fun homeNeverReadsStoragesOnTheMainThreadOrOnceMorePerCallback() {
        val home = source("fm/HomeScreen.kt")
        val refresh = home.substringAfter("fun refresh(").substringBefore("fun rerenderCards")
        assertFalse("sizes come from SpaceReader, with a time limit", refresh.contains("VolumeCatalog.capacity("))
        val beforeWorker = refresh.substringBefore("io.execute")
        assertFalse("the list of storages is read on the worker, never on the main thread", beforeWorker.contains("refreshLocations("))
        assertTrue(refresh.contains("services.space.refresh("))
        assertTrue("the counts are only read again when something changed", refresh.contains("services.mediaChangedAt"))
        assertTrue("identical cards are not rebuilt", home.contains("if (key == cardsKey) return"))
        val activity = source("fm/FileManagerActivity.kt")
        assertTrue("a device answering redraws the cards, it does not re-read everything", activity.contains("home.rerenderCards()"))
        assertTrue(activity.contains("services.refreshLocationsAsync()"))
        assertTrue(activity.contains("addVolumeListener"))
    }

    @Test fun anSdCardComingOrGoingIsSeenWithoutLeavingTheApp() {
        val app = source("fm/AppServices.kt")
        for (action in listOf("ACTION_MEDIA_MOUNTED", "ACTION_MEDIA_UNMOUNTED", "ACTION_MEDIA_EJECT", "ACTION_MEDIA_REMOVED", "ACTION_MEDIA_BAD_REMOVAL")) assertTrue(action, app.contains(action))
        assertTrue(app.contains("addDataScheme(\"file\")"))
        assertTrue("the storage list is only re-read when something says it changed", app.contains("volumesDirty"))
        assertTrue(source("fm/BrowseScreen.kt").contains("fun onVolumesChanged()"))
        val volumes = source("fm/Volumes.kt")
        assertTrue("a USB drive has no app folder, so it is found by its mount point", volumes.contains("File(\"/storage/\$it\")"))
        assertTrue("an SD card is measured from its own folder", volumes.contains("StatFs"))
    }

    @Test fun theStorageListAndPairedDevicesNeverWaitOnEachOther() {
        val browse = source("fm/BrowseScreen.kt")
        val storages = browse.substringAfter("private fun loadStorages(").substringBefore("private fun stateNote")
        assertTrue(storages.contains("services.space.refresh("))
        assertFalse("a failing card must not hold the list on its spinner", storages.contains("provider.info()"))
        val extra = source("fm/ExtraCards.kt")
        assertTrue("the twelve-second device check has its own thread", extra.contains("probeIo"))
        assertFalse("and no longer runs on the shared background thread", extra.substringAfter("services.inBackground {").substringBefore("}").contains("probeAll"))
        assertTrue("a Google account's size is asked again after five minutes, not on every resume", extra.contains("DRIVE_FRESH_MS"))
    }

    @Test fun foldersAreListedWithOneFileSystemCallPerFileAndCountedAfterwards() {
        val local = source("storage/LocalStorageProvider.kt")
        assertTrue(local.contains("readAttributes"))
        val list = local.substringAfter("override fun listChildren(").substringBefore("override fun childCount")
        assertFalse("no exists() / canWrite() per file", list.contains(".exists()") || list.contains("canWrite()"))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("FOLDER_COUNTS_BEFORE_SHOWING")); assertTrue(browse.contains("private fun countFolders("))
        assertTrue("an unchanged reload does not redraw the rows", source("fm/BrowseAdapter.kt").contains("if (!same) notifyDataSetChanged()"))
    }

    @Test fun aDebugBuildReportsMainThreadFileAndNetworkWork() {
        val theme = source("UvTheme.kt")
        assertTrue(theme.contains("StrictMode")); assertTrue(theme.contains("FLAG_DEBUGGABLE"))
    }
}
