package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SortingAndPathUtilTest {
    private fun f(name: String, size: Long = 1, date: Long = 0) = StorageItem("s", name, null, name, false, size, date)
    private fun d(name: String) = StorageItem("s", name, null, name, true)
    private fun sorted(spec: SortSpec, vararg items: StorageItem) = items.sortedWith(spec.comparator()).map { it.name }

    @Test fun foldersAlwaysFirst() {
        assertEquals(listOf("zeta", "a.txt"), sorted(SortSpec(SortKey.NAME), f("a.txt"), d("zeta")))
        assertEquals(listOf("zeta", "b.txt", "a.txt"), sorted(SortSpec(SortKey.NAME, false), f("a.txt"), d("zeta"), f("b.txt")))
    }
    @Test fun nameSortIsNatural() = assertEquals(listOf("a2", "a10"), sorted(SortSpec(), f("a10"), f("a2")))
    @Test fun sizeSortAscendingAndDescending() {
        assertEquals(listOf("s", "m", "l"), sorted(SortSpec(SortKey.SIZE), f("l", 30), f("s", 1), f("m", 5)))
        assertEquals(listOf("l", "m", "s"), sorted(SortSpec(SortKey.SIZE, false), f("l", 30), f("s", 1), f("m", 5)))
    }
    @Test fun dateSort() = assertEquals(listOf("old", "new"), sorted(SortSpec(SortKey.DATE), f("new", date = 9), f("old", date = 1)))
    @Test fun typeSortGroupsByExtension() = assertEquals(listOf("a.jpg", "z.jpg", "b.pdf"), sorted(SortSpec(SortKey.TYPE), f("b.pdf"), f("z.jpg"), f("a.jpg")))
    @Test fun tiesFallBackToName() = assertEquals(listOf("a", "b"), sorted(SortSpec(SortKey.SIZE), f("b", 5), f("a", 5)))
    @Test fun sortSpecRoundTrips() {
        for (k in SortKey.values()) for (asc in listOf(true, false)) assertEquals(SortSpec(k, asc), SortSpec.decode(SortSpec(k, asc).encode()))
        assertEquals(SortSpec(), SortSpec.decode(null))
        assertEquals(SortSpec(), SortSpec.decode("garbage"))
    }
    @Test fun hiddenFilter() {
        val items = listOf(f("a"), f(".b"))
        assertEquals(1, ItemFilter.visible(items, false).size)
        assertEquals(2, ItemFilter.visible(items, true).size)
    }
    @Test fun nameFilterIgnoresCase() = assertEquals(listOf("Report.pdf"), ItemFilter.byName(listOf(f("Report.pdf"), f("x")), "rep").map { it.name })

    @Test fun formatSize() {
        assertEquals("", PathUtil.formatSize(-1))
        assertEquals("0 B", PathUtil.formatSize(0))
        assertEquals("1023 B", PathUtil.formatSize(1023))
        assertEquals("1 KB", PathUtil.formatSize(1024))
        assertEquals("1.5 MB", PathUtil.formatSize(1_572_864))
        assertEquals("2.0 GB", PathUtil.formatSize(2L * 1024 * 1024 * 1024))
    }
    @Test fun capacityUsesDecimalUnitsLikePhoneSettings() {
        assertEquals("38.8 GB", PathUtil.formatCapacity(38_800_000_000L))
        assertEquals("64.0 GB", PathUtil.formatCapacity(64_000_000_000L))
        assertEquals("223 GB", PathUtil.formatCapacity(223_000_000_000L))
        assertEquals("1.0 TB", PathUtil.formatCapacity(1_000_000_000_000L))
        assertEquals("—", PathUtil.formatCapacity(-1))
        assertEquals("999 B", PathUtil.formatCapacity(999))
    }
    @Test fun splitName() {
        assertEquals("a.b" to "txt", PathUtil.splitName("a.b.txt"))
        assertEquals(".bashrc" to "", PathUtil.splitName(".bashrc"))
        assertEquals("README" to "", PathUtil.splitName("README"))
        assertEquals("x." to "", PathUtil.splitName("x."))
    }
    @Test fun nameProblems() {
        assertEquals("Enter a name", PathUtil.nameProblem("  ", emptyList()))
        assertEquals("A name can't contain /", PathUtil.nameProblem("a/b", emptyList()))
        assertEquals("That name is already used", PathUtil.nameProblem("A.txt", listOf("a.txt")))
        assertNull(PathUtil.nameProblem("a.txt", listOf("a.txt"), current = "a.txt"))
        assertNull(PathUtil.nameProblem("fresh", listOf("a.txt")))
        assertTrue(PathUtil.nameProblem("x".repeat(300), emptyList()) != null)
    }
    @Test fun summaryText() {
        assertEquals("1 folder · 2 files · 3 KB", PathUtil.summary(listOf(d("a"), f("b", 1024), f("c", 2048))))
        assertEquals("1 file", PathUtil.summary(listOf(f("a", -1))))
    }
    @Test fun capabilitiesBehaveLikeASet() {
        val c = Capabilities.of(Capability.READ) + Capability.WRITE
        assertTrue(c.has(Capability.WRITE)); assertTrue(!(c - Capability.WRITE).has(Capability.WRITE))
        assertTrue(!Capabilities.NONE.has(Capability.READ))
    }
    @Test fun storageInfoFractions() {
        assertEquals(0f, StorageInfo(-1, -1).usedFraction, 0f)
        assertEquals(0.5f, StorageInfo(100, 50).usedFraction, 0.001f)
    }
}
