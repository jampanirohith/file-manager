package com.filemanager.app

import com.filemanager.app.analyzer.AppEntry
import com.filemanager.app.analyzer.AppFilter
import com.filemanager.app.fm.DockText
import com.filemanager.app.fm.MusicQueue
import com.filemanager.app.fm.Pin
import com.filemanager.app.fm.PinKind
import com.filemanager.app.fm.PinOpen
import com.filemanager.app.fm.WidthCap
import com.filemanager.app.storage.FmSettings
import com.filemanager.app.storage.MapKeyValueStore
import com.filemanager.app.storage.ViewMode
import com.filemanager.app.util.ErrorSkips
import com.filemanager.app.video.VideoLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * Tests for 4.1: the music player at the bottom of Music, an APK going straight to the installer, "Clear all cache", the shortcut that opens
 * its file directly, the tablet and camera-cutout fixes, the simpler PDF menu, and the smoothness work.
 */
class FileManager41Test {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private val manifest get() = File(appDir, "src/main/AndroidManifest.xml").readText()

    /** The opening tag of an activity as written in the manifest. */
    private fun activityTag(name: String): String {
        val at = manifest.indexOf("android:name=\"$name\"")
        assertTrue("$name is in the manifest", at >= 0)
        return manifest.substring(manifest.lastIndexOf("<activity", at), manifest.indexOf('>', at) + 1)
    }

    // ---- The player at the bottom of Music -------------------------------------------------------------------------------------

    @Test fun theMiniPlayerNamesTheSongByItsTagThenByTheNameItWasQueuedWithThenByItsFile() {
        assertEquals("Tagged", DockText.title("Tagged", "Queued", "/m/a/file.mp3", null))
        assertEquals("a blank tag is no tag", "Queued", DockText.title("  ", "Queued", "/m/a/file.mp3", null))
        assertEquals("the file name without its extension", "file", DockText.title(null, null, "/m/a/file.mp3", null))
        assertEquals("a name from the address when there is no path", "other", DockText.title(null, "", "", "content://x/other.flac"))
        assertEquals("", DockText.title(null, null, null, null))
    }

    @Test fun theLineUnderTheTitleIsArtistAndAlbumElseTheFolderTheSongIsPlayedFrom() {
        assertEquals("Artist • Album", DockText.subtitle("Artist", "Album", "Folder", "/m/Folder/a.mp3"))
        assertEquals("Artist", DockText.subtitle("Artist", null, null, null))
        assertEquals("Album", DockText.subtitle(" ", "Album", null, null))
        assertEquals("the folder or playlist it is played from", "Road trip", DockText.subtitle(null, null, " Road trip ", "/m/Other/a.mp3"))
        assertEquals("the folder of the file when nothing else is known", "Other", DockText.subtitle(null, null, null, "/m/Other/a.mp3"))
        assertEquals("", DockText.subtitle(null, null, null, "a.mp3"))
    }

    @Test fun aSongStartsFromItsBeginningAndOnlyALongRecordingCarriesOnWhereItWasLeft() {
        val min = 60_000L
        assertEquals("a three minute song always starts over", 0L, MusicQueue.resumeAt(90_000L, 3 * min))
        assertEquals("a podcast left in the middle carries on", 25 * min, MusicQueue.resumeAt(25 * min, 60 * min))
        assertEquals("not for the first few seconds", 0L, MusicQueue.resumeAt(2_000L, 60 * min))
        assertEquals("nor when it was left at the very end", 0L, MusicQueue.resumeAt(60 * min - 5_000L, 60 * min))
        assertEquals("nothing saved", 0L, MusicQueue.resumeAt(0L, 60 * min))
        assertEquals("a length that is not known yet starts over", 0L, MusicQueue.resumeAt(30 * min, 0L))
    }

    @Test fun aSongThatCannotBePlayedIsSkippedButAQueueOfBrokenFilesDoesNotLoopForEver() {
        val skips = ErrorSkips(limit = 3)
        assertTrue(skips.shouldSkip(hasNext = true))
        assertTrue(skips.shouldSkip(hasNext = true))
        assertTrue(skips.shouldSkip(hasNext = true))
        assertFalse("after the limit the player stops trying", skips.shouldSkip(hasNext = true))
        skips.reset()
        assertTrue("a song that played, or a new queue, starts the count again", skips.shouldSkip(hasNext = true))
        assertFalse("the last song has nothing to skip to", skips.shouldSkip(hasNext = false))
        assertTrue("and that also starts the count again", skips.shouldSkip(hasNext = true))
    }

    @Test fun musicPlaysFromTheBottomOfTheScreenLikeAMusicPlayer() {
        val browse = source("fm/BrowseScreen.kt")
        assertTrue("the player strip is part of the screen", browse.contains("private val dock = MusicDock("))
        assertTrue(browse.contains("addView(dock.view, LinearLayout.LayoutParams(-1, -2))"))
        assertTrue("a tapped song starts its folder from that song", browse.contains("dock.start(MusicQueue.from(songs, at), albumTitle, entry.item.durationMs)"))
        assertTrue("Play and Shuffle start the same bottom player", browse.contains("dock.start(start, folder?.let { albumTitle })") && browse.contains("dock.start(MusicQueue.shuffle("))
        assertFalse("the buttons are no longer in the top bar", browse.contains("musicBar") || browse.contains("playPillParts"))
        assertTrue("the song on screen is marked", browse.contains("override fun isNowPlaying(entry: Entry)") && source("fm/BrowseAdapter.kt").contains("fun isNowPlaying(entry: Entry)"))
        assertTrue("the list leaves room for the player", browse.contains("dock.visible"))
        // A song of Music is played by File Manager's own player whatever "Open with" is set to.
        val open = browse.substringAfter("private fun openFile(entry: Entry) {").substringBefore("openRemoteFile(provider, entry, shown, savedAt)")
        val tap = open.substringAfter("if (category == Category.AUDIO) {").substringBefore("if (provider.localFile(entry.item.itemId) != null) {")
        assertTrue(tap.contains("dock.start(") && !tap.contains("openWithSystemChoice"))
        assertTrue("other files still follow the Open with choice", open.contains("services.settings.openWithSystemChoice"))
    }

    @Test fun theBottomPlayerKeepsTheQueueAndGoesToTheNextSongByItself() {
        val dock = source("fm/MusicDock.kt")
        assertTrue("every song of the folder is queued, from the tapped one", dock.contains("c.setMediaItems(s.items, s.at, s.positionMs)") && dock.contains("c.prepare()") && dock.contains("c.play()"))
        assertTrue("previous, play and pause, next", dock.contains("controller?.seekToPrevious()") && dock.contains("controller?.seekToNext()") && dock.contains("hasNextMediaItem()"))
        assertTrue("a tap on the strip opens the full player on the same queue", dock.contains("ViewerRouter.forwardCollectionIntent("))
        assertTrue("it only connects to music that is playing", dock.contains("PlaybackService.alive"))
        assertTrue("the notification permission is asked once", dock.contains("POST_NOTIFICATIONS"))
        val service = source("PlaybackService.kt")
        assertTrue("the next song is prepared ahead of time", service.contains("PreloadConfiguration(5_000_000L)"))
        assertTrue("a broken file moves on to the next song", service.contains("errorSkips.shouldSkip(") && service.contains("seekToNextMediaItem()"))
        assertTrue(service.contains("alive = true") && service.contains("alive = false"))
        assertTrue("Stop playback empties the queue as well as stopping", source("MediaViewerActivity.kt").contains("it.stop(); it.clearMediaItems()"))
    }

    // ---- An APK goes straight to the installer ----------------------------------------------------------------------------------

    @Test fun anApkIsNeverShownByFileManagerAndGoesToTheInstaller() {
        val coordinator = source("ViewerOpenCoordinator.kt")
        assertTrue("a tapped APK is handed to the installer", coordinator.contains("ApkInstaller.isApk(chosen.name)") && coordinator.contains("ApkInstaller.open("))
        val main = source("MainActivity.kt")
        assertTrue("an APK that another app hands over is passed on as well", main.contains("ApkInstaller.isPackage(name, incoming.type)") && main.contains("ApkInstaller.openUri("))
        assertFalse("there is no screen of File Manager for the inside of an APK", File(pkgDir, "ApkViewerActivity.kt").exists())
        assertFalse(manifest.contains("ApkViewerActivity"))
    }

    // ---- Storage analyzer: Clear all cache ------------------------------------------------------------------------------------

    private fun app(name: String, cache: Long) = AppEntry(name, "pkg.${name.lowercase()}", false, 1_000L, 10_000L, cache)

    @Test fun clearAllCacheWalksThroughTheBiggestCachesFirstAndSkipsTheSmallOnes() {
        val mb = 1L shl 20
        val apps = listOf(app("Small", 100L), app("Big", 300 * mb), app("Zeta", 5 * mb), app("alpha", 5 * mb), app("Unknown", -1L), app("Edge", mb))
        assertEquals(listOf("Big", "alpha", "Zeta", "Edge"), AppFilter.withCache(apps).map { it.label })
        assertEquals("a bigger minimum leaves fewer apps", listOf("Big"), AppFilter.withCache(apps, 100 * mb).map { it.label })
        assertTrue(AppFilter.withCache(emptyList()).isEmpty())
    }

    @Test fun theAppsScreenHasOneClearAllCacheButtonAndATapOpensAndroidsOwnAppPage() {
        val analyzer = source("analyzer/StorageAnalyzerActivity.kt")
        assertTrue("the system dialog is started for a result, so what it did is known", analyzer.contains("registerForActivityResult(ActivityResultContracts.StartActivityForResult())"))
        assertTrue(analyzer.contains("\"Clear all cache\"") && analyzer.contains("AppFilter.withCache("))
        assertFalse("no menu of options for an app any more", analyzer.contains("private fun appOptions("))
        assertTrue("a tapped app opens its page in Android's Settings", analyzer.contains("private fun openAppInfo(app: AppEntry") && analyzer.contains("startActivity(AppStorage.appInfoIntent(app.packageName))"))
        assertTrue(source("analyzer/AppStorage.kt").contains("Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse(\"package:\$packageName\"))"))
    }

    // ---- A shortcut opens its file directly -----------------------------------------------------------------------------------------

    private fun pin(kind: PinKind, storage: String) = Pin(kind, storage, if (kind == PinKind.STORAGE) "" else "/storage/emulated/0/Documents/a.pdf", "a.pdf")

    @Test fun onlyAFileOfThisPhoneOrACardOpensWithoutFileManagerBeingStartedFirst() {
        assertTrue(PinOpen.opensDirectly(pin(PinKind.FILE, "phone")))
        assertTrue("an SD card or USB drive", PinOpen.opensDirectly(pin(PinKind.FILE, "vol:1234-ABCD")))
        assertFalse("a folder is a place to show", PinOpen.opensDirectly(pin(PinKind.FOLDER, "phone")))
        assertFalse("so is a whole storage", PinOpen.opensDirectly(pin(PinKind.STORAGE, "phone")))
        assertFalse("a file of Drive must be fetched first", PinOpen.opensDirectly(pin(PinKind.FILE, "drive")))
        assertFalse("and a file of another phone", PinOpen.opensDirectly(pin(PinKind.FILE, "dev:abcdef")))
    }

    @Test fun theShortcutStartsAScreenlessActivityThatChecksThePinAndOpensTheViewer() {
        val tag = activityTag(".fm.PinOpenActivity")
        assertTrue("nothing outside the app can start it", tag.contains("android:exported=\"false\""))
        assertTrue("it never shows up in recents", tag.contains("android:excludeFromRecents=\"true\"") && tag.contains("android:noHistory=\"true\""))
        assertTrue("no window of its own", tag.contains("@style/Theme.FileManager.Launch"))
        val pinOpen = source("fm/PinOpen.kt")
        assertTrue("a pin that was not signed by this app is not opened", pinOpen.contains("PinActions.verified("))
        assertTrue("the viewer starts and then this activity goes away", pinOpen.contains("ViewerOpenCoordinator.openLocal(") && pinOpen.contains("finish()"))
        assertTrue("a file that is gone falls back to File Manager's own screen", pinOpen.contains("EXTRA_HANDLED"))
        assertTrue("new icons are built for it", source("fm/PinActions.kt").contains("if (PinOpen.opensDirectly(pin)) PinOpenActivity::class.java else FileManagerActivity::class.java"))
        val main = source("fm/FileManagerActivity.kt")
        assertTrue("icons made before this version are handed over before any screen is built", main.contains("if (savedInstanceState == null && PinOpen.handOver(this, intent)) { finish(); return }"))
        assertTrue(main.contains("if (PinOpen.handOver(this, intent)) return"))
        assertTrue("the trampoline stays alive until the viewer has started", source("ViewerOpenCoordinator.kt").contains("onDone: (() -> Unit)? = null"))
    }

    // ---- Tablets and the camera cutout --------------------------------------------------------------------------------------------

    @Test fun everyScreenThatCanBeTurnedOrResizedKeepsWhatIsOnItInsteadOfBeingRebuilt() {
        val names = listOf(
            ".fm.FileManagerActivity", ".fm.SettingsActivity", ".fm.TrashActivity", ".fm.PairActivity", ".analyzer.StorageAnalyzerActivity", ".playlist.PlaylistsActivity",
            ".ImageViewerActivity", ".TextViewerActivity", ".LargeTextActivity", ".HtmlViewerActivity", ".PdfViewerActivity", ".MediaViewerActivity", ".VideoViewerActivity",
            ".ZipViewerActivity", ".SevenZViewerActivity", ".CbzViewerActivity", ".DocumentViewerActivity", ".OfficeViewerActivity", ".HexViewerActivity", ".ModelViewerActivity"
        )
        for (name in names) {
            val tag = activityTag(name)
            for (change in listOf("orientation", "screenSize", "smallestScreenSize")) assertTrue("$name handles $change itself", Regex("android:configChanges=\"[^\"]*\\b$change\\b").containsMatchIn(tag))
        }
    }

    @Test fun theThemeDrawsIntoTheCameraCutoutInLandscapeAndEveryScreenPadsForIt() {
        val themes = File(appDir, "src/main/res/values/themes.xml").readText()
        assertTrue(Regex("android:windowLayoutInDisplayCutoutMode\">shortEdges<").containsMatchIn(themes))
        val shared = source("ViewerUi.kt")
        assertTrue("the shared padding includes the cutout", shared.contains("WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()"))
        // Every screen with a window of its own asks for the shared edge-to-edge set-up.
        for (screen in listOf("fm/FileManagerActivity.kt", "fm/SettingsActivity.kt", "fm/TrashActivity.kt", "fm/PairActivity.kt", "analyzer/StorageAnalyzerActivity.kt", "playlist/PlaylistsActivity.kt", "TextViewerActivity.kt", "ImageViewerActivity.kt")) {
            assertTrue("$screen pads for the bars", source(screen).contains("ViewerUi.edgeToEdge(this)"))
        }
    }

    @Test fun theRotateButtonOfTheVideoPlayerIsOnlyOfferedWhereAndroidObeysIt() {
        assertTrue("a phone", VideoLogic.orientationLockWorks(smallestWidthDp = 392, sdk = 36))
        assertTrue("a tablet on Android 15 still obeys", VideoLogic.orientationLockWorks(smallestWidthDp = 800, sdk = 35))
        assertFalse("a tablet on Android 16 ignores it", VideoLogic.orientationLockWorks(smallestWidthDp = 800, sdk = 36))
        assertFalse("and on later versions", VideoLogic.orientationLockWorks(smallestWidthDp = 600, sdk = 37))
        assertTrue("just under a tablet", VideoLogic.orientationLockWorks(smallestWidthDp = 599, sdk = 37))
        val chrome = source("VideoChrome.kt")
        assertTrue(chrome.contains("orientationLockWorks(") && source("VideoViewerActivity.kt").contains("if (orientationLockWorks()) add(SheetPanel.Item.Action(R.drawable.ic_rotate"))
    }

    @Test fun contentOnAWideWindowStaysACentredColumn() {
        assertEquals(0, WidthCap.side(windowPx = 600, maxPx = 720))
        assertEquals(140, WidthCap.side(windowPx = 1000, maxPx = 720))
        assertEquals(0, WidthCap.side(windowPx = 720, maxPx = 720))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue("the bottom bars are a readable width too", browse.contains("WidthCap.install(view, galleryBar.view, 520)") && browse.contains("WidthCap.install(view, dock.view, 560)"))
    }

    // ---- Gallery bar, Home tiles, Drive ----------------------------------------------------------------------------------------------

    @Test fun theGalleryHasPhotosAndAlbumsAsAnIconBarAtTheBottom() {
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("private val galleryBar = BottomTabs(") && browse.contains("R.drawable.ic_albums"))
        assertTrue("the list scrolls behind the bar and clears it", browse.contains("galleryBar.visible"))
        assertTrue(File(appDir, "src/main/res/drawable/ic_albums.xml").exists())
        assertTrue(source("fm/BottomTabs.kt").contains("fun select(index: Int)"))
    }

    @Test fun aHomeTileIsAsTallAsItsContentSoNothingIsCutOff() {
        val home = source("fm/HomeScreen.kt")
        assertTrue(home.contains("LinearLayout.LayoutParams(0, -1, 1f)") && home.contains("minimumHeight = dp(TILE_HEIGHT)"))
        assertFalse("no fixed height for the tile", home.contains("LinearLayout.LayoutParams(0, dp(TILE_HEIGHT), 1f)"))
    }

    // ---- Smoothness -----------------------------------------------------------------------------------------------------------------

    @Test fun theSortOrderOfNamesIsExactlyTheSameOnTheFastPathAsOnTheGeneralOne() {
        val random = Random(41)
        val alphabet = "abcXYZ019 ._-()éßÅ中"
        fun name(): String = buildString { repeat(1 + random.nextInt(9)) { append(alphabet[random.nextInt(alphabet.length)]) } }
        repeat(20_000) {
            val a = name()
            val b = name()
            assertEquals("'$a' against '$b'", Integer.signum(NaturalSort.compareGeneral(a, b)), Integer.signum(NaturalSort.compare(a, b)))
        }
        assertTrue(NaturalSort.compare("page2", "page10") < 0)
        assertTrue(NaturalSort.compare("IMG_0099.jpg", "img_0100.jpg") < 0)
        assertEquals(0, NaturalSort.compare("Same", "Same"))
    }

    @Test fun theViewModeIsReadFromTheStoreOnceAndAChangeShowsAtOnce() {
        val store = MapKeyValueStore()
        val settings = FmSettings(store)
        assertEquals(ViewMode.LIST, settings.viewMode)
        settings.viewMode = ViewMode.GRID
        assertEquals(ViewMode.GRID, settings.viewMode)
        assertEquals("and it is saved for the next start", ViewMode.GRID, FmSettings(store).viewMode)
    }

    @Test fun theAppPreparesItsServicesOffTheMainThreadAndProfilingIsOnlyForDebugBuildsThatAskForIt() {
        val theme = source("UvTheme.kt")
        assertTrue("services are prepared on a background thread", theme.contains("\"uv-boot\""))
        assertTrue("StrictMode reports stay off unless asked for in a debuggable build", theme.contains("FLAG_DEBUGGABLE") && theme.contains("Log.isLoggable(\"UvStrictMode\""))
        val services = source("fm/AppServices.kt")
        assertTrue("the covers of the first albums are ready before Music is opened", services.contains("c == com.filemanager.app.storage.Category.AUDIO"))
        assertTrue("more thumbnails are made ahead of time", services.contains("thumbs.warmAll(groups, 420)"))
    }

    @Test fun theBuildAndroidStudioRunsIsNotDebuggableSoItRunsAtReleaseSpeed() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        val debug = gradle.substringAfter("debug {").substringBefore("}")
        assertTrue("a debuggable app runs without most optimisations and without the baseline profile", debug.contains("isDebuggable = false"))
        assertTrue(gradle.contains("versionCode = 23") && gradle.contains("versionName = \"4.1\""))
    }

    @Test fun aCopyDoesNotFloodTheMainThreadWithProgressMessages() {
        val manager = source("storage/TransferManager.kt")
        assertTrue(manager.contains("private fun publishProgress(job: Job)") && manager.contains("publishProgress(job) }"))
        assertTrue("reports are held to a few a second", manager.contains("private const val PROGRESS_INTERVAL_MS = 200L"))
    }

    @Test fun theAppAsksForNoDeviceAdministratorRightsBecauseNoPermissionMakesItFaster() {
        assertFalse(manifest.contains("BIND_DEVICE_ADMIN"))
        assertFalse(manifest.contains("DeviceAdminReceiver"))
        assertFalse(manifest.contains("android.app.action.DEVICE_ADMIN_ENABLED"))
    }

    // ---- PDF: a simple menu -----------------------------------------------------------------------------------------------------------

    @Test fun thePdfMenuHasContentsAndBookmarksAndPrintAndNoGoToPageOrBookmarkThisPage() {
        val pdf = source("PdfViewerActivity.kt")
        assertTrue(pdf.contains("MenuAction(\"contents\", \"Contents and bookmarks\"") && pdf.contains("MenuAction(\"print\", \"Print\""))
        assertFalse(pdf.contains("MenuAction(\"goto\"") || pdf.contains("\"Go to page\""))
        assertFalse(pdf.contains("\"Bookmark this page\""))
        assertFalse("the page dialog is gone from the shared PDF helpers", source("PdfContents.kt").contains("fun askPage("))
        assertTrue("a bookmark is added from the Bookmarks tab of the same window", pdf.contains("override fun addBookmarkHere()"))
        // The comic viewer is a different screen and keeps its own page question.
        val comic = source("CbzViewerActivity.kt")
        assertTrue(comic.contains("MenuAction(\"goto\", \"Go to page\"") && comic.contains("private fun askPage()"))
    }
}
