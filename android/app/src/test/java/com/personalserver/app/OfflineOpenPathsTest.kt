package com.personalserver.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * "I can't open an offline file later": files saved offline live in filesDir/offline/files, and FileProvider refuses to make an
 * address for a file in a folder that file_paths.xml does not list. These tests keep the two in step.
 */
class OfflineOpenPathsTest {

    private fun appDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            for (base in listOf("src/main", "app/src/main")) File(d, base).takeIf { it.isDirectory }?.let { return it }
            d = d.parentFile
        }
        error("app/src/main not found")
    }

    private val paths = File(appDir(), "res/xml/file_paths.xml").readText()
    private fun source(rel: String) = File(appDir(), "java/com/personalserver/app/$rel").readText()

    private fun filesPathEntries() = Regex("""<files-path\s+name="([^"]+)"\s+path="([^"]+)"""").findAll(paths).map { it.groupValues[2] }.toList()
    private fun cachePathEntries() = Regex("""<cache-path\s+name="([^"]+)"\s+path="([^"]+)"""").findAll(paths).map { it.groupValues[2] }.toList()

    @Test fun theOfflineFolderIsListedForSharing() {
        // AppServices builds OfflineStore(File(filesDir, "offline")), and the store keeps its files in "<root>/files"
        assertTrue(source("fm/AppServices.kt").contains("""OfflineStore(File(app.filesDir, "offline"))"""))
        assertTrue(source("storage/OfflineStore.kt").contains("""private val files = File(root, "files")"""))
        assertTrue("offline/files/ must be a files-path", filesPathEntries().any { it.trimEnd('/') == "offline/files" })
    }

    @Test fun theOlderDriveOfflineFolderIsListedToo() {
        assertTrue(source("hub/GoogleDrive.kt").contains("""File(app.filesDir, "drive-offline")"""))
        assertTrue(filesPathEntries().any { it.trimEnd('/') == "drive-offline" })
    }

    @Test fun theVaultViewingFolderIsListed() {
        assertTrue(source("fm/BrowseScreen.kt").contains("""File(activity.cacheDir, "vault-open")"""))
        assertTrue(cachePathEntries().any { it.trimEnd('/') == "vault-open" })
    }

    @Test fun openingFallsBackToACopyWhenAFolderIsNotListed() {
        val coordinator = source("ViewerOpenCoordinator.kt")
        assertTrue("uriFor must catch the FileProvider refusal", coordinator.contains("IllegalArgumentException"))
        assertTrue(coordinator.contains("ShareCache"))
    }
}
