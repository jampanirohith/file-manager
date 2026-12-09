package com.example.universalviewer

import com.example.universalviewer.util.StatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatePolicyTest {
    private fun hash(n: Int) = n.toString(16).padStart(64, '0')
    private val DAY = 24L * 60 * 60 * 1000

    @Test fun recognisesDocumentKeys() {
        assertEquals(hash(1), StatePolicy.documentHash("pdf_page_${hash(1)}"))
        assertEquals(hash(2), StatePolicy.documentHash("text_off_md_${hash(2)}"))
        assertNull(StatePolicy.documentHash("pdf_fit_v2"))
        assertNull(StatePolicy.documentHash("pdf_fit_v3"))
        assertNull(StatePolicy.documentHash("uv_lru"))
        assertNull(StatePolicy.documentHash("html_tree_order"))
        assertNull(StatePolicy.documentHash(hash(1)))                       // no setting name
        assertNull(StatePolicy.documentHash("x_${hash(255).uppercase()}"))    // hashes are lower-case hex
        assertNull(StatePolicy.documentHash("x_${hash(1).dropLast(1)}"))    // too short
    }

    @Test fun indexRoundTripAndGarbageIsIgnored() {
        val idx = linkedMapOf(hash(1) to 100L, hash(2) to 200L)
        assertEquals(idx, StatePolicy.parseIndex(StatePolicy.serializeIndex(idx)))
        assertEquals(1, StatePolicy.parseIndex("garbage;${hash(3)}=5;${hash(4)}=x;=;").size)
        assertTrue(StatePolicy.parseIndex(null).isEmpty())
        assertTrue(StatePolicy.parseIndex("").isEmpty())
    }

    @Test fun oldDocumentsAreForgottenAcrossAllTheirKeys() {
        val now = 1_000 * DAY
        val keys = listOf("pdf_page_${hash(1)}", "pdf_zoom_${hash(1)}", "pdf_page_${hash(2)}", "pdf_fit_v3", "uv_schema")
        val index = mapOf(hash(1) to now - 200 * DAY, hash(2) to now - 10 * DAY)
        val plan = StatePolicy.plan(keys, index, now)
        assertEquals(setOf("pdf_page_${hash(1)}", "pdf_zoom_${hash(1)}"), plan.deleteKeys.toSet())
        assertEquals(setOf(hash(1)), plan.forgottenDocuments)
        assertEquals(setOf(hash(2)), plan.index.keys)
    }

    @Test fun overTheLimitDropsTheOldest() {
        val now = 500 * DAY
        val keys = (1..10).map { "media_position_${hash(it)}" }
        val index = (1..10).associate { hash(it) to now - (11 - it) * DAY }   // 1 is oldest
        val plan = StatePolicy.plan(keys, index, now, maxDocuments = 4)
        assertEquals((1..6).map { hash(it) }.toSet(), plan.forgottenDocuments)
        assertEquals((7..10).map { hash(it) }, plan.index.keys.toList())
        assertEquals(6, plan.deleteKeys.size)
    }

    @Test fun unindexedStateGetsAFreshClockAndIsKept() {
        val now = 900 * DAY
        val plan = StatePolicy.plan(listOf("cbz_page_${hash(7)}"), emptyMap(), now)
        assertTrue(plan.deleteKeys.isEmpty())
        assertEquals(now, plan.index[hash(7)])
    }

    @Test fun staleIndexEntriesWithoutStateDisappear() {
        val now = 10 * DAY
        val plan = StatePolicy.plan(listOf("text_size_sp"), mapOf(hash(9) to now), now)
        assertTrue(plan.index.isEmpty())
        assertTrue(plan.deleteKeys.isEmpty())
    }

    @Test fun globalSettingsAreNeverDeleted() {
        val now = 1000 * DAY
        val keys = listOf("text_size_sp", "image_fit", "html_tree_order", "uv_lru")
        val plan = StatePolicy.plan(keys, emptyMap(), now, maxDocuments = 0)
        assertTrue(plan.deleteKeys.isEmpty())
    }
}
