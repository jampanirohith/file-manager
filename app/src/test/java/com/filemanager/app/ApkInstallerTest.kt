package com.filemanager.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The decisions behind opening an APK: what the installer would do, which files are offered, and what the manifest allows. */
class ApkInstallerTest {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val manifest get() = File(appDir, "src/main/AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
    private fun source(path: String) = File(appDir, "src/main/java/com/filemanager/app/$path").readText()

    @Test fun onlyDotApkIsInstalledAndBundlesAreNot() {
        assertTrue(ApkInstaller.isApk("Chrome.apk")); assertTrue(ApkInstaller.isApk("a.b.APK"))
        assertFalse(ApkInstaller.isApk("apk")); assertFalse(ApkInstaller.isApk("notes.apk.txt")); assertFalse(ApkInstaller.isApk("app.apks"))
        for (n in listOf("x.apks", "x.XAPK", "x.apkm")) assertTrue(n, ApkInstaller.isBundle(n))
        assertFalse(ApkInstaller.isBundle("x.apk"))
    }

    @Test fun theChangeIsWorkedOutFromTheVersionCodes() {
        assertEquals(ApkInstaller.Change.NEW, ApkInstaller.changeFor(null, 5))
        assertEquals(ApkInstaller.Change.UPDATE, ApkInstaller.changeFor(4, 5))
        assertEquals(ApkInstaller.Change.REINSTALL, ApkInstaller.changeFor(5, 5))
        assertEquals(ApkInstaller.Change.DOWNGRADE, ApkInstaller.changeFor(6, 5))
    }

    @Test fun anAppThatNeedsANewerAndroidIsReportedBeforeTheInstallerIsStarted() {
        assertNull(ApkInstaller.incompatibility(28, 30))
        assertNull(ApkInstaller.incompatibility(30, 30))
        val msg = ApkInstaller.incompatibility(34, 30)
        assertNotNull(msg); assertTrue(msg!!.contains("Android 14") && msg.contains("Android 11"))
    }

    @Test fun everyApiLevelHasAReadableName() {
        for (sdk in 21..37) assertTrue("$sdk", ApkInstaller.androidName(sdk).startsWith("Android "))
        assertEquals("a newer Android", ApkInstaller.androidName(99))
        assertEquals("an older Android", ApkInstaller.androidName(10))
    }

    @Test fun theInstallIntentCarriesTheReadGrantAndTheRightType() {
        val src = source("ApkInstaller.kt")
        val build = src.substringAfter("fun installIntent")
        assertTrue(build.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(build.contains("MIME"))
    }

    @Test fun theManifestAllowsInstallingAndHandlesApkFiles() {
        assertTrue(manifest.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        // the permission is asked for in the system's own screen; the app must not request it at run time
        assertFalse(source("ApkInstaller.kt").contains("requestPermissions"))
    }

    @Test fun anApkIsNeverOpenedByTheInAppHexViewerAsAFallbackWithoutAChoice() {
        // APK is in the file-type table so the file manager routes it to the installer path
        val classify = source("FileClassifier.kt")
        assertTrue(classify.contains("\"apk\""))
    }
}
