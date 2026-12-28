package com.filemanager.app.analyzer

import com.filemanager.app.storage.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class AnalyzerTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- Treemap -----------------------------------------------------------------------------------------------------

    private fun check(values: List<Long>, w: Float, h: Float) {
        val rects = Treemap.layout(values, 0f, 0f, w, h)
        assertEquals(values.size, rects.size)
        val total = values.filter { it > 0 }.sum().toDouble()
        var areaSum = 0.0
        for ((i, r) in rects.withIndex()) {
            if (values[i] <= 0) { assertEquals("a zero value gets no area", 0f, r.area, 0f); continue }
            assertTrue("inside the box: $r", r.x >= -0.01f && r.y >= -0.01f && r.x + r.w <= w + 0.05f && r.y + r.h <= h + 0.05f)
            val expected = values[i] / total * w * h
            assertEquals("area in proportion to the value", expected, r.area.toDouble(), expected * 0.001 + 0.05)
            areaSum += r.area
        }
        assertEquals("the tiles fill the box", w * h.toDouble(), areaSum, w * h * 0.001)
        // no two tiles overlap
        val live = rects.filterIndexed { i, _ -> values[i] > 0 }
        for (a in live.indices) for (b in a + 1 until live.size) {
            val p = live[a]; val q = live[b]
            val ox = minOf(p.x + p.w, q.x + q.w) - maxOf(p.x, q.x); val oy = minOf(p.y + p.h, q.y + q.h) - maxOf(p.y, q.y)
            assertFalse("tiles overlap: $p $q", ox > 0.05f && oy > 0.05f)
        }
    }

    @Test fun tilesFillTheBoxInProportionWithoutOverlap() {
        check(listOf(6, 6, 4, 3, 2, 2, 1), 600f, 400f)
        check(listOf(1), 100f, 100f)
        check(listOf(5, 5), 300f, 100f)
        check(listOf(1_000_000_000_000L, 1, 1, 1), 400f, 400f)
        check(List(300) { (it % 17 + 1).toLong() * 1000 }, 360f, 720f)
    }

    @Test fun randomInputsKeepTheInvariants() {
        val random = Random(42)
        repeat(60) {
            val values = List(random.nextInt(1, 40)) { if (random.nextInt(8) == 0) 0L else random.nextLong(1, 10_000_000_000L) }
            if (values.any { it > 0 }) check(values, random.nextInt(50, 900).toFloat(), random.nextInt(50, 900).toFloat())
        }
    }

    @Test fun emptyZeroAndNegativeInputsGiveNoSizeAndNeverCrash() {
        assertTrue(Treemap.layout(emptyList(), 0f, 0f, 100f, 100f).isEmpty())
        assertTrue(Treemap.layout(listOf(0L, -5L), 0f, 0f, 100f, 100f).all { it.area == 0f })
        assertTrue(Treemap.layout(listOf(1L, 2L), 0f, 0f, 0f, 100f).all { it.area == 0f })
        assertTrue(Treemap.layout(listOf(1L, 2L), 0f, 0f, 100f, -1f).all { it.area == 0f })
    }

    @Test fun theBiggestValueGetsTheBiggestTileAndOrderOfResultsFollowsTheInput() {
        val values = listOf(10L, 500L, 40L)
        val r = Treemap.layout(values, 0f, 0f, 200f, 200f)
        assertTrue(r[1].area > r[2].area && r[2].area > r[0].area)
    }

    @Test fun tilesStayReasonablySquare() {
        val r = Treemap.layout(List(20) { 100L }, 0f, 0f, 400f, 400f)
        for (t in r) assertTrue("aspect ${t.w / t.h}", t.w / t.h in 0.25f..4f)
    }

    @Test fun aTapFindsTheTileUnderTheFinger() {
        val r = Treemap.layout(listOf(3L, 1L), 0f, 0f, 400f, 100f)
        assertTrue(r[0].contains(10f, 10f)); assertFalse(r[0].contains(399f, 99f)); assertTrue(r[1].contains(399f, 50f))
    }

    // ---- Breakdown ---------------------------------------------------------------------------------------------------

    @Test fun theOverviewGroupsByKindAndKeepsTheRemainderAsSystem() {
        val slices = Breakdown.build(1_000, mapOf(Category.IMAGES to 300L, Category.VIDEOS to 200L, Category.AUDIO to 0L, Category.OTHER to 50L), 150L)
        assertEquals(listOf("images", "videos", "apps", "system", "other").sorted(), slices.map { it.id }.sorted())
        assertEquals("sorted biggest first", slices.map { it.bytes }.sortedDescending(), slices.map { it.bytes })
        assertEquals(1_000L, slices.sumOf { it.bytes })
        assertEquals(300L, slices.single { it.id == Breakdown.SYSTEM }.bytes)
        assertEquals("System and other", slices.single { it.id == Breakdown.SYSTEM }.label)
    }

    @Test fun withoutUsageAccessTheRemainderIsLabelledAsIncludingApps() {
        val slices = Breakdown.build(1_000, mapOf(Category.IMAGES to 300L), -1L)
        assertTrue(slices.none { it.id == Breakdown.APPS })
        assertEquals("Apps, system and other", slices.single { it.id == Breakdown.SYSTEM }.label)
    }

    @Test fun anUnknownTotalOrMoreFilesThanTheTotalNeverGivesANegativeSlice() {
        assertTrue(Breakdown.build(-1, mapOf(Category.IMAGES to 10L), 5L).none { it.id == Breakdown.SYSTEM })
        assertTrue(Breakdown.build(10, mapOf(Category.IMAGES to 50L), 5L).none { it.bytes <= 0 })
        assertTrue(Breakdown.build(0, emptyMap(), -1L).isEmpty())
    }

    @Test fun downloadsIsAPlaceNotASliceSoNothingIsCountedTwice() {
        assertTrue(Breakdown.build(100, mapOf(Category.DOWNLOADS to 40L), -1L).none { it.id == "downloads" })
    }

    // ---- The scan ----------------------------------------------------------------------------------------------------

    private fun file(dir: File, name: String, size: Int): File = File(dir, name).also { it.parentFile.mkdirs(); it.writeBytes(ByteArray(size)) }

    @Test fun aScanAddsUpFoldersAndKinds() {
        val root = tmp.newFolder("root")
        file(root, "DCIM/a.jpg", 1000); file(root, "DCIM/b.png", 500); file(root, "Movies/v.mp4", 4000); file(root, "Music/s.mp3", 700)
        file(root, "Download/doc.pdf", 300); file(root, "Download/x.zip", 200); file(root, "notes.txt", 10)
        val r = StorageScan().run(root, downloadsDir = File(root, "Download"))
        assertEquals(1500L, r.byCategory[Category.IMAGES]); assertEquals(4000L, r.byCategory[Category.VIDEOS]); assertEquals(700L, r.byCategory[Category.AUDIO])
        assertEquals(500L, r.downloadsBytes)
        assertEquals(7, r.files); assertEquals(5, r.folders)
        assertEquals(1000L + 500 + 4000 + 700 + 300 + 200 + 10, r.root.size)
        assertEquals(r.totalBytes, r.root.size)
        assertFalse(r.partial)
        assertEquals("the biggest first", "v.mp4", r.largest[null]!!.first().name)
        assertEquals("a.jpg", r.largest[Category.IMAGES]!!.first().name)
        assertEquals("Movies", r.root.children!!.first().name)
    }

    @Test fun aHugeFolderKeepsOnlyItsBiggestFilesAndSumsTheRest() {
        val root = tmp.newFolder("many")
        repeat(500) { file(root, "f$it.bin", it + 1) }
        val r = StorageScan(keepFilesPerFolder = 10).run(root)
        val kids = r.root.children!!
        assertEquals(11, kids.size)
        val summary = kids.single { it.isSummary }
        assertEquals(490, summary.smaller)
        assertEquals((1..500).sum().toLong(), r.root.size)
        assertEquals((1..490).sum().toLong(), summary.size)
        assertTrue("a summary cannot be opened", summary.children == null)
    }

    @Test fun skippedFoldersAndUnreadableOnesAreNotCountedAndDoNotStopTheScan() {
        val root = tmp.newFolder("skip")
        file(root, "Android/data/com.x/big.bin", 9999); file(root, "keep/a.bin", 10)
        val r = StorageScan().run(root, skip = { it.name == "Android" })
        assertEquals(10L, r.root.size)
        val sealed = File(root, "sealed").also { it.mkdirs() }
        file(sealed, "z.bin", 5)
        if (sealed.setReadable(false) && !sealed.canRead()) {
            val r2 = StorageScan().run(root, skip = { it.name == "Android" })
            assertEquals(1, r2.unreadable)
            sealed.setReadable(true)
        } else sealed.setReadable(true)
    }

    @Test fun aScanThatIsCancelledOrOutOfTimeSaysItsNumbersAreALowerBound() {
        val root = tmp.newFolder("cancel")
        repeat(20) { file(root, "d$it/f.bin", 10) }
        var calls = 0
        val r = StorageScan().run(root, cancelled = { calls++ > 5 })
        assertTrue(r.partial)
        var now = 0L
        val slow = StorageScan(budgetMs = 100, clock = { now.also { now += 60 } }).run(root)
        assertTrue(slow.partial)
        val capped = StorageScan(maxEntries = 5).run(root)
        assertTrue(capped.partial)
    }

    @Test fun aLinkBackUpTheTreeIsNotFollowed() {
        val root = tmp.newFolder("loop")
        file(root, "a/f.bin", 100)
        try { Files.createSymbolicLink(File(root, "a/back").toPath(), root.toPath()) } catch (_: Exception) { return } // links are not available here
        val r = StorageScan().run(root)
        assertEquals(100L, r.root.size)
    }

    @Test fun anEmptyOrMissingRootGivesAnEmptyResult() {
        assertEquals(0L, StorageScan().run(tmp.newFolder("empty")).root.size)
        val r = StorageScan().run(File(tmp.root, "does-not-exist"))
        assertEquals(0L, r.root.size); assertEquals(1, r.unreadable)
    }

    // ---- Apps --------------------------------------------------------------------------------------------------------

    private fun app(label: String, pkg: String, system: Boolean, app: Long, data: Long, cache: Long) = AppEntry(label, pkg, system, app, data, cache)
    private val apps = listOf(
        app("Camera", "com.cam", false, 100, 900, 300), app("Maps", "com.maps", false, 500, 100, 50),
        app("Android System", "android", true, 5000, 0, 0), app("Zed", "org.zed", false, -1, -1, -1), app("alpha", "org.alpha", false, 10, 10, 900)
    )

    @Test fun systemAppsAreHiddenUntilAsked() {
        assertTrue(AppFilter.apply(apps, false, "", AppSort.NAME).none { it.isSystem })
        assertTrue(AppFilter.apply(apps, true, "", AppSort.NAME).any { it.isSystem })
    }

    @Test fun theListSortsBySizeCacheOrNameAndTheSearchMatchesNameAndPackage() {
        assertEquals(listOf("Camera", "Maps", "alpha", "Zed"), AppFilter.apply(apps, false, "", AppSort.SIZE).map { it.label })
        assertEquals(listOf("alpha", "Camera", "Maps", "Zed"), AppFilter.apply(apps, false, "", AppSort.CACHE).map { it.label })
        assertEquals(listOf("alpha", "Camera", "Maps", "Zed"), AppFilter.apply(apps, false, "", AppSort.NAME).map { it.label })
        assertEquals(listOf("Camera"), AppFilter.apply(apps, false, " CAM ", AppSort.NAME).map { it.label })
        assertEquals(listOf("Maps"), AppFilter.apply(apps, false, "com.maps", AppSort.NAME).map { it.label })
        assertTrue(AppFilter.apply(apps, false, "nothing like this", AppSort.NAME).isEmpty())
    }

    @Test fun anAppWithUnknownSizesIsNotCountedAsZero() {
        val unknown = apps.single { it.label == "Zed" }
        assertEquals(-1L, unknown.totalBytes); assertFalse(unknown.hasSizes)
        assertEquals(1000L + 600 + 20, AppFilter.total(apps.filter { !it.isSystem && it.hasSizes }) { it.totalBytes })
        assertEquals(-1L, AppFilter.total(listOf(unknown)) { it.totalBytes })
        assertEquals(-1L, AppFilter.total(emptyList()) { it.totalBytes })
    }

    @Test fun theAppsPagesUseOnlyAndroidsOwnScreensAndNeverAskForDeviceAdmin() {
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
        val src = File(dir, "src/main/java/com/filemanager/app/analyzer/AppStorage.kt").readText()
        assertTrue(src.contains("ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertTrue(src.contains("ACTION_USAGE_ACCESS_SETTINGS"))
        assertTrue(src.contains("ACTION_CLEAR_APP_CACHE"))
        assertFalse(File(dir, "src/main/AndroidManifest.xml").readText().contains("BIND_DEVICE_ADMIN"))
    }
}
