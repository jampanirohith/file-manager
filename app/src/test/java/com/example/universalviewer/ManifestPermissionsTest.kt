package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the permissions this app asks for. Adding one must be a deliberate edit of this list, with a reason, not a side effect.
 * It reads the source manifest; the merged manifest (which dependencies add to) is checked by the build, see README.
 */
class ManifestPermissionsTest {

    private val manifest: String by lazy {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.isFile }
        // Comments are explanations, not declarations.
        file.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
    }

    private val declared: Set<String> by lazy {
        Regex("""<uses-permission\s+android:name="([^"]+)"""").findAll(manifest).map { it.groupValues[1].removePrefix("android.permission.") }.toSet()
    }

    @Test
    fun theDeclaredPermissionsAreExactlyTheReviewedOnes() {
        assertEquals(
            setOf(
                "INTERNET",                          // HTML viewer, opt-in online resources only
                "WRITE_EXTERNAL_STORAGE",            // Save to Downloads on Android 9 (maxSdkVersion 28)
                "READ_EXTERNAL_STORAGE",             // optional neighbouring pictures, Android 12 and older (maxSdkVersion 32)
                "MANAGE_EXTERNAL_STORAGE",           // optional neighbouring pictures, Android 11+; see README "Permissions"
                "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK", // background music
                "POST_NOTIFICATIONS"                 // the playback notification
            ),
            declared
        )
    }

    @Test
    fun legacyStoragePermissionsStayCappedToTheVersionsThatNeedThem() {
        assertTrue(Regex("""WRITE_EXTERNAL_STORAGE"\s+android:maxSdkVersion="28"""").containsMatchIn(manifest))
        assertTrue(Regex("""READ_EXTERNAL_STORAGE"\s+android:maxSdkVersion="32"""").containsMatchIn(manifest))
    }

    @Test
    fun theAppIsAnOpenWithUtilityWithNoLauncherEntry() {
        assertFalse(manifest.contains("android.intent.category.LAUNCHER"))
    }

    @Test
    fun noViewerIsExportedExceptTheRouter() {
        // Only MainActivity (and the media service, which the system must bind) accept outside Intents.
        val exported = Regex("""<(activity|service)\s[^>]*?android:name="([^"]+)"[^>]*?android:exported="true"""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifest).map { it.groupValues[2] }.toList()
        assertEquals(listOf(".MainActivity", ".PlaybackService"), exported)
    }
}
