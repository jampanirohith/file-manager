package com.filemanager.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The saved structure of Photos / Videos / Audio ... (3.6): the first screen comes from a small file, the real list is read after. */
class CategoryIndex36Test {
    @get:Rule val tmp = TemporaryFolder()

    private val owner = CategoryIndex.Owner("/storage/emulated/0", "Phone", Capabilities.FULL)

    private fun index(dir: File = File(tmp.root, "idx"), clock: () -> Long = { 1_000L }, known: Boolean = true) =
        CategoryIndex(dir, clock) { if (known && it == "phone") owner else null }

    private fun row(name: String, size: Long = 100, modified: Long = 5, duration: Long = 0) = CategoryIndex.rebuild(
        "phone", owner, "/storage/emulated/0/DCIM/$name", name, size, modified, "image/jpeg", duration
    )

    @Test fun aSavedListComesBackAfterARestartWithTheSameRows() {
        val items = listOf(row("a.jpg"), row("b.jpg", size = 2000, duration = 4500))
        index().put("images", items)
        val back = index().peek("images")!!
        assertEquals(items, back.items)
        assertEquals(1_000L, back.builtAt)
    }

    @Test fun nothingIsSavedYetAnswersNull() {
        assertNull(index().peek("videos"))
    }

    @Test fun anUnchangedListIsNotWrittenAgainAndSaysSo() {
        val i = index()
        val items = listOf(row("a.jpg"), row("b.jpg"))
        i.put("images", items)
        val file = File(tmp.root, "idx/images.idx")
        val stamp = file.lastModified()
        file.setLastModified(stamp - 10_000)
        val changed = i.update("images", items.map { it.copy() })
        assertFalse(changed)
        assertEquals("no write for an unchanged gallery", stamp - 10_000, file.lastModified())
    }

    @Test fun aNewRenamedOrResizedFileCountsAsAChange() {
        val i = index()
        i.put("images", listOf(row("a.jpg")))
        assertTrue(i.update("images", listOf(row("a.jpg"), row("b.jpg"))))
        assertTrue(i.update("images", listOf(row("a.jpg"), row("b.jpg", size = 999))))
        assertTrue(i.update("images", listOf(row("a.jpg"), row("c.jpg", size = 999))))
        assertFalse(i.update("images", listOf(row("a.jpg"), row("c.jpg", size = 999))))
    }

    @Test fun aRowOfAStorageThatIsNotMountedAnyMoreIsLeftOut() {
        index().put("images", listOf(row("a.jpg")))
        val without = index(known = false).peek("images")!!
        assertTrue(without.items.isEmpty())
    }

    @Test fun aDamagedFileIsDroppedInsteadOfCrashing() {
        index().put("images", listOf(row("a.jpg")))
        File(tmp.root, "idx/images.idx").writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        assertNull(index().peek("images"))
        assertFalse("the damaged copy is removed", File(tmp.root, "idx/images.idx").exists())
    }

    @Test fun clearingThrowsEverythingAway() {
        val i = index()
        i.put("images", listOf(row("a.jpg")))
        i.put("videos", listOf(row("v.mp4")))
        assertTrue(i.size() > 0)
        i.clear()
        assertEquals(0L, i.size())
        assertNull(i.inMemory("images"))
        assertNull(index().peek("videos"))
    }

    @Test fun theSignatureTellsDifferentListsApart() {
        val a = CategoryIndex.signatureOf(listOf(row("a.jpg")))
        val b = CategoryIndex.signatureOf(listOf(row("a.jpg", modified = 6)))
        assertTrue(a != b)
        assertEquals(a, CategoryIndex.signatureOf(listOf(row("a.jpg"))))
        assertNotNull(IndexSnapshot("x", listOf(row("a.jpg")), 1).signature)
    }
}
