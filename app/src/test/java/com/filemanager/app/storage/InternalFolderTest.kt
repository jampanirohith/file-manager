package com.filemanager.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The hidden folder that holds the bin and Common Storage was called .UniversalFiles; it is now .FileManager and old data moves over. */
class InternalFolderTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun root(name: String) = tmp.newFolder(name)

    @Test fun bothNamesAreRecognisedAsTheAppsOwn() {
        assertTrue(LocalStorageProvider.isInternalName(".FileManager")); assertTrue(LocalStorageProvider.isInternalName(".UniversalFiles"))
        assertFalse(LocalStorageProvider.isInternalName("Download")); assertFalse(LocalStorageProvider.isInternalName(".filemanager-notes"))
        assertEquals(".FileManager", LocalStorageProvider.INTERNAL_DIR)
    }

    @Test fun withNothingThereTheNewFolderIsJustNamed() {
        val r = root("a")
        assertEquals(File(r, ".FileManager"), LocalStorageProvider.internalDir(r))
        assertFalse("not created until used", File(r, ".FileManager").exists())
    }

    @Test fun anOldFolderIsRenamedWithEverythingInIt() {
        val r = root("b")
        File(r, ".UniversalFiles/trash/x.txt").also { it.parentFile.mkdirs(); it.writeText("kept") }
        File(r, ".UniversalFiles/CommonStorage/c.bin").also { it.parentFile.mkdirs(); it.writeText("common") }
        val dir = LocalStorageProvider.internalDir(r)
        assertEquals("kept", File(dir, "trash/x.txt").readText()); assertEquals("common", File(dir, "CommonStorage/c.bin").readText())
        assertFalse(File(r, ".UniversalFiles").exists())
    }

    @Test fun ifBothExistTheOldFilesAreMovedAcrossWithoutReplacingAnything() {
        val r = root("c")
        File(r, ".FileManager/new.txt").also { it.parentFile.mkdirs(); it.writeText("new") }
        File(r, ".FileManager/same.txt").writeText("current")
        File(r, ".UniversalFiles/old.txt").also { it.parentFile.mkdirs(); it.writeText("old") }
        File(r, ".UniversalFiles/same.txt").writeText("stale")
        File(r, ".UniversalFiles/sub/deep.txt").also { it.parentFile.mkdirs(); it.writeText("deep") }
        LocalStorageProvider.migrateInternalDir(r)
        val dir = File(r, ".FileManager")
        assertEquals("new", File(dir, "new.txt").readText()); assertEquals("old", File(dir, "old.txt").readText())
        assertEquals("what is there now is never replaced", "current", File(dir, "same.txt").readText())
        assertEquals("deep", File(dir, "sub/deep.txt").readText())
    }

    @Test fun aFolderOnBothSidesIsMergedAndTheOldOneRemovedWhenNothingIsLeft() {
        val r = root("f")
        File(r, ".FileManager/trash/new.txt").also { it.parentFile.mkdirs(); it.writeText("n") }
        File(r, ".UniversalFiles/trash/old.txt").also { it.parentFile.mkdirs(); it.writeText("o") }
        assertTrue(LocalStorageProvider.migrateInternalDir(r))
        assertEquals("n", File(r, ".FileManager/trash/new.txt").readText()); assertEquals("o", File(r, ".FileManager/trash/old.txt").readText())
        assertFalse(File(r, ".UniversalFiles").exists())
    }

    @Test fun runningItAgainChangesNothing() {
        val r = root("d")
        File(r, ".UniversalFiles/a.txt").also { it.parentFile.mkdirs(); it.writeText("a") }
        LocalStorageProvider.migrateInternalDir(r)
        LocalStorageProvider.migrateInternalDir(r)
        assertEquals("a", File(r, ".FileManager/a.txt").readText()); assertFalse(File(r, ".UniversalFiles").exists())
    }

    @Test fun aMissingRootDoesNotThrow() {
        val gone = File(tmp.root, "nowhere")
        LocalStorageProvider.migrateInternalDir(gone)
        assertEquals(File(gone, ".FileManager"), LocalStorageProvider.internalDir(gone))
    }

    @Test fun theBinStillFindsItemsDeletedBeforeTheRename() {
        val r = root("e")
        File(r, ".UniversalFiles/trash").mkdirs()
        val moved = LocalStorageProvider.internalDir(r)
        assertTrue(File(moved, "trash").isDirectory)
    }
}
