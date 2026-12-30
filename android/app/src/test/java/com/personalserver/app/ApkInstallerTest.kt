package com.personalserver.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tapping an APK goes straight to the phone's package installer: which files count, which app is the installer, and that nothing is asked in between. */
class ApkInstallerTest {
    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val manifest get() = File(appDir, "src/main/AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
    private fun source(path: String) = File(appDir, "src/main/java/com/personalserver/app/$path").readText()

    @Test fun onlyDotApkIsInstalled() {
        assertTrue(ApkInstaller.isApk("Chrome.apk")); assertTrue(ApkInstaller.isApk("a.b.APK"))
        assertFalse(ApkInstaller.isApk("apk")); assertFalse(ApkInstaller.isApk("notes.apk.txt")); assertFalse(ApkInstaller.isApk("app.apks"))
        // A sender that says "this is an Android package" is believed even when the name has no extension (a download called "file").
        assertTrue(ApkInstaller.isPackage(null, "application/vnd.android.package-archive"))
        assertTrue(ApkInstaller.isPackage("setup.apk", null))
        assertFalse(ApkInstaller.isPackage("notes.txt", "text/plain"))
        assertFalse(ApkInstaller.isPackage(null, null))
    }

    @Test fun theInstallerIsFoundByNameAndPersonalServerIsNeverChosen() {
        val own = "com.personalserver.app"
        val self = ApkInstaller.Candidate(own, "com.personalserver.app.MainActivity", false)
        val google = ApkInstaller.Candidate("com.google.android.packageinstaller", "com.android.packageinstaller.InstallStart", true)
        val oppo = ApkInstaller.Candidate("com.android.packageinstaller", "com.android.packageinstaller.InstallStart", true)
        val fileApp = ApkInstaller.Candidate("com.example.files", "com.example.files.OpenActivity", true)
        val tool = ApkInstaller.Candidate("com.tool.apkinstaller", "com.tool.apkinstaller.Main", false)
        // Every file manager answers "view any file", so the installer is picked out of them by what it is, not by who answers first.
        assertSame(google, ApkInstaller.installerFor(listOf(self, fileApp, google), own))
        assertSame(oppo, ApkInstaller.installerFor(listOf(fileApp, self, oppo), own))
        // The one that came with the phone wins over an installer app the person added.
        assertSame(google, ApkInstaller.installerFor(listOf(tool, google), own))
        assertSame(tool, ApkInstaller.installerFor(listOf(self, fileApp, tool), own))
        assertNull(ApkInstaller.installerFor(listOf(self, fileApp), own))
        assertNull(ApkInstaller.installerFor(emptyList(), own))
    }

    @Test fun theInstallIntentCarriesTheReadGrantAndTheRightType() {
        val build = source("ApkInstaller.kt").substringAfter("fun installIntent")
        assertTrue(build.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(build.contains("MIME"))
    }

    @Test fun nothingIsAskedBeforeTheInstallerOpens() {
        val src = source("ApkInstaller.kt")
        // No dialog of Personal Server between the tap and Android's own installer screen.
        assertFalse(src.contains("FmDialogs"))
        assertFalse(src.contains("AlertDialog"))
        // The installer is addressed directly, so Android has nothing to choose between.
        assertTrue(src.contains("it.component = target.component"))
        assertTrue(src.contains("ACTION_INSTALL_PACKAGE"))
        // The only thing that may come first is Android's own "Allow from this source" switch, once.
        assertTrue(src.contains("ACTION_MANAGE_UNKNOWN_APP_SOURCES"))
        assertFalse(src.contains("requestPermissions"))
    }

    @Test fun anApkPassedToPersonalServerIsPassedOnToTheInstallerNeverShown() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("ApkInstaller.isPackage"))
        assertTrue(main.contains("ApkInstaller.openUri"))
        // The document viewer no longer has an APK page with its own Install button.
        assertFalse(source("DocumentViewerActivity.kt").contains("ApkInstaller"))
        // A tap in a list goes to the installer before any viewer is looked for.
        val open = source("ViewerOpenCoordinator.kt")
        assertTrue(open.indexOf("ApkInstaller.isApk") in 1 until open.indexOf("route(activity, uriFor(activity, chosen)"))
    }

    @Test fun theManifestAllowsInstalling() {
        assertTrue(manifest.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        // the permission is asked for in the system's own screen; the app must not request it at run time
        assertFalse(source("ApkInstaller.kt").contains("requestPermissions"))
    }

    @Test fun anApkIsKnownToTheFileTypeTable() {
        val classify = source("FileClassifier.kt")
        assertTrue(classify.contains("\"apk\""))
    }
}
