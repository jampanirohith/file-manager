package com.example.universalviewer.archive

import com.example.universalviewer.ArchivePolicy
import com.example.universalviewer.archive.ArchiveException.Kind
import com.example.universalviewer.io.BytesRandomAccess
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Real 7z archives (made with 7-Zip 23.01 and py7zr, see tools/make_7z_fixtures.sh) read through [SevenZBackend] with the
 * Commons Compress library. These tests document what is actually covered: methods, encryption, safety and failure messages.
 */
class SevenZBackendTest {

    private fun bytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/seven_z/$name")?.use { it.readBytes() } ?: error("missing fixture $name")

    private fun open(name: String, password: String? = null, maxEntries: Int = ArchivePolicy.MAX_LISTING_ENTRIES, memoryKiB: Int = SevenZBackend.DEFAULT_MEMORY_LIMIT_KIB): SevenZBackend =
        SevenZBackend.open(BytesRandomAccess(bytes(name)), name, password?.toCharArray(), maxEntries, memoryKiB)

    private fun SevenZBackend.read(path: String, max: Long = 10_000_000L): ByteArray {
        val e = entries.first { it.name == path }
        openEntry(e, max).use { return it.readBytes() }
    }

    private val readme = ("Hello from the 7z fixture.\nSecond line.\n").repeat(20).toByteArray()

    // ---- listing ---------------------------------------------------------------------------------------------

    @Test fun listsFoldersFilesSizesAndUnicodeNames() {
        open("plain_lzma2.7z").use { a ->
            val names = a.entries.map { it.name }
            assertTrue(names.containsAll(listOf("docs", "docs/readme.txt", "docs/sub/data.csv", "img/pixel.png", "emptydir", "empty.txt", "big_random.bin", "ünï-cödé 文件.txt")))
            assertTrue(a.entries.first { it.name == "docs" }.isDirectory)
            assertTrue(a.entries.first { it.name == "emptydir" }.isDirectory)
            assertEquals(readme.size.toLong(), a.entries.first { it.name == "docs/readme.txt" }.size)
            assertEquals(0L, a.entries.first { it.name == "empty.txt" }.size)
            assertEquals(40_000L, a.entries.first { it.name == "big_random.bin" }.size)
            assertFalse(a.truncated)
            assertEquals("7z", a.format)
            assertTrue(a.serialized)
        }
    }

    @Test fun contentIsReadCorrectly() {
        open("plain_lzma2.7z").use { a ->
            assertArrayEquals(readme, a.read("docs/readme.txt"))
            assertEquals(0, a.read("empty.txt").size)
            assertEquals("unicode name content", String(a.read("ünï-cödé 文件.txt")))
            assertEquals(0x89, a.read("img/pixel.png")[0].toInt() and 0xFF)
        }
    }

    @Test fun methodsCoveredByTheLibraryAllRead() {
        // The formats this viewer honestly supports: Copy, LZMA, LZMA2, BZip2, Deflate, BCJ filter. (PPMd is not: see below.)
        for (name in listOf("plain_lzma2.7z", "non_solid.7z", "copy.7z", "lzma.7z", "bzip2.7z", "deflate.7z", "bcj.7z")) {
            open(name).use { a ->
                assertArrayEquals("$name docs/readme.txt", readme, a.read("docs/readme.txt"))
                assertEquals("$name empty", 0, a.read("empty.txt").size)
            }
        }
    }

    @Test fun solidArchiveEntriesCanBeReadOutOfOrder() {
        open("plain_lzma2.7z").use { a ->
            val late = a.read("big_random.bin")
            val early = a.read("docs/readme.txt")          // backwards in a solid block: the library restarts the block
            assertEquals(40_000, late.size)
            assertArrayEquals(readme, early)
            assertArrayEquals(late, a.read("big_random.bin"))
        }
    }

    @Test fun skipCostGrowsThroughTheArchiveSoTheUiCanWarnAboutDeepEntries() {
        open("plain_lzma2.7z").use { a ->
            val files = a.entries.filter { !it.isDirectory }
            assertTrue(files.all { it.skipCost >= 0 })
            assertTrue(files.zipWithNext().all { (x, y) -> x.index < y.index && x.skipCost <= y.skipCost })
        }
    }

    @Test fun theEntryLimitTruncatesTheListing() {
        open("many_entries.7z", maxEntries = 100).use { a ->
            assertEquals(100, a.entries.size)
            assertTrue(a.truncated)
        }
        open("many_entries.7z").use { a ->
            assertEquals(300, a.entries.count { !it.isDirectory })
            assertFalse(a.truncated)
        }
    }

    // ---- passwords -------------------------------------------------------------------------------------------

    @Test fun encryptedContentListsFreelyAndAsksWhenAFileIsOpened() {
        open("enc_content.7z").use { a ->
            assertTrue(a.entries.any { it.name == "docs/readme.txt" })       // names are not secret here
            val e = a.entries.first { it.name == "docs/readme.txt" }
            // The library decrypts lazily, so the need for a password shows on the first read.
            try { a.openEntry(e, 1_000_000L).use { it.read() }; fail("should ask for a password") }
            catch (x: ArchiveException) { assertEquals(Kind.PASSWORD_REQUIRED, x.kind) }
            a.usePassword("secret".toCharArray())
            assertTrue(a.hasPassword)
            assertArrayEquals(readme, a.read("docs/readme.txt"))
        }
    }

    @Test fun encryptedHeaderNeedsThePasswordBeforeAnythingCanBeListed() {
        try { open("enc_header.7z").close(); fail("headers are encrypted") }
        catch (x: ArchiveException) { assertEquals(Kind.PASSWORD_REQUIRED, x.kind) }
        open("enc_header.7z", password = "secret").use { a ->
            assertTrue(a.entries.any { it.name == "docs/readme.txt" })
            assertArrayEquals(readme, a.read("docs/readme.txt"))
        }
    }

    @Test fun aWrongPasswordIsReportedAsSuchNotAsGenericCorruption() {
        try { open("enc_header.7z", password = "nope").close(); fail("wrong password must not open") }
        catch (x: ArchiveException) { assertEquals(Kind.WRONG_PASSWORD, x.kind) }
        open("enc_content.7z", password = "nope").use { a ->
            try { a.read("docs/readme.txt"); fail("wrong password must not decode") }
            catch (x: ArchiveException) { assertEquals(Kind.WRONG_PASSWORD, x.kind) }
        }
    }

    @Test fun thePasswordArrayHandedToUsePasswordIsWipedAndTheBackendKeepsItsOwnCopy() {
        val pw = "secret".toCharArray()
        open("enc_content.7z").use { a ->
            a.usePassword(pw)
            assertTrue(pw.all { it == '\u0000' })
            assertArrayEquals(readme, a.read("docs/readme.txt"))
        }
    }

    // ---- failures --------------------------------------------------------------------------------------------

    @Test fun anUnsupportedMethodIsExplainedAsUnsupportedNotAsDamage() {
        open("unsupported_zstd.7z").use { a ->
            try { a.read("zstd.txt"); fail("zstd is not a 7z method this build reads") }
            catch (x: ArchiveException) { assertEquals(x.message, Kind.UNSUPPORTED, x.kind) }
        }
    }

    @Test fun ppmdIsEitherReadCorrectlyOrReportedAsUnsupportedNeverAsCorruption() {
        // Whether PPMd is decoded depends on the library version; what must hold in every version is the honesty of the result.
        open("ppmd.7z").use { a ->
            try { assertArrayEquals(readme, a.read("docs/readme.txt")) }
            catch (x: ArchiveException) { assertEquals(x.message, Kind.UNSUPPORTED, x.kind) }
        }
    }

    @Test fun aHugeDictionaryIsRefusedForMemoryNotCrashed() {
        open("big_dictionary.7z").use { a ->
            try { a.read("dict.txt"); fail("192 MB dictionary is above the 128 MB limit") }
            catch (x: ArchiveException) { assertEquals(x.message, Kind.TOO_MUCH_MEMORY, x.kind) }
        }
        // Raising the ceiling is a deliberate choice, not a default.
        open("big_dictionary.7z", memoryKiB = 512 * 1024).use { a -> assertEquals(240, a.read("dict.txt").size) }
    }

    @Test fun truncatedAndNonArchiveFilesAreCorruptNotACrash() {
        for (name in listOf("truncated.7z", "not_7z.7z")) {
            try { open(name).close(); fail("$name must not open") }
            catch (x: ArchiveException) { assertEquals(name, Kind.CORRUPT, x.kind) }
        }
    }

    @Test fun damagedDataIsDetectedByItsChecksum() {
        open("corrupt_data.7z").use { a ->
            var failures = 0
            for (e in a.entries.filter { !it.isDirectory && it.size > 0 }) {
                try { a.openEntry(e, 1_000_000L).use { it.readBytes() } } catch (x: ArchiveException) { failures++; assertEquals(Kind.CORRUPT, x.kind) }
            }
            assertTrue("a flipped byte must fail the CRC of the file it is in", failures >= 1)
        }
    }

    @Test fun multiVolumeIsNotClaimedAsSupported() {
        // A .7z.001 part is just a cut-off 7z: it is reported as damaged / unsupported, never silently half-listed.
        val part = bytes("plain_lzma2.7z").copyOf(500)
        try { SevenZBackend.open(BytesRandomAccess(part), "x.7z.001", null, 1000).close(); fail("must not open") }
        catch (x: ArchiveException) { assertTrue(x.kind == Kind.CORRUPT || x.kind == Kind.UNSUPPORTED) }
    }

    // ---- safety ----------------------------------------------------------------------------------------------

    @Test fun theOutputLimitIsEnforcedOnBytesActuallyDecoded() {
        open("zeros64m.7z").use { a ->
            val e = a.entries.first { it.name == "zeros.bin" }
            assertEquals(64L * 1024 * 1024, e.size)
            try { a.openEntry(e, 1_000_000L).use { s -> val buf = ByteArray(65536); while (s.read(buf) >= 0) { } }; fail("limit must trigger") }
            catch (x: ArchiveException) { assertEquals(Kind.LIMIT, x.kind) }
            // Exactly at the limit is allowed.
            a.openEntry(e, e.size).use { s -> var n = 0L; val buf = ByteArray(65536); while (true) { val r = s.read(buf); if (r < 0) break; n += r }; assertEquals(e.size, n) }
        }
    }

    @Test fun theGuardCatchesABombBeyondTheRatioFloor() {
        // 64 MB of zeros in a ~10 KB archive is far past the 200x ratio, but under the 256 MB floor: allowed. 300 MB would be refused.
        val guard = ArchivePolicy.Guard(archiveSizeBytes = 10_028L)
        guard.startEntry(64L * 1024 * 1024)
        guard.addBytes(64L * 1024 * 1024)
        val big = ArchivePolicy.Guard(archiveSizeBytes = 10_028L)
        big.startEntry(-1)
        try { big.addBytes(300L * 1024 * 1024); fail("expansion ratio must be refused") }
        catch (e: ArchivePolicy.LimitException) { assertTrue(e.reason.contains("bomb")) }
    }

    @Test fun hostileNamesAreAllRejectedByTheSharedPathPolicy() {
        open("hostile_paths.7z").use { a ->
            val verdict = a.entries.associate { it.name to ArchivePolicy.safeRelativePath(it.name) }
            assertNull(verdict["../evil.txt"])
            assertNull(verdict["/abs.txt"])
            assertEquals("fine.txt", verdict["fine.txt"])
        }
        open("hostile_names.7z").use { a ->
            assertNull(ArchivePolicy.safeRelativePath(a.entries.first { it.name.contains("evil2") }.name))
            assertNull(ArchivePolicy.safeRelativePath("C:/windows/x.txt"))
            assertNull(ArchivePolicy.safeRelativePath("a\u0000b.txt"))
            assertEquals(2, a.entries.count { it.name == "dup.txt" })   // duplicates are listed; extraction gives each a unique name
        }
    }

    @Test fun symlinkEntriesAreRecognisedSoTheyAreNeverCreatedAsLinks() {
        open("symlink.7z").use { a ->
            assertTrue(a.entries.first { it.name == "link.txt" }.isSymlink)
            assertFalse(a.entries.first { it.name == "real.txt" }.isSymlink)
        }
    }

    // ---- threading and lifecycle ----------------------------------------------------------------------------

    @Test fun twoReadersNeverRunAtOnce() {
        open("plain_lzma2.7z").use { a ->
            val first = a.entries.first { it.name == "docs/readme.txt" }
            val second = a.entries.first { it.name == "big_random.bin" }
            val held = a.openEntry(first, 1_000_000L)
            val started = CountDownLatch(1)
            var secondGotIn = false
            val t = thread {
                started.countDown()
                a.openEntry(second, 1_000_000L).use { secondGotIn = true }
            }
            started.await()
            Thread.sleep(300)
            assertFalse("a second entry stream must wait for the first (the library is not thread-safe)", secondGotIn)
            held.close()
            t.join(5000)
            assertTrue(secondGotIn)
        }
    }

    @Test fun aWaitingReaderCanBeCancelled() {
        open("plain_lzma2.7z").use { a ->
            val held = a.openEntry(a.entries.first { it.name == "docs/readme.txt" }, 1_000_000L)
            var cancelled = false
            val result = arrayOfNulls<Throwable>(1)
            val t = thread {
                try { a.openEntry(a.entries.first { it.name == "big_random.bin" }, 1_000_000L) { cancelled }.close() } catch (e: Throwable) { result[0] = e }
            }
            Thread.sleep(250); cancelled = true
            t.join(5000)
            assertTrue((result[0] as? ArchiveException)?.kind == Kind.CANCELLED)
            held.close()
        }
    }

    @Test fun cancellationBetweenChunksStopsTheRead() {
        open("zeros64m.7z").use { a ->
            val e = a.entries.first { it.name == "zeros.bin" }
            var stop = false
            try {
                a.openEntry(e, e.size) { stop }.use { s ->
                    val buf = ByteArray(65536)
                    var total = 0L
                    while (true) { val r = s.read(buf); if (r < 0) break; total += r; if (total > 1_000_000) stop = true }
                }
                fail("cancelled")
            } catch (x: ArchiveException) { assertEquals(Kind.CANCELLED, x.kind) }
        }
    }

    @Test fun closeReleasesEverythingAndIsRepeatable() {
        val a = open("enc_content.7z")
        a.usePassword("secret".toCharArray())
        a.close()
        a.close()
        try { a.openEntry(a.entries[0], 10L); fail("closed") } catch (_: ArchiveException) { }
    }
}
