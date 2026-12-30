package com.personalserver.app

import com.personalserver.app.analyzer.Breakdown
import com.personalserver.app.analyzer.Slice
import com.personalserver.app.storage.Category
import com.personalserver.app.storage.DisplaySize
import com.personalserver.app.storage.FmSettings
import com.personalserver.app.storage.MapKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** The share sheet entries, the vault tap, the display size and the order of the storage rows. */
class ShareSheetAndStorageRowsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/personalserver/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private fun manifest() = File(appDir, "src/main/AndroidManifest.xml").readText()

    // ---- Share sheet: two entries ------------------------------------------------------------------------------------

    @Test fun theShareSheetOffersViewAndSaveAsTwoSeparateEntries() {
        val m = manifest()
        val alias = m.substringAfter("<activity-alias").substringBefore("</activity-alias>")
        assertTrue(alias.contains("android:name=\".ShareViewAlias\""))
        assertTrue(alias.contains("android:targetActivity=\".MainActivity\""))
        assertTrue(alias.contains("@string/share_view_label"))
        assertTrue(alias.contains("android.intent.action.SEND\"") && alias.contains("android.intent.action.SEND_MULTIPLE"))
        val save = m.substringAfter("android:name=\".ShareSaveActivity\"").substringBefore("</activity>")
        assertTrue(save.contains("@string/share_save_label"))
        assertTrue(save.contains("android.intent.action.SEND\"") && save.contains("android.intent.action.SEND_MULTIPLE"))
        // the router itself now only answers Open with, so the two share entries are never the same one twice
        val router = m.substringAfter("android:name=\".MainActivity\"").substringBefore("</activity>")
        assertFalse(router.contains("android.intent.action.SEND"))
        val strings = File(appDir, "src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains(">View in Personal Server<") && strings.contains(">Save to Personal Server<"))
    }

    @Test fun savingSharedFilesUsesTheNormalFolderBrowserInsteadOfANewScreen() {
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("fun receiveShared(batch: File)"))
        assertTrue(browse.contains("\"Save here\""))
        assertTrue(source("fm/PersonalServerActivity.kt").contains("ShareStaging.resolve("))
        assertTrue(source("ShareSaveActivity.kt").contains("PersonalServerActivity.ACTION_SAVE_SHARED"))
    }

    @Test fun sharedFilesAreCopiedIntoOneBatchFolderWithTheirOwnNames() {
        val root = tmp.newFolder("share-in")
        val staged = ShareStaging.stage(root, listOf(
            ShareStaging.Source("a.txt") { ByteArrayInputStream("one".toByteArray()) },
            ShareStaging.Source("a.txt") { ByteArrayInputStream("two".toByteArray()) },
            ShareStaging.Source("dir/evil:name?.pdf") { ByteArrayInputStream("pdf".toByteArray()) }
        ), now = 1000L)
        assertEquals(3, staged.copied); assertEquals(0, staged.failed); assertFalse(staged.cancelled)
        assertEquals(root.canonicalFile, staged.batch.canonicalFile.parentFile)
        val names = staged.batch.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("a (1).txt", "a.txt", "evil_name_.pdf"), names)
        assertEquals("one", File(staged.batch, "a.txt").readText())
        assertTrue("no half-copied file is left", names.none { it.startsWith(".part") })
    }

    @Test fun aFileThatCannotBeReadIsCountedAndTheRestStillArrive() {
        val root = tmp.newFolder("share-in")
        val staged = ShareStaging.stage(root, listOf(
            ShareStaging.Source("bad.bin") { throw IOException("gone") },
            ShareStaging.Source("none.bin") { null },
            ShareStaging.Source("good.bin") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        ))
        assertEquals(1, staged.copied); assertEquals(2, staged.failed); assertEquals("gone", staged.firstError)
        assertEquals(listOf("good.bin"), staged.batch.list()!!.toList())
    }

    @Test fun nothingReadableLeavesNoFolderBehind() {
        val root = tmp.newFolder("share-in")
        val staged = ShareStaging.stage(root, listOf(ShareStaging.Source("x") { null }))
        assertEquals(0, staged.copied)
        assertFalse(staged.batch.exists())
    }

    @Test fun cancellingStopsAndRemovesWhatWasCopied() {
        val root = tmp.newFolder("share-in")
        var calls = 0
        val staged = ShareStaging.stage(root, listOf(
            ShareStaging.Source("a") { ByteArrayInputStream(byteArrayOf(1)) },
            ShareStaging.Source("b") { ByteArrayInputStream(byteArrayOf(2)) }
        ), cancelled = { calls++ >= 1 })
        assertTrue(staged.cancelled)
        assertFalse(staged.batch.exists())
    }

    @Test fun onlyAPlainBatchNameInsideTheShareFolderIsEverResolved() {
        val root = tmp.newFolder("share-in")
        val batch = File(root, "1000-abcdef12").also { it.mkdirs() }
        assertNotNull(ShareStaging.resolve(root, batch.name))
        assertNull(ShareStaging.resolve(root, null))
        assertNull(ShareStaging.resolve(root, "../outside"))
        assertNull(ShareStaging.resolve(root, "/data/data/x"))
        assertNull(ShareStaging.resolve(root, "missing-batch-1"))
        assertNull(ShareStaging.resolve(root, "1000-abcdef12/.."))
    }

    @Test fun oldBatchesAreRemovedAndNewOnesKept() {
        val root = tmp.newFolder("share-in")
        val old = File(root, "1-old00000").also { it.mkdirs(); File(it, "f").writeText("x"); it.setLastModified(1_000L) }
        val fresh = File(root, "2-new00000").also { it.mkdirs() }
        val removed = ShareStaging.cleanup(root, now = 1_000L + ShareStaging.MAX_AGE_MS + 1, maxAgeMs = ShareStaging.MAX_AGE_MS)
        assertEquals(1, removed)
        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }

    @Test fun sharedTextBecomesATextFileNamedAfterItsSubject() {
        assertEquals("Trip plan.txt", ShareStaging.textFileName("Trip plan", "body"))
        assertEquals("First line here.txt", ShareStaging.textFileName(null, "\nFirst line here\nsecond"))
        assertEquals("Shared text.txt", ShareStaging.textFileName("  ", "   "))
        assertEquals("notes.txt", ShareStaging.textFileName("notes.txt", "x"))
        assertEquals("a name that carries a path keeps only its last part", "b.txt", ShareStaging.textFileName("a/b", "x"))
    }

    @Test fun aPictureSharedWithoutAnExtensionGetsOneFromItsType() {
        assertEquals("photo.jpg", ShareStaging.withExtension("photo", "jpg"))
        assertEquals("photo.jpg", ShareStaging.withExtension("photo.jpg", "png"))
        assertEquals("photo", ShareStaging.withExtension("photo", null))
        assertEquals("archive.tar.gz", ShareStaging.withExtension("archive.tar.gz", "zip"))
    }

    // ---- Vault: locked until the phone says yes ----------------------------------------------------------------------

    @Test fun theVaultAsksForTheFingerprintOnEveryVisitAndLocksWhenLeft() {
        assertEquals(com.personalserver.app.vault.LockAfter.NOW, com.personalserver.app.vault.LockAfter.parse(null))
        val gate = source("fm/VaultGate.kt")
        assertFalse("no explanation dialog stands in front of the fingerprint prompt", gate.contains("private fun explain("))
        assertTrue(gate.contains("!session.exists() -> setUp(then)"))
        val activity = source("fm/PersonalServerActivity.kt")
        assertTrue(activity.contains("override fun vaultLeft()"))
        assertTrue(activity.contains("lockVaultUnlessBusy(); selectTab(Tab.HOME)"))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("host.vaultLeft()"))
        // a move that started in the vault keeps it open until the destination is chosen
        assertTrue(browse.contains("!holdsVaultItems()"))
    }

    @Test fun aStalePromptCannotBlockLaterTaps() {
        val auth = source("vault/DeviceAuth.kt")
        assertTrue(auth.contains("DOUBLE_TAP_MS"))
        assertTrue(auth.contains("if (prompt != generation) return"))
    }

    // ---- Display size ------------------------------------------------------------------------------------------------

    @Test fun theDisplaySizeIsMediumUnlessChosenOtherwise() {
        assertEquals(DisplaySize.MEDIUM, DisplaySize.DEFAULT)
        assertEquals(DisplaySize.MEDIUM, DisplaySize.parse(null))
        assertEquals(DisplaySize.MEDIUM, DisplaySize.parse("garbage"))
        assertEquals(DisplaySize.STANDARD, DisplaySize.parse("STANDARD"))
        val s = FmSettings(MapKeyValueStore())
        assertEquals(DisplaySize.MEDIUM, s.displaySize)
        s.displaySize = DisplaySize.LARGE
        assertEquals(DisplaySize.LARGE, s.displaySize)
        assertTrue(DisplaySize.COMPACT.scale < DisplaySize.MEDIUM.scale && DisplaySize.MEDIUM.scale < DisplaySize.STANDARD.scale && DisplaySize.STANDARD.scale < DisplaySize.LARGE.scale)
        assertEquals(0.95f, DisplaySize.MEDIUM.scale, 0f)
        assertEquals(1f, DisplaySize.STANDARD.scale, 0f)
    }

    @Test fun theDensityIsAlwaysWorkedOutFromThePhonesOwnAndStaysInRange() {
        assertEquals(288, FontScale.wantedDpi(320, 0.9f))
        assertEquals(320, FontScale.wantedDpi(320, 1f))
        assertEquals(352, FontScale.wantedDpi(320, 1.1f))
        assertEquals(120, FontScale.wantedDpi(100, 0.5f))
        assertEquals(640, FontScale.wantedDpi(900, 1.1f))
        // applying twice gives the same answer: it never builds up
        val once = FontScale.wantedDpi(420, 0.9f)
        assertEquals(once, FontScale.wantedDpi(420, 0.9f))
    }

    @Test fun theSettingsScreenOffersTheDisplaySize() {
        val s = source("fm/SettingsActivity.kt")
        assertTrue(s.contains("\"Display size\""))
        assertTrue(s.contains("FontScale.choose(choice)"))
    }

    // ---- Storage rows ------------------------------------------------------------------------------------------------

    @Test fun theStorageRowsAreAlwaysInTheSameOrderAsAndroids() {
        assertEquals(listOf("images", "videos", "audio", "documents", "archives", "apk", "apps", "other", "system"), Breakdown.DISPLAY_ORDER)
        val shuffled = listOf(
            Slice(Breakdown.SYSTEM, "System", 5L, null), Slice("apk", "APKs", 4L, Category.APK), Slice("images", "Images", 9L, Category.IMAGES),
            Slice(Breakdown.APPS, "Apps", 7L, null), Slice("videos", "Videos", 8L, Category.VIDEOS)
        )
        assertEquals(listOf("images", "videos", "apk", Breakdown.APPS, Breakdown.SYSTEM), Breakdown.inDisplayOrder(shuffled).map { it.id })
    }

    @Test fun theAnalyzerKeepsToTheFlatRowsOfTheReference() {
        val a = source("analyzer/StorageAnalyzerActivity.kt")
        assertTrue(a.contains("Phone storage"))
        assertTrue(a.contains(" used\"") && a.contains(" in total\""))
        assertTrue(a.contains("\"Folders\"") && a.contains("\"Largest files\"") && a.contains("\"Recently deleted\"") && a.contains("\"Clear cache\""))
        assertFalse("the folders page is a plain list, not a picture", a.contains("TreemapView("))
    }
}
