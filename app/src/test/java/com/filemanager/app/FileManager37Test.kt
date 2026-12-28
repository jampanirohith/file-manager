package com.filemanager.app

import com.filemanager.app.storage.FmSettings
import com.filemanager.app.storage.MapKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tests for 3.7. Screens cannot be started on the JVM, so alongside the pure pieces these pin the decisions that are visible in the
 * source (what is exported, which Intent is built, which setting is read).
 */
class FileManager37Test {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private fun manifest() = File(appDir, "src/main/AndroidManifest.xml").readText()

    // ---- Open with Android's chooser -------------------------------------------------------------------------------

    @Test fun androidsChooserIsTheDefaultAndCanBeTurnedOff() {
        val s = FmSettings(MapKeyValueStore())
        assertTrue("a file tapped in the file manager goes through Android's own Open with", s.openWithSystemChoice)
        s.openWithSystemChoice = false
        assertFalse(s.openWithSystemChoice)
        s.openWithSystemChoice = true
        assertTrue(s.openWithSystemChoice)
    }

    @Test fun theFileManagerOpensFilesWithAPlainViewIntentNotAChooserOfItsOwn() {
        val c = source("ViewerOpenCoordinator.kt")
        val build = c.substringAfter("fun systemChoiceIntent").substringBefore("fun openLocal")
        assertTrue(build.contains("Intent(Intent.ACTION_VIEW)"))
        assertTrue("the read grant covers every file in the ClipData", build.contains("FLAG_GRANT_READ_URI_PERMISSION") && build.contains("clipData"))
        assertFalse("no chooser of our own: Android must be free to open the app that is the default", build.contains("createChooser"))
        assertFalse("not addressed to one app", build.contains("setClass") || build.contains("setComponent") || build.contains("setPackage"))
        // the built-in viewer is only the fallback when nothing can take the file
        val start = c.substringAfter("private fun startViewer")
        assertTrue(start.indexOf("startActivity(system)") in 0 until start.indexOf("startActivity(builtIn)"))
    }

    @Test fun everyOpenInTheFileManagerReadsTheSetting() {
        val browse = source("fm/BrowseScreen.kt")
        val calls = Regex("ViewerOpenCoordinator\\.openLocal\\(").findAll(browse).count()
        val withSetting = Regex("openLocal\\([^\\n]*services\\.settings\\.openWithSystemChoice").findAll(browse).count()
        assertTrue(calls >= 4)
        // The one exception is a file of the private vault, which is never handed to another app.
        val vault = browse.substringAfter("private fun openVaultFile").substringBefore("\n    }\n")
        assertTrue(vault.contains("openLocal(activity, listOf(target), 0, { toast(it) }, false)"))
        assertEquals("every other call passes the setting", calls - 1, withSetting)
        // streamed videos and songs stay in the built-in player: other apps cannot read the local stream address
        assertTrue(source("fm/StreamOpen.kt").contains("ViewerRouter.forwardIntent"))
    }

    @Test fun theFileManagerCanBeChosenByAndroidForAnyFile() {
        val m = manifest()
        val main = m.substringAfter("android:name=\".MainActivity\"").substringBefore("</activity>")
        assertTrue(main.contains("android:exported=\"true\""))
        assertTrue(main.contains("android.intent.action.VIEW"))
        assertTrue(main.contains("<data android:mimeType=\"*/*\" />"))
    }

    @Test fun aViewIntentFromTheFileManagerKeepsTheOrderOfTheFolder() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("ViewerRouter.collectionOf(incoming)"))
        assertTrue(main.contains("incoming.action == Intent.ACTION_VIEW"))
    }

    @Test fun settingsExplainsAndOffersTheChoice() {
        val s = source("fm/SettingsActivity.kt")
        assertTrue(s.contains("Open files with"))
        assertTrue(s.contains("ACTION_APPLICATION_DETAILS_SETTINGS"))
    }

    // ---- Video player: repeat, fit/fill, orientation, themed sheet ------------------------------------------------------

    @Test fun theVideoControlsHaveTheVlcStyleButtons() {
        val chrome = source("VideoChrome.kt")
        for (b in listOf("orientationButton", "loopButton", "aspectButton", "lockButton", "settingsButton")) assertTrue(b, chrome.contains("val $b: ImageButton"))
        assertTrue(chrome.contains("onOrientation") && chrome.contains("onLoop") && chrome.contains("onAspect"))
        // on a narrow window the five utility buttons get a row of their own beneath the transport
        assertTrue(chrome.contains("utilityRow"))
        val video = source("VideoViewerActivity.kt")
        assertTrue(video.contains("VideoLogic.afterEnd(loopMode, queueIndex, queue.size)"))
        assertTrue(video.contains("VideoLogic.nextAspect(aspect)"))
        assertTrue(video.contains("VideoLogic.nextOrientation(orientationState)"))
    }

    @Test fun theSettingsSheetIsBuiltLikeTheFileManagersSettings() {
        val sheet = source("SheetPanel.kt")
        assertTrue("green section headings", sheet.substringAfter("is Item.Heading").contains("p.accent"))
        assertTrue("rows in raised cards", sheet.contains("ViewerUi.Glass.PANEL"))
        assertTrue(sheet.contains("class Toggle"))
        val video = source("VideoViewerActivity.kt")
        val root = video.substringAfter("private fun rootPage()").substringBefore("private fun speedPage()")
        for (h in listOf("Playback", "Picture", "Subtitles and sound", "More")) assertTrue(h, root.contains("Heading(\"$h\")"))
        assertTrue(root.contains("\"Repeat\""))
    }

    // ---- Wallpaper -------------------------------------------------------------------------------------------------

    @Test fun aHugePictureIsScaledDownForAWallpaperAndASmallOneIsLeftAlone() {
        assertEquals(1000 to 800, WallpaperSetter.targetSize(1000, 800, 4096))
        assertEquals(4096 to 3072, WallpaperSetter.targetSize(8192, 6144, 4096))
        assertEquals(2304 to 4096, WallpaperSetter.targetSize(3456, 6144, 4096))
        assertEquals(1 to 1, WallpaperSetter.targetSize(0, 0, 4096))
        val (w, h) = WallpaperSetter.targetSize(12000, 9000, 4096)
        assertTrue(w <= 4096 && h <= 4096)
        assertEquals("the shape is kept", 12000.0 / 9000.0, w.toDouble() / h, 0.01)
    }

    @Test fun theWallpaperSizeLimitFollowsTheScreenWithinSafeBounds() {
        assertEquals(2880, WallpaperSetter.limitFor(720, 1440))
        assertEquals(2048, WallpaperSetter.limitFor(480, 800))
        assertEquals(4096, WallpaperSetter.limitFor(2560, 1600))
    }

    @Test fun theViewerOffersSetAsWallpaperForPicturesNotForVectors() {
        val image = source("ImageViewerActivity.kt")
        // 3.8 moved it under "More…" with the scanner and the other picture tools.
        assertTrue(image.contains("ViewerUi.OptionRow(\"Set as wallpaper\""))
        assertTrue("only when there is a raster picture on screen", image.contains("if (zoomView != null) out += MenuAction(\"more\", \"More…\""))
        assertTrue(image.contains("WallpaperSetter.attachIntent"))
    }

    // ---- Version ---------------------------------------------------------------------------------------------------

    @Test fun theVersionIsAtLeast37() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        val name = Regex("""versionName = "(\d+)\.(\d+)"""").find(gradle)!!.groupValues
        val major = name[1].toInt(); val minor = name[2].toInt()
        assertTrue(major > 3 || (major == 3 && minor >= 7))
        assertTrue(Regex("""versionCode = (\d+)""").find(gradle)!!.groupValues[1].toInt() >= 19)
        assertTrue(gradle.contains("applicationId = \"com.filemanager.app\""))
    }

    @Test fun theLatestPermissionAndComponentListIsTheOneTheManifestTestPins() {
        // 3.7 added SET_WALLPAPER (normal permission), an app widget receiver, its RemoteViews service and the 3D viewer; none of them is exported
        val m = manifest()
        assertTrue(m.contains("android.permission.SET_WALLPAPER"))
        assertTrue(m.contains(".fm.QuickAccessWidget") && m.contains(".fm.QuickAccessService") && m.contains(".ModelViewerActivity"))
    }
}
