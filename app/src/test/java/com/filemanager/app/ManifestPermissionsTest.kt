package com.filemanager.app

import org.junit.Assert.assertEquals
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
                "WRITE_EXTERNAL_STORAGE",            // Save to Downloads / file manager writes on Android 9 (maxSdkVersion 28)
                "READ_EXTERNAL_STORAGE",             // file manager, Android 12 and older (maxSdkVersion 32)
                "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", // limited mode on Android 13+ (photos, videos, audio only)
                "MANAGE_EXTERNAL_STORAGE",           // "All files access" for the file manager, Android 11+; see README "Permissions"
                "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK", // background music
                "FOREGROUND_SERVICE_DATA_SYNC",      // a copy / move / delete that continues in the background
                "POST_NOTIFICATIONS",                // the playback, transfer and "available to paired devices" notifications
                "ACCESS_NETWORK_STATE",              // is the connection metered (Google Drive on mobile data setting)
                "ACCESS_LOCAL_NETWORK",              // Android 17+: runtime permission to reach and listen for paired devices on the Wi-Fi
                "CHANGE_WIFI_MULTICAST_STATE",       // mDNS discovery of paired devices
                "FOREGROUND_SERVICE_CONNECTED_DEVICE", // "Make this device available"
                "SET_WALLPAPER",                     // "Set as wallpaper" in the picture viewer (a normal permission: granted at install, never asked)
                "WAKE_LOCK",                         // 3.8: a CPU and Wi-Fi lock held only while a copy runs, so a drop to sleep does not cancel it
                "REQUEST_INSTALL_PACKAGES",          // 3.8: lets File Manager be switched on under "Install unknown apps" and hand an APK to Android's installer
                "USE_BIOMETRIC",                     // 3.8: the private vault unlocks with the phone's fingerprint, face or screen lock
                "QUERY_ALL_PACKAGES",                // 3.8: the storage analyzer lists installed apps (including system apps) to show their size
                "PACKAGE_USAGE_STATS",               // 3.8: app, data and cache sizes; a special access the person switches on in Android's settings
                "REQUEST_DELETE_PACKAGES"            // 3.8: lets the analyzer hand an app to Android's own uninstall screen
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
    fun exactlyOneActivityIsTheLauncher() {
        assertEquals(1, Regex("android.intent.category.LAUNCHER").findAll(manifest).count())
        // The launcher is the file manager; the Open-with router must stay free of a launcher entry.
        val launcher = Regex("""<activity\s[^>]*?android:name="([^"]+)"[^>]*>(?:(?!</activity>).)*?android.intent.category.LAUNCHER""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.groupValues?.get(1)
        assertEquals(".fm.FileManagerActivity", launcher)
    }

    @Test
    fun theTransferServiceIsPrivateAndTyped() {
        val service = Regex("""<service\s[^>]*?android:name="\.fm\.TransferService"[^>]*?/>""", RegexOption.DOT_MATCHES_ALL).find(manifest)?.value.orEmpty()
        assertTrue(service.contains("""android:exported="false""""))
        assertTrue(service.contains("""android:foregroundServiceType="dataSync""""))
    }

    @Test
    fun theHostServiceIsPrivateAndTyped() {
        val service = Regex("""<service\s[^>]*?android:name="\.hub\.HostService"[^>]*?/>""", RegexOption.DOT_MATCHES_ALL).find(manifest)?.value.orEmpty()
        assertTrue(service.contains("""android:exported="false""""))
        assertTrue(service.contains("""android:foregroundServiceType="connectedDevice""""))
    }

    @Test
    fun noBluetoothLocationOrCameraPermissionIsDeclared() {
        for (banned in listOf("CAMERA", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "BLUETOOTH", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "BLUETOOTH_ADVERTISE", "NEARBY_WIFI_DEVICES",
            "WRITE_SETTINGS", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "RECEIVE_BOOT_COMPLETED", "READ_CONTACTS", "RECORD_AUDIO")) {
            assertTrue("$banned must not be declared", banned !in declared)
        }
    }

    @Test
    fun onlyTheLauncherTheRouterAndTheMediaServiceAcceptOutsideIntents() {
        val exported = Regex("""<(activity|service)\s[^>]*?android:name="([^"]+)"[^>]*?android:exported="true"""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifest).map { it.groupValues[2] }.toList()
        assertEquals(listOf(".fm.FileManagerActivity", ".MainActivity", ".PlaybackService"), exported)
    }
}
