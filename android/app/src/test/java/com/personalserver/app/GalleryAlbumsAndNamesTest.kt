package com.personalserver.app

import com.personalserver.app.storage.AlbumPrefs
import com.personalserver.app.storage.Albums
import com.personalserver.app.storage.StorageItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The gallery's albums and picture decoding, the image details, and the checks that keep the old names and the removed features gone. */
class GalleryAlbumsAndNamesTest {

    private fun pic(folder: String, name: String, modified: Long, storage: String = "phone") =
        StorageItem(storage, "/storage/emulated/0/$folder/$name", "/storage/emulated/0/$folder", name, false, 1000, modified, "image/jpeg", relativePath = "$folder/$name")

    // ---- Albums --------------------------------------------------------------------------------------------------------

    @Test fun folderWithFoldersOfPicturesIsOneGroupNotOneAlbumPerFolder() {
        val items = listOf(
            pic("Movies/Show/S1", "a.mp4", 10), pic("Movies/Show/S2", "b.mp4", 30), pic("Movies/Show/S3", "c.mp4", 20),
            pic("DCIM/Camera", "x.jpg", 40)
        )
        val albums = Albums.layout(items)
        assertEquals("Camera first, then the one group", listOf("Camera", "Show"), albums.map { it.name })
        val group = albums.last()
        assertTrue(group.isGroup)
        assertEquals(3, group.count)
        assertEquals(listOf("S1", "S2", "S3"), group.children.map { it.name })
        assertEquals("the group's cover is its newest picture", "b.mp4", group.cover.name)
    }

    @Test fun twoFoldersUnderAUsualPlaceAreNotGroupedByThatPlace() {
        // Pictures/Trips and Pictures/Pets are two albums, not one group called "Pictures".
        val albums = Albums.layout(listOf(pic("Pictures/Trips", "a.jpg", 1), pic("Pictures/Pets", "b.jpg", 2)))
        assertEquals(2, albums.size)
        assertFalse(albums.any { it.isGroup })
        assertNull(Albums.groupRoot("DCIM"))
        assertEquals("Pictures/Trips", Albums.groupRoot("Pictures/Trips/2020"))
        assertEquals("Movies/Show", Albums.groupRoot("Movies/Show/S1"))
        assertNull("apps keep their media in Android/", Albums.groupRoot("Android/media/app/Pics"))
    }

    @Test fun aSingleFolderNeverBecomesAGroup() {
        val albums = Albums.layout(listOf(pic("Movies/Show/S1", "a.mp4", 1), pic("Movies/Show/S1", "b.mp4", 2)))
        assertEquals(1, albums.size)
        assertFalse(albums[0].isGroup)
        assertEquals(2, albums[0].count)
    }

    @Test fun groupingCanBeTurnedOffAndKeepsEveryFolder() {
        val items = listOf(pic("Movies/Show/S1", "a.mp4", 1), pic("Movies/Show/S2", "b.mp4", 2))
        assertEquals(2, Albums.layout(items, AlbumPrefs(group = false)).size)
        assertEquals(1, Albums.layout(items, AlbumPrefs(group = true)).size)
    }

    @Test fun hiddenAlbumsAndTheirPicturesAreLeftOutAndPinnedOnesComeFirst() {
        val items = listOf(pic("Pictures/Trips", "a.jpg", 1), pic("Pictures/Pets", "b.jpg", 2), pic("Pictures/Work", "c.jpg", 3))
        val trips = "/storage/emulated/0/Pictures/Trips"
        val work = "/storage/emulated/0/Pictures/Work"
        val prefs = AlbumPrefs().withHidden(work, true).withPinned(trips, true)
        val names = Albums.layout(items, prefs).map { it.name }
        assertEquals(listOf("Trips", "Pets"), names)
        assertTrue(prefs.hides("$work/inner"))
        assertFalse(prefs.hides("/storage/emulated/0/Pictures/Workshop"))
    }

    @Test fun albumChoicesSurviveSavingAndRenamingAFolder() {
        val prefs = AlbumPrefs(setOf("/s/A", "/s/B"), listOf("/s/C", "/s/D"), group = false)
        val back = AlbumPrefs.decode(prefs.encode())
        assertEquals(prefs.hidden, back.hidden); assertEquals(prefs.pinned, back.pinned); assertFalse(back.group)
        val renamed = prefs.renamed("/s/A", "/s/Z").renamed("/s/D", "/s/D2")
        assertEquals(setOf("/s/Z", "/s/B"), renamed.hidden)
        assertEquals(listOf("/s/C", "/s/D2"), renamed.pinned)
        assertTrue(AlbumPrefs.decode(null).group); assertTrue(AlbumPrefs.decode("").hidden.isEmpty())
        assertEquals(listOf("/s/C"), AlbumPrefs().withPinned("/s/C", true).withPinned("/s/C", true).pinned)
        assertTrue("hiding unpins", AlbumPrefs().withPinned("/s/C", true).withHidden("/s/C", true).pinned.isEmpty())
    }

    // ---- Pictures ------------------------------------------------------------------------------------------------------

    @Test fun aPictureIsShownSmallFirstThenAtTheScreensSize() {
        assertEquals(640, ImageDecodePlan.QUICK_LIMIT)
        assertEquals(1536, ImageDecodePlan.fullLimit(1000, regionAvailable = true))
        assertEquals(2400, ImageDecodePlan.fullLimit(2400, regionAvailable = true))
        assertEquals(2560, ImageDecodePlan.fullLimit(4000, regionAvailable = true))
        assertEquals("a picture that cannot be cut up keeps more detail", 3584, ImageDecodePlan.fullLimit(4000, regionAvailable = false))
        assertNull("it already fits", ImageDecodePlan.target(800, 600, 1024))
        assertEquals(1024 to 768, ImageDecodePlan.target(4000, 3000, 1024))
        assertEquals(768 to 1024, ImageDecodePlan.target(3000, 4000, 1024))
        assertNull(ImageDecodePlan.target(0, 10, 100))
    }

    @Test fun theGalleryWindowIsBigEnoughToSwipeAndSmallEnoughToOpenAtOnce() {
        assertEquals(120, ViewerOpenCoordinator.GALLERY_WINDOW)
    }

    @Test fun detailsListNameSizeAndWhatThePictureCarries() {
        val rows = ImageFacts.rows(4000, 3000, ImageFacts.Exif(make = "Realme", model = "RMX3771", hasLocation = true))
        val text = rows.joinToString("\n") { it.first + ": " + it.second }
        assertTrue(text, rows.any { it.first == "Location" })
        assertTrue(text, text.contains("4000") && text.contains("3000"))
    }

    // ---- Names and removed features ------------------------------------------------------------------------------------

    private fun source(rel: String) = File(appDir(), "src/main/java/com/personalserver/app/$rel").readText()
    private fun appDir() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }

    @Test fun theAppIsCalledPersonalServerEverywhereAUserCanSee() {
        val dir = appDir()
        assertTrue(File(dir, "src/main/java/com/personalserver/app").isDirectory)
        assertFalse("the old source folder is gone", File(dir, "src/main/java/com/filemanager").exists())
        val gradle = File(dir, "build.gradle.kts").readText()
        assertTrue(gradle.contains("namespace = \"com.personalserver.app\"") && gradle.contains("applicationId = \"com.personalserver.app\""))
        assertEquals("Personal Server", File(dir, "src/main/res/values/strings.xml").readText().substringAfter("name=\"app_name\">").substringBefore("<"))
        val manifest = File(dir, "src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("filemanager", ignoreCase = true))
    }

    @Test fun theProtocolLabelsStayTheSameSoDevicesKeepWorkingWithEachOther() {
        // These are not names the person sees; changing them would stop a phone from talking to another one (and to the Windows app).
        assertTrue(source("device/SecureChannel.kt").contains("UF1"))
        assertTrue(source("hub/NsdDirectory.kt").contains("_universalfiles._tcp"))
        assertEquals(80, com.personalserver.app.hub.Notice.CHANGED); assertEquals(81, com.personalserver.app.hub.Notice.CHANGED_R)
        assertEquals("cs", com.personalserver.app.hub.Notice.KIND_COMMON); assertEquals("files", com.personalserver.app.hub.Notice.KIND_FILES)
    }

    @Test fun clearAllCacheIsGoneFromTheAppsScreenAndTheCode() {
        val analyzer = source("analyzer/StorageAnalyzerActivity.kt") + source("analyzer/AppStorage.kt")
        assertFalse(analyzer.contains("Clear all cache"))
        assertFalse(analyzer.contains("clearAllCache") || analyzer.contains("CacheStep") || analyzer.contains("ACTION_CLEAR_APP_CACHE"))
        assertNotNull(analyzer.contains("AppSort"))
    }

    @Test fun theViewerMenuHasOnlyMoveRenameWallpaperAndDetails() {
        val viewer = source("ImageViewerActivity.kt")
        val more = viewer.substringAfter("private fun showMoreMenu").substringBefore("\n    }\n")
        for (row in listOf("\"Move\"", "\"Rename\"", "\"Set as wallpaper\"", "\"Details\"")) assertTrue(row, more.contains(row))
        assertFalse(more.contains("Favourite") || more.contains("Favorite") || more.contains("Edit") || more.contains("Rotate"))
    }

    @Test fun anOfflineFileGetsADriveStyleGreenCheckAndAFolderWithSomeOfItsFilesAnOutline() {
        val adapter = source("fm/BrowseAdapter.kt")
        assertTrue(adapter.contains("OFFLINE_GREEN") && adapter.contains("\"Available offline\"") && adapter.contains("\"Partly available offline\""))
        assertTrue(adapter.contains("showOfflineMark("))
    }
}
