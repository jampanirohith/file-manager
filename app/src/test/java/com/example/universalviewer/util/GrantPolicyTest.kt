package com.example.universalviewer.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantPolicyTest {

    @Test
    fun aFolderStillUsedByAnotherDocumentKeepsItsGrant() {
        val released = GrantPolicy.unreferenced(listOf("tree://a"), remaining = listOf("tree://a", "tree://b"))
        assertTrue(released.isEmpty())
    }

    @Test
    fun aFolderNoDocumentUsesAnyMoreIsReleased() {
        val released = GrantPolicy.unreferenced(listOf("tree://a", "tree://c"), remaining = listOf("tree://b", "tree://c"))
        assertEquals(setOf("tree://a"), released)
    }

    @Test
    fun noRemainingDocumentsReleasesEverything() {
        assertEquals(setOf("tree://a"), GrantPolicy.unreferenced(listOf("tree://a"), emptyList()))
    }

    @Test
    fun evictionKeepsTheNewestAndNamesTheOldest() {
        val e = GrantPolicy.evict(listOf("1", "2", "3", "4", "5"), limit = 3)
        assertEquals(listOf("3", "4", "5"), e.kept)
        assertEquals(listOf("1", "2"), e.evicted)
    }

    @Test
    fun evictionDoesNothingUnderTheLimit() {
        val e = GrantPolicy.evict(listOf("1", "2"), limit = 24)
        assertEquals(listOf("1", "2"), e.kept)
        assertTrue(e.evicted.isEmpty())
    }

    @Test
    fun aZeroLimitEvictsEverything() {
        val e = GrantPolicy.evict(listOf("1", "2"), limit = 0)
        assertTrue(e.kept.isEmpty())
        assertEquals(listOf("1", "2"), e.evicted)
    }
}
