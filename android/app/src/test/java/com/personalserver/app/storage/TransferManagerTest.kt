package com.personalserver.app.storage

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class TransferManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var aRoot: File
    private lateinit var bRoot: File
    private lateinit var a: LocalStorageProvider
    private lateinit var b: LocalStorageProvider
    private lateinit var tm: TransferManager

    @Before fun setUp() {
        aRoot = tmp.newFolder("a"); bRoot = tmp.newFolder("b")
        a = LocalStorageProvider("a", "A", LocationKind.PHONE, aRoot)
        b = LocalStorageProvider("b", "B", LocationKind.REMOVABLE, bRoot)
        tm = TransferManager()
    }
    @After fun tearDown() { tm.shutdown() }

    private fun put(rel: String, text: String): StorageItem {
        val f = File(aRoot, rel); f.parentFile!!.mkdirs(); f.writeText(text); return a.getItem(f.canonicalPath)!!
    }

    private fun await(id: Long): TransferStatus {
        val latch = CountDownLatch(1)
        var result: TransferStatus? = null
        val l = object : TransferManager.Listener {
            override fun onTransferChanged(status: TransferStatus) { if (status.id == id && status.isFinished) { result = status; latch.countDown() } }
        }
        tm.addListener(l)
        tm.snapshot().firstOrNull { it.id == id && it.isFinished }?.let { tm.removeListener(l); return it }
        assertTrue("job did not finish", latch.await(10, TimeUnit.SECONDS))
        tm.removeListener(l)
        return result!!
    }

    @Test fun copyJobFinishesAndReportsDone() {
        val i = put("x.txt", "hello")
        val id = tm.submit(TransferRequest(TransferKind.COPY, a, listOf(i), b, b.rootId))
        val s = await(id)
        assertEquals(TransferState.DONE, s.state)
        assertEquals(1, s.itemsDone)
        assertEquals("hello", File(bRoot, "x.txt").readText())
    }

    @Test fun aFastCopyReportsItsProgressAFewTimesASecondNotAfterEveryBuffer() {
        val big = File(aRoot, "big.bin")
        big.outputStream().use { out -> val chunk = ByteArray(1 shl 20); repeat(48) { out.write(chunk) } }   // 192 buffers of 256 KB
        val item = a.getItem(big.canonicalPath)!!
        var reports = 0
        val finished = CountDownLatch(1)
        val l = object : TransferManager.Listener {
            override fun onTransferChanged(status: TransferStatus) { if (status.state == TransferState.RUNNING) reports++; if (status.isFinished) finished.countDown() }
        }
        tm.addListener(l)
        tm.submit(TransferRequest(TransferKind.COPY, a, listOf(item), b, b.rootId))
        assertTrue("job did not finish", finished.await(30, TimeUnit.SECONDS))
        tm.removeListener(l)
        assertEquals(48L shl 20, File(bRoot, "big.bin").length())
        assertTrue("$reports reports while 192 buffers were copied", reports < 60)
    }

    @Test fun moveJobRemovesTheSource() {
        val i = put("x.txt", "hello")
        val s = await(tm.submit(TransferRequest(TransferKind.MOVE, a, listOf(i), b, b.rootId)))
        assertEquals(TransferState.DONE, s.state)
        assertFalse(File(aRoot, "x.txt").exists())
    }

    @Test fun deleteJobRemovesItems() {
        val i = put("d/x.txt", "1"); val d = a.getItem(File(aRoot, "d").canonicalPath)!!
        val s = await(tm.submit(TransferRequest(TransferKind.DELETE, a, listOf(d))))
        assertEquals(TransferState.DONE, s.state)
        assertFalse(File(aRoot, "d").exists())
        assertNotNull(i)
    }

    @Test fun oneFailingItemDoesNotStopTheOthers() {
        val ok = put("ok.txt", "1"); val gone = put("gone.txt", "2")
        File(aRoot, "gone.txt").delete()
        val s = await(tm.submit(TransferRequest(TransferKind.COPY, a, listOf(gone, ok), b, b.rootId)))
        assertEquals(TransferState.FAILED, s.state)
        assertEquals(listOf("gone.txt"), s.failedItems)
        assertEquals(1, s.itemsDone)
        assertTrue(File(bRoot, "ok.txt").exists())
    }

    @Test fun notEnoughSpaceFailsBeforeCopying() {
        val i = put("x.bin", "x".repeat(5000))
        val tiny = LocalStorageProvider("tiny", "Tiny", LocationKind.REMOVABLE, bRoot, spaceOf = { StorageInfo(1000, 100) })
        val s = await(tm.submit(TransferRequest(TransferKind.COPY, a, listOf(i), tiny, tiny.rootId)))
        assertEquals(TransferState.FAILED, s.state)
        assertEquals(0, bRoot.list()!!.size)
    }

    @Test fun queuedJobCanBeCancelled() {
        val gate = CountDownLatch(1)
        val blocker = Executors.newSingleThreadExecutor()
        val manager = TransferManager(blocker)
        blocker.execute { gate.await() }           // keeps the only worker busy
        val i = put("x.txt", "1")
        val id = manager.submit(TransferRequest(TransferKind.COPY, a, listOf(i), b, b.rootId))
        manager.cancel(id)
        gate.countDown()
        assertEquals(TransferState.CANCELLED, manager.snapshot().single { it.id == id }.state)
        manager.shutdown()
        assertFalse(File(bRoot, "x.txt").exists())
    }

    @Test fun failedJobCanBeRetried() {
        val i = put("x.txt", "1")
        val ro = LocalStorageProvider("ro", "RO", LocationKind.REMOVABLE, bRoot, readOnly = true)
        val failed = await(tm.submit(TransferRequest(TransferKind.COPY, a, listOf(i), ro, ro.rootId)))
        assertEquals(TransferState.FAILED, failed.state)
        assertNotNull(tm.retry(failed.id))
        assertNull(tm.retry(9999))
    }

    @Test fun doneJobCannotBeRetried() {
        val i = put("x.txt", "1")
        val done = await(tm.submit(TransferRequest(TransferKind.COPY, a, listOf(i), b, b.rootId)))
        assertNull(tm.retry(done.id))
    }

    @Test fun clearFinishedDropsOnlyFinishedJobs() {
        val i = put("x.txt", "1")
        await(tm.submit(TransferRequest(TransferKind.COPY, a, listOf(i), b, b.rootId)))
        tm.clearFinished()
        assertEquals(0, tm.snapshot().size)
    }

    @Test fun fractionIsBetweenZeroAndOne() {
        val s = TransferStatus(1, TransferKind.COPY, TransferState.RUNNING, 2, 1, 100, 250, "", null, emptyList())
        assertEquals(1f, s.fraction, 0f)
        assertEquals(0f, TransferStatus(1, TransferKind.COPY, TransferState.QUEUED, 0, 0, 0, 0, "", null, emptyList()).fraction, 0f)
    }
}

class TransferTextTest {
    private fun st(kind: TransferKind, state: TransferState, count: Int = 1, name: String = "a.txt", total: Long = 100, done: Long = 40, failed: List<String> = emptyList(), msg: String? = null) =
        TransferStatus(1, kind, state, count, 0, total, done, name, msg, failed)

    @org.junit.Test fun runningShowsNameAndPercent() =
        org.junit.Assert.assertEquals("Copying \"a.txt\"… 40%", TransferText.describe(st(TransferKind.COPY, TransferState.RUNNING)))
    @org.junit.Test fun runningManyShowsCount() =
        org.junit.Assert.assertEquals("Moving 3 items… 40%", TransferText.describe(st(TransferKind.MOVE, TransferState.RUNNING, count = 3)))
    @org.junit.Test fun runningWithoutSizesHasNoPercent() =
        org.junit.Assert.assertEquals("Deleting 2 items…", TransferText.describe(st(TransferKind.DELETE, TransferState.RUNNING, count = 2, total = 0, done = 0)))
    @org.junit.Test fun doneAndCancelled() {
        org.junit.Assert.assertEquals("Copied 1 item", TransferText.describe(st(TransferKind.COPY, TransferState.DONE)))
        org.junit.Assert.assertEquals("Deleted 4 items", TransferText.describe(st(TransferKind.DELETE, TransferState.DONE, count = 4)))
        org.junit.Assert.assertEquals("Cancelled", TransferText.describe(st(TransferKind.MOVE, TransferState.CANCELLED)))
        org.junit.Assert.assertEquals("Waiting to copy 2 items", TransferText.describe(st(TransferKind.COPY, TransferState.QUEUED, count = 2)))
    }
    @org.junit.Test fun failedSaysHowManyAndWhy() {
        org.junit.Assert.assertEquals("2 of 5 items couldn't be copied: Not enough free space",
            TransferText.describe(st(TransferKind.COPY, TransferState.FAILED, count = 5, failed = listOf("a", "b"), msg = "Not enough free space")))
        org.junit.Assert.assertEquals("Couldn't move 1 item", TransferText.describe(st(TransferKind.MOVE, TransferState.FAILED, failed = listOf("a"))))
    }
    @org.junit.Test fun subtitleJoinsSizeAndDate() {
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 12, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val modified = java.time.ZonedDateTime.of(2026, 12, 15, 9, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val file = StorageItem("s", "a", null, "a.pdf", false, 2_936_012, modified)
        val folder = StorageItem("s", "d", null, "d", true, -1, modified)
        val text = PathUtil.subtitle(file, -1, now)
        org.junit.Assert.assertTrue(text, text.startsWith("2.8 MB | ") && text.length > "2.8 MB | ".length)
        org.junit.Assert.assertTrue(PathUtil.subtitle(folder, 3, now).startsWith("3 items | "))
        org.junit.Assert.assertEquals("", PathUtil.subtitle(StorageItem("s", "x", null, "x", false), -1, now))
    }
}
