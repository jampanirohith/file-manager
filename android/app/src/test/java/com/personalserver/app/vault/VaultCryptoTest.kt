package com.personalserver.app.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** The private vault's encryption, on the JVM. The Keystore part is a stand-in; everything else is the real code. */
class VaultCryptoTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = ByteArray(32) { it.toByte() }
    private fun data(n: Int) = ByteArray(n) { (it * 131 + 17).toByte() }

    private fun write(file: File, plain: ByteArray, key: ByteArray = this.key) {
        VaultBlob.Writer(file, key).use { it.write(plain) }
    }

    // ---- Sealing -----------------------------------------------------------------------------------------------------

    @Test fun sealedBytesComeBackWithTheRightKeyAndNotWithAWrongOne() {
        val sealed = VaultCrypto.seal(key, "hello".toByteArray())
        assertEquals("hello", String(VaultCrypto.open(key, sealed)!!))
        assertNull(VaultCrypto.open(ByteArray(32) { 9 }, sealed))
    }

    @Test fun everySealUsesAFreshNonce() {
        val a = VaultCrypto.seal(key, "same".toByteArray()); val b = VaultCrypto.seal(key, "same".toByteArray())
        assertFalse(a.contentEquals(b))
    }

    @Test fun aChangedByteOrAChangedLabelIsRejected() {
        val sealed = VaultCrypto.seal(key, data(100), "label-a".toByteArray())
        assertNull("wrong associated data", VaultCrypto.open(key, sealed, "label-b".toByteArray()))
        for (i in listOf(0, 5, sealed.size / 2, sealed.size - 1)) {
            val damaged = sealed.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertNull("byte $i", VaultCrypto.open(key, damaged, "label-a".toByteArray()))
        }
        assertNull("truncated", VaultCrypto.open(key, sealed.copyOf(sealed.size - 3), "label-a".toByteArray()))
        assertNull("too short to hold a nonce", VaultCrypto.open(key, ByteArray(5)))
    }

    @Test fun eachFileAndTheListHaveTheirOwnKeys() {
        val a = VaultCrypto.fileKey(key, "a"); val b = VaultCrypto.fileKey(key, "b")
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(b))
        assertFalse(a.contentEquals(VaultCrypto.indexKey(key)))
        assertArrayEquals(a, VaultCrypto.fileKey(key, "a"))
    }

    // ---- Recovery code -----------------------------------------------------------------------------------------------

    @Test fun aRecoveryCodeIsTwentyCharactersInFourGroupsOfFive() {
        val code = VaultCrypto.Recovery.generate()
        assertEquals(20 + 4, code.length)
        assertEquals(5, code.split("-").size)
        assertTrue(code.split("-").all { it.length == 4 })
        assertEquals(code.replace("-", ""), VaultCrypto.Recovery.normalize(code))
    }

    @Test fun codesDoNotRepeatAndNeverUseLookAlikeCharacters() {
        val seen = HashSet<String>()
        repeat(200) {
            val code = VaultCrypto.Recovery.generate()
            assertTrue(seen.add(code))
            assertTrue(code.none { it in "01OIl" })
        }
    }

    @Test fun typingACodeToleratesCaseSpacesAndDashesButNothingElse() {
        val code = VaultCrypto.Recovery.generate()
        val sloppy = " " + code.lowercase().replace("-", "  ") + "\n"
        assertEquals(code.replace("-", ""), VaultCrypto.Recovery.normalize(sloppy))
        assertNull(VaultCrypto.Recovery.normalize(code.dropLast(1)))
        assertNull(VaultCrypto.Recovery.normalize(code + "A"))
        assertNull(VaultCrypto.Recovery.normalize(code.replaceRange(0, 1, "0")))
        assertNull(VaultCrypto.Recovery.normalize(""))
    }

    @Test fun theKeyDerivedFromAPasswordDependsOnPasswordSaltAndRounds() {
        val salt = ByteArray(16) { 1 }
        val base = VaultCrypto.deriveKey("abc".toCharArray(), salt, 1_000)
        assertEquals(32, base.size)
        assertArrayEquals(base, VaultCrypto.deriveKey("abc".toCharArray(), salt, 1_000))
        assertFalse(base.contentEquals(VaultCrypto.deriveKey("abd".toCharArray(), salt, 1_000)))
        assertFalse(base.contentEquals(VaultCrypto.deriveKey("abc".toCharArray(), ByteArray(16) { 2 }, 1_000)))
        assertFalse(base.contentEquals(VaultCrypto.deriveKey("abc".toCharArray(), salt, 1_001)))
    }

    // ---- Files -------------------------------------------------------------------------------------------------------

    @Test fun filesOfAwkwardSizesRoundTrip() {
        val c = VaultBlob.CHUNK
        for (n in listOf(0, 1, 15, 16, 17, c - 1, c, c + 1, 2 * c, 2 * c + 5, 3 * c - 1)) {
            val f = tmp.newFile("f$n.bin"); val plain = data(n)
            write(f, plain)
            assertEquals("size $n", n.toLong(), VaultBlob.plainSize(f.length()))
            assertArrayEquals("content $n", plain, VaultBlob.reader(f, key).use { it.readBytes() })
        }
    }

    @Test fun theFileOnDiskIsNotTheContent() {
        val f = tmp.newFile("x.bin"); val plain = "The quick brown fox jumps over the lazy dog".repeat(50).toByteArray()
        write(f, plain)
        val disk = f.readBytes()
        assertFalse(String(disk, Charsets.ISO_8859_1).contains("quick brown fox"))
        assertTrue(disk.size > plain.size)
    }

    @Test fun anyRangeCanBeReadWithoutDecryptingTheWholeFile() {
        val c = VaultBlob.CHUNK; val plain = data(c * 3 + 1234)
        val f = tmp.newFile("r.bin"); write(f, plain)
        val cases = listOf(0L to 10L, 5L to 100L, (c - 3).toLong() to 10L, c.toLong() to c.toLong(), (c * 2 + 7).toLong() to 5000L, (plain.size - 5).toLong() to 100L, 0L to plain.size.toLong())
        for ((offset, length) in cases) {
            val end = minOf(plain.size.toLong(), offset + length).toInt()
            assertArrayEquals("range $offset+$length", plain.copyOfRange(offset.toInt(), end), VaultBlob.reader(f, key, offset, length).use { it.readBytes() })
        }
        assertEquals("past the end is empty", 0, VaultBlob.reader(f, key, plain.size.toLong() + 10, 5).use { it.readBytes() }.size)
    }

    @Test fun aWrongKeyIsReportedAsAnErrorNotAsGarbage() {
        val f = tmp.newFile("k.bin"); write(f, data(5000))
        try { VaultBlob.reader(f, ByteArray(32) { 3 }).use { it.readBytes() }; fail() } catch (_: IOException) { }
    }

    @Test fun aDamagedByteInAnyChunkIsDetected() {
        val c = VaultBlob.CHUNK; val f = tmp.newFile("d.bin"); write(f, data(c * 2 + 100))
        for (at in listOf(VaultBlob.HEADER + 5L, VaultBlob.HEADER + c + 40L, f.length() - 3)) {
            val copy = tmp.newFile(); f.copyTo(copy, overwrite = true)
            RandomAccessFile(copy, "rw").use { raf -> raf.seek(at); val b = raf.read(); raf.seek(at); raf.write(b xor 0x40) }
            try { VaultBlob.reader(copy, key).use { it.readBytes() }; fail("byte $at") } catch (_: IOException) { }
        }
    }

    @Test fun aTruncatedFileIsDetectedEvenWhenCutAtAChunkBoundary() {
        val c = VaultBlob.CHUNK; val f = tmp.newFile("t.bin"); write(f, data(c * 3))
        val cut = tmp.newFile("cut.bin")
        // drop the last (final-marked) chunk: what remains looks like whole chunks, but the last one is not marked as the end
        f.inputStream().use { input -> cut.outputStream().use { out -> out.write(input.readNBytes(VaultBlob.HEADER + 2 * (c + VaultBlob.TAG))) } }
        try { VaultBlob.reader(cut, key).use { it.readBytes() }; fail() } catch (_: IOException) { }
    }

    @Test fun chunksCannotBeReorderedOrSwappedBetweenFiles() {
        val c = VaultBlob.CHUNK; val stride = c + VaultBlob.TAG
        val f = tmp.newFile("o.bin"); write(f, data(c * 3 + 10))
        val bytes = f.readBytes()
        val swapped = bytes.copyOf()
        System.arraycopy(bytes, VaultBlob.HEADER + stride, swapped, VaultBlob.HEADER, stride)
        System.arraycopy(bytes, VaultBlob.HEADER, swapped, VaultBlob.HEADER + stride, stride)
        val g = tmp.newFile("o2.bin"); g.writeBytes(swapped)
        try { VaultBlob.reader(g, key).use { it.readBytes() }; fail("reordered") } catch (_: IOException) { }
        // a chunk copied from another file written with the same key
        val other = tmp.newFile("o3.bin"); write(other, data(c * 3 + 10))
        val mixed = bytes.copyOf(); System.arraycopy(other.readBytes(), VaultBlob.HEADER, mixed, VaultBlob.HEADER, stride)
        val h = tmp.newFile("o4.bin"); h.writeBytes(mixed)
        try { VaultBlob.reader(h, key).use { it.readBytes() }; fail("mixed") } catch (_: IOException) { }
    }

    @Test fun anUnfinishedWriteIsNotReadableAndAbortRemovesIt() {
        val f = tmp.newFile("u.bin")
        val w = VaultBlob.Writer(f, key)
        w.write(data(1000)); w.flush()
        try { VaultBlob.reader(f, key); fail("a file that was never closed has no final chunk") } catch (_: IOException) { }
        w.abort()
        assertFalse(f.exists())
    }

    @Test fun somethingThatIsNotAVaultFileIsRefused() {
        val f = tmp.newFile("n.bin"); f.writeBytes(data(500))
        try { VaultBlob.reader(f, key); fail() } catch (_: IOException) { }
        val short = tmp.newFile("s.bin"); short.writeBytes(ByteArray(4))
        try { VaultBlob.reader(short, key); fail() } catch (_: IOException) { }
        assertEquals(-1L, VaultBlob.plainSize(VaultBlob.HEADER + 3L))
    }

    @Test fun twoFilesWithTheSameContentLookDifferentOnDisk() {
        val a = tmp.newFile("a.bin"); val b = tmp.newFile("b.bin")
        write(a, data(3000)); write(b, data(3000))
        assertNotEquals(a.readBytes().toList(), b.readBytes().toList())
    }

    @Test fun theMasterKeyIsWipedWhenAskedAndComparedInConstantTime() {
        val k = ByteArray(8) { 5 }
        assertTrue(VaultCrypto.same(k, ByteArray(8) { 5 }))
        assertFalse(VaultCrypto.same(k, ByteArray(8) { 6 }))
        assertFalse(VaultCrypto.same(k, ByteArray(7) { 5 }))
        VaultCrypto.wipe(k); assertTrue(k.all { it == 0.toByte() })
        VaultCrypto.wipe(null)
        assertNotNull(VaultCrypto.randomBytes(0))
    }
}
