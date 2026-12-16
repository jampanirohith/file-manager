package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSupportTest {

    @Test fun onlyTheNewestGenerationIsCurrent() {
        val token = GenerationToken()
        val first = token.next()
        assertTrue(token.isCurrent(first))
        val second = token.next()
        assertFalse("a newer Intent makes the earlier result stale", token.isCurrent(first))
        assertTrue(token.isCurrent(second))
    }

    @Test fun invalidateMakesEverythingStale() {
        val token = GenerationToken()
        val n = token.next()
        token.invalidate()
        assertFalse(token.isCurrent(n))
    }

    @Test fun staleWorkDropsItsResultOnAnotherThread() {
        val token = GenerationToken()
        val first = token.next()
        var delivered = false
        val t = Thread { Thread.sleep(30); if (token.isCurrent(first)) delivered = true }
        t.start()
        token.next() // the user opened something else meanwhile
        t.join()
        assertFalse(delivered)
    }

    @Test fun multiFileNotes() {
        assertNull(RouteNotes.forFiles(total = 1, opened = 1, max = 10))
        assertEquals("Opened 3 files, each in its own window", RouteNotes.forFiles(3, 3, 10))
        assertEquals("Opened the first 10 of 14 files", RouteNotes.forFiles(14, 10, 10))
        assertNull("nothing opened: the problem screen speaks instead", RouteNotes.forFiles(3, 0, 10))
    }

    @Test fun collectionNotes() {
        assertNull(RouteNotes.forCollection(shown = 5, total = 5))
        assertEquals("Opened the first 5 of 9 files", RouteNotes.forCollection(5, 9))
    }
}
