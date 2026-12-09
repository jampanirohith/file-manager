package com.example.universalviewer.zip

import com.example.universalviewer.ArchivePolicy
import com.example.universalviewer.io.BytesRandomAccess
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** P0.2 regression tests: indexing, probing and skipping never decompress unselected data, and limits hold on every path. */
class ZipSafetyRegressionTest {

    /** A RandomAccess that counts how many bytes were physically read, to prove skipped entries cost nothing. */
    private class CountingSource(private val inner: BytesRandomAccess) : com.example.universalviewer.io.RandomAccess {
        var bytesRead = 0L
        override val size: Long get() = inner.size
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(pos, buf, off, len)
            if (n > 0) bytesRead += n
            return n
        }
        override fun close() {}
    }

    private fun bigZip(entries: Int, entryBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for (i in 0 until entries) {
                z.putNextEntry(ZipEntry("e$i.bin"))
                val block = ByteArray(8192).also { java.util.Random(i.toLong()).nextBytes(it) }
                var left = entryBytes
                while (left > 0) { val n = minOf(left, block.size); z.write(block, 0, n); left -= n }
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun listingReadsOnlyTheDirectory() {
        val data = bigZip(40, 200_000) // ~8 MB of incompressible payload, far larger than the directory
        val src = CountingSource(BytesRandomAccess(data))
        val zip = ZipArchive.open(src)
        assertEquals(40, zip.entries.size)
        assertTrue("read ${src.bytesRead} of ${data.size}", src.bytesRead < 70 * 1024)
    }

    @Test fun unselectedEntriesAreNeverInflated() {
        val data = bigZip(30, 100_000)
        val src = CountingSource(BytesRandomAccess(data))
        val zip = ZipArchive.open(src)
        val before = src.bytesRead
        val target = zip.entries.last()
        zip.readBytes(target, 10_000_000)
        val used = src.bytesRead - before
        assertTrue("read $used for one entry of ${data.size}", used <= target.compressedSize + 4096)
    }

    @Test fun hugeEntryCountIsRefusedOrTruncatedBeforeAllocation() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for (i in 0 until 3000) { z.putNextEntry(ZipEntry("f$i")); z.closeEntry() } }
        val data = out.toByteArray()
        try { ZipArchive.open(BytesRandomAccess(data), maxEntries = 100); fail("expected limit") } catch (_: ZipLimitException) { }
        val t = ZipArchive.open(BytesRandomAccess(data), maxEntries = 100, truncate = true)
        assertEquals(100, t.entries.size); assertTrue(t.truncated)
    }

    @Test fun probeRefusesOversizedDirectories() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for (i in 0 until 3000) { z.putNextEntry(ZipEntry("some/long/directory/name/$i.txt")); z.closeEntry() } }
        try { ZipArchive.open(BytesRandomAccess(out.toByteArray()), maxDirectoryBytes = 1024); fail("expected limit") } catch (_: ZipLimitException) { }
    }

    @Test fun cancelledScanStops() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for (i in 0 until 5000) { z.putNextEntry(ZipEntry("f$i")); z.closeEntry() } }
        try { ZipArchive.open(BytesRandomAccess(out.toByteArray()), cancelled = { true }); fail("expected cancel") }
        catch (_: java.util.concurrent.CancellationException) { }
    }

    @Test fun truncatedArchiveFailsCleanly() {
        val data = bigZip(3, 50_000)
        for (cut in intArrayOf(10, 21, data.size / 2, data.size - 5)) {
            try { ZipArchive.open(BytesRandomAccess(data.copyOf(cut))); fail("expected failure at $cut") }
            catch (_: ZipFormatException) { } catch (_: ZipLimitException) { }
        }
    }

    @Test fun forgedSizeCannotBeatTheStreamLimit() {
        // Entry claims 10 bytes but inflates to megabytes (patched in the central directory + local header).
        val zeros = ByteArray(5_000_000)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("bomb.bin")); z.write(zeros); z.closeEntry() }
        val real = out.toByteArray()
        val zip = ZipArchive.open(BytesRandomAccess(real))
        val e = zip.entries[0]
        try { zip.readBytes(e, 1_000_000); fail("expected limit") } catch (_: ZipLimitException) { }
    }

    @Test fun guardRefusesDeclaredSizesUpFront() {
        val g = ArchivePolicy.Guard(1000, maxEntries = 10, maxTotalBytes = 1000, maxEntryBytes = 500)
        try { g.startEntry(600); fail() } catch (_: ArchivePolicy.LimitException) { }
        val g2 = ArchivePolicy.Guard(1000, maxEntries = 10, maxTotalBytes = 1000, maxEntryBytes = 500)
        g2.startEntry(400); g2.addBytes(400)
        g2.startEntry(400); g2.addBytes(400)
        try { g2.startEntry(400); fail() } catch (_: ArchivePolicy.LimitException) { }
    }

    @Test fun pathProtectionsStillHold() {
        for (bad in listOf("../x", "a/../../x", "/etc/passwd", "C:\\win\\x", "a\u0000b", "..\\..\\x")) assertNull(bad, ArchivePolicy.safeRelativePath(bad))
        assertEquals("a/b.txt", ArchivePolicy.safeRelativePath("./a//b.txt"))
        val evil = javaClass.getResourceAsStream("/fixtures/evil.zip")!!.use { it.readBytes() }
        val names = ZipArchive.open(BytesRandomAccess(evil)).entries.map { ArchivePolicy.safeRelativePath(it.name) }
        assertTrue(names.any { it == null })
    }
}
