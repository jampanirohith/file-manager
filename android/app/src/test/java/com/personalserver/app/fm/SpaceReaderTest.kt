package com.personalserver.app.fm

import com.personalserver.app.storage.MapKeyValueStore
import com.personalserver.app.storage.SpaceCache
import com.personalserver.app.storage.StorageInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The reading of storage sizes: parallel, bounded in time, one read per storage at a time, and never replacing a good figure with nothing. */
class SpaceReaderTest {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-space").apply { isDaemon = true } }
    @After fun tearDown() { pool.shutdownNow() }

    private fun volume(id: String) = VolumeInfo(id, id, File("/tmp/$id"), id == "phone", id != "phone")
    private val phone = volume("phone"); private val card = volume("vol:SD"); private val usb = volume("vol:USB")

    private fun reader(timeoutMs: Long = 2_000, freshMs: Long = 15_000, read: (VolumeInfo) -> StorageInfo?) =
        SpaceReader(SpaceCache(MapKeyValueStore()), pool, read, timeoutMs, freshMs)

    @Test fun everyStorageIsReadAtTheSameTime() {
        val r = reader { Thread.sleep(400); StorageInfo(100, 40) }
        val seen = CopyOnWriteArrayList<String>()
        val started = System.currentTimeMillis()
        r.refresh(listOf(phone, card, usb)) { seen += it.id }
        val took = System.currentTimeMillis() - started
        assertEquals(setOf("phone", "vol:SD", "vol:USB"), seen.toSet())
        assertTrue("three reads of 0.4 s took $took ms: they ran one after the other", took < 1_000)
    }

    @Test fun aStuckCardNeverHoldsUpThePhoneOrTheScreen() {
        val release = CountDownLatch(1)
        val r = reader(timeoutMs = 400) { v -> if (v.id == "vol:SD") { release.await(5, TimeUnit.SECONDS); StorageInfo(64, 30) } else StorageInfo(128, 40) }
        val results = CopyOnWriteArrayList<SpaceReader.Result>()
        val started = System.currentTimeMillis()
        r.refresh(listOf(phone, card)) { results += it }
        val took = System.currentTimeMillis() - started
        release.countDown()
        assertTrue("gave up after $took ms", took < 1_500)
        val byId = results.associateBy { it.id }
        assertTrue(byId.getValue("phone").current); assertEquals(128L, byId.getValue("phone").info!!.total)
        assertFalse("the card did not answer in time", byId.getValue("vol:SD").current); assertNull("and nothing was known about it yet", byId.getValue("vol:SD").info)
    }

    @Test fun anAnswerThatArrivesLateStillReachesTheListenerAndTheCache() {
        val release = CountDownLatch(1)
        val r = reader(timeoutMs = 200) { release.await(5, TimeUnit.SECONDS); StorageInfo(64, 30) }
        val late = CountDownLatch(1)
        r.addListener { if (it.id == "vol:SD" && it.current) late.countDown() }
        r.refresh(listOf(card)) { }
        assertNull(r.known("vol:SD"))
        release.countDown()
        assertTrue("the late answer was dropped", late.await(3, TimeUnit.SECONDS))
        assertEquals(30L, r.known("vol:SD")!!.free)
    }

    @Test fun aRecentReadingIsReusedAndForceReadsAgain() {
        val reads = AtomicInteger()
        val r = reader { reads.incrementAndGet(); StorageInfo(100, 40) }
        r.refresh(listOf(phone)) { }; r.refresh(listOf(phone)) { }; r.refresh(listOf(phone)) { }
        assertEquals("resuming three times in a row reads once", 1, reads.get())
        r.refresh(listOf(phone), force = true) { }
        assertEquals(2, reads.get())
    }

    @Test fun aReadThatIsStillRunningIsNotStartedAgain() {
        val reads = AtomicInteger()
        val release = CountDownLatch(1)
        val r = reader(timeoutMs = 150) { reads.incrementAndGet(); release.await(5, TimeUnit.SECONDS); StorageInfo(100, 40) }
        r.refresh(listOf(card)) { }; r.refresh(listOf(card)) { }; r.refresh(listOf(card), force = true) { }
        assertEquals("threads must not pile up behind a stuck card", 1, reads.get())
        release.countDown()
    }

    @Test fun aFailedReadKeepsTheLastKnownSize() {
        val fail = java.util.concurrent.atomic.AtomicBoolean(false)
        val r = reader { if (fail.get()) throw java.io.IOException("card is busy") else StorageInfo(100, 40) }
        r.refresh(listOf(card)) { }
        fail.set(true)
        val got = CopyOnWriteArrayList<SpaceReader.Result>()
        r.refresh(listOf(card), force = true) { got += it }
        assertFalse(got.single().current); assertEquals(100L, got.single().info!!.total)
    }

    @Test fun aReadThatReportsNoSizeIsNotASize() {
        val r = reader { StorageInfo(0, 0) }
        val got = CopyOnWriteArrayList<SpaceReader.Result>()
        r.refresh(listOf(card)) { got += it }
        assertNull(got.single().info); assertFalse(got.single().current)
    }

    @Test fun aRemovedCardIsForgottenWhileAccountsKeepTheirSize() {
        val cache = SpaceCache(MapKeyValueStore())
        cache.put("drive:me@example.com", StorageInfo(15, 3))
        val r = SpaceReader(cache, pool, { StorageInfo(64, 30) })
        r.refresh(listOf(phone, card)) { }
        assertNotNull(r.known("vol:SD"))
        r.refresh(listOf(phone)) { }
        assertNull(r.known("vol:SD")); assertNotNull(cache.get("drive:me@example.com"))
    }
}
