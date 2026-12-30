package com.personalserver.app.commonstorage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CommonStorageUnitTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun vv(vararg p: Pair<String, Int>): VersionVector = p.fold(VersionVector.EMPTY) { acc, (k, n) -> (1..n).fold(acc) { v, _ -> v.bump(k) } }
    private fun entry(path: String, v: VersionVector, hash: String = "h", deleted: Boolean = false, dir: Boolean = false, mtime: Long = 1) =
        CsEntry(path, dir, deleted, if (deleted || dir) 0 else 1, mtime, if (deleted || dir) "" else hash, v, "X")

    @Test fun versionVectorsOrderHistories() {
        assertEquals(Order.EQUAL, vv("a" to 1).compare(vv("a" to 1)))
        assertEquals(Order.AFTER, vv("a" to 2).compare(vv("a" to 1)))
        assertEquals(Order.BEFORE, vv("a" to 1).compare(vv("a" to 1, "b" to 1)))
        assertEquals(Order.CONCURRENT, vv("a" to 2).compare(vv("b" to 1)))
        assertEquals(Order.EQUAL, VersionVector.EMPTY.compare(VersionVector.EMPTY))
        val m = vv("a" to 2).merge(vv("b" to 3, "a" to 1))
        assertEquals(Order.AFTER, m.compare(vv("a" to 2))); assertEquals(Order.AFTER, m.compare(vv("b" to 3)))
        assertEquals(m, VersionVector.decode(m.encode()))
    }

    @Test fun malformedVectorsAreRejected() {
        for (bad in listOf("a", "a:x", ":1", "a:-1", (1..70).joinToString(",") { "d$it:1" })) {
            try { VersionVector.decode(bad); org.junit.Assert.fail(bad) } catch (_: com.personalserver.app.device.WireException) { }
        }
    }

    @Test fun entriesRoundTripThroughTheWireAndTheMetaFile() {
        val list = listOf(entry("a/b ü.txt", vv("x" to 2, "y" to 1)), entry("gone", vv("x" to 3), deleted = true).copy(deletedAt = 99), entry("dir", vv("y" to 1), dir = true))
        assertEquals(list, CsCodec.decode(CsCodec.encode(list)))
        val file = File(tmp.newFolder(), "meta.tsv")
        val store = FileMetaStore(file)
        store.save(list.map { it.copy(syncedWith = setOf("p1", "p2")) })
        assertEquals(list.map { it.copy(syncedWith = setOf("p1", "p2")) }, store.load())
        File(file.parentFile, "meta.tsv.tmp").writeText("half written garbage")
        assertEquals(3, FileMetaStore(file).load().size)
    }

    private fun plan(l: Map<String, CsEntry>, r: Map<String, CsEntry>) = SyncPlanner.plan(l, r).associate { it.path to it::class.simpleName }

    @Test fun theBasicRulesOfThePlanner() {
        val a1 = vv("a" to 1)
        assertEquals(mapOf("f" to "Pull"), plan(emptyMap(), mapOf("f" to entry("f", a1))))
        assertEquals(mapOf("f" to "Push"), plan(mapOf("f" to entry("f", a1)), emptyMap()))
        assertEquals(mapOf("f" to "Same"), plan(mapOf("f" to entry("f", a1)), mapOf("f" to entry("f", a1))))
        assertEquals(mapOf("f" to "Push"), plan(mapOf("f" to entry("f", vv("a" to 2))), mapOf("f" to entry("f", a1))))
        assertEquals(mapOf("f" to "Pull"), plan(mapOf("f" to entry("f", a1)), mapOf("f" to entry("f", vv("a" to 1, "b" to 1)))))
        assertEquals(mapOf("f" to "Conflict"), plan(mapOf("f" to entry("f", vv("a" to 2))), mapOf("f" to entry("f", vv("b" to 1)))))
    }

    @Test fun aTombstoneForSomethingNeverSeenNeedsNothing() {
        assertTrue(plan(emptyMap(), mapOf("f" to entry("f", vv("a" to 2), deleted = true))).isEmpty())
        assertTrue(plan(mapOf("f" to entry("f", vv("a" to 2), deleted = true)), emptyMap()).isEmpty())
    }

    @Test fun foldersComeFirstAndDeletionsGoDeepestFirst() {
        val remote = mapOf(
            "d" to entry("d", vv("b" to 1), dir = true), "d/f" to entry("d/f", vv("b" to 1)),
            "x" to entry("x", vv("b" to 2), deleted = true), "x/y" to entry("x/y", vv("b" to 2), deleted = true)
        )
        val local = mapOf("x" to entry("x", vv("a" to 1), dir = true), "x/y" to entry("x/y", vv("a" to 1)))
        // x and x/y: the remote history b:2 does not contain a:1 -> conflict class; use a vector that dominates to get pulls
        val dominating = remote.mapValues { (k, v) -> if (k.startsWith("x")) v.copy(vv = vv("a" to 1, "b" to 2)) else v }
        val order = SyncPlanner.plan(local, dominating).map { it.path }
        assertEquals(listOf("d", "d/f", "x/y", "x"), order)
    }

    @Test fun theNewerFileWinsAndTiesAreBrokenIdenticallyOnBothPhones() {
        val l = entry("f", vv("a" to 1), hash = "aaa", mtime = 5); val r = entry("f", vv("b" to 1), hash = "bbb", mtime = 9)
        assertTrue(SyncPlanner.remoteWins(l, r)); assertFalse(SyncPlanner.remoteWins(r, l))
        val t1 = entry("f", vv("a" to 1), hash = "aaa", mtime = 5); val t2 = entry("f", vv("b" to 1), hash = "bbb", mtime = 5)
        assertTrue(SyncPlanner.remoteWins(t1, t2)); assertFalse(SyncPlanner.remoteWins(t2, t1))
    }
}
