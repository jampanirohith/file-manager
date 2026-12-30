package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class SpaceCacheTest {
    private val now = AtomicLong(1_000_000L)
    private fun cache(store: KeyValueStore? = MapKeyValueStore()) = SpaceCache(store) { now.get() }

    @Test fun aSizeIsKeptAndSaysHowOldItIs() {
        val c = cache()
        assertNull(c.get("phone")); assertEquals(Long.MAX_VALUE, c.ageOf("phone")); assertFalse(c.isFresh("phone", 10_000))
        c.put("phone", StorageInfo(128, 40))
        now.addAndGet(5_000)
        assertEquals(40L, c.get("phone")!!.free); assertEquals(5_000L, c.ageOf("phone"))
        assertTrue(c.isFresh("phone", 10_000)); assertFalse(c.isFresh("phone", 1_000))
    }

    @Test fun aReadingWithNoSizeNeverReplacesAGoodOne() {
        val c = cache()
        c.put("vol:A", StorageInfo(64, 10))
        c.put("vol:A", StorageInfo(0, 0)); c.put("vol:A", StorageInfo(-1, -1))
        assertEquals(64L, c.get("vol:A")!!.total)
    }

    @Test fun sizesSurviveARestartOfTheApp() {
        val store = MapKeyValueStore()
        cache(store).apply { put("phone", StorageInfo(128, 40)); put("vol:1A2B-3C4D", StorageInfo(64, 60)); put("drive:me@example.com", StorageInfo(15, 3)) }
        val again = cache(store)
        assertEquals(128L, again.get("phone")!!.total); assertEquals(60L, again.get("vol:1A2B-3C4D")!!.free); assertEquals(3L, again.get("drive:me@example.com")!!.free)
    }

    @Test fun damagedSavedLinesAreIgnoredNotTrusted() {
        val store = MapKeyValueStore()
        store.putString("space.cache", "phone\t100\t40\t5\nbroken line\nvol:x\tabc\t1\t1\nvol:y\t100\t500\t1\nvol:z\t0\t0\t1")
        val c = cache(store)
        assertEquals(40L, c.get("phone")!!.free)
        assertNull(c.get("vol:x")); assertNull("free space larger than the size is not a size", c.get("vol:y")); assertNull(c.get("vol:z"))
    }

    @Test fun aCardThatWasTakenOutIsForgottenButAccountsAreNot() {
        val c = cache()
        c.put("phone", StorageInfo(128, 40)); c.put("vol:OLD", StorageInfo(32, 5)); c.put("drive:me@example.com", StorageInfo(15, 3))
        c.retain(setOf("phone"))
        assertNull(c.get("vol:OLD")); assertEquals(128L, c.get("phone")!!.total); assertEquals(15L, c.get("drive:me@example.com")!!.total)
        assertTrue(SpaceCache.isLocalVolume("phone")); assertTrue(SpaceCache.isLocalVolume("vol:1A2B")); assertFalse(SpaceCache.isLocalVolume("drive:x"))
    }

    @Test fun aCacheWithoutAStoreStillWorks() {
        val c = cache(null)
        c.put("phone", StorageInfo(10, 2)); assertEquals(2L, c.get("phone")!!.free); c.forget("phone"); assertNull(c.get("phone"))
    }
}
