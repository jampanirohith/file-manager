package com.personalserver.app.zip

import com.personalserver.app.ArchivePolicy
import com.personalserver.app.archive.ArchiveException
import com.personalserver.app.archive.ArchiveExtractor
import com.personalserver.app.archive.ZipBackend
import com.personalserver.app.io.BytesRandomAccess
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Password-protected ZIP files made by programs other than this one (Info-ZIP for ZipCrypto, pyzipper/WinZip AES for the AES kinds),
 * so the decryption is checked against the real formats and not against itself.
 */
class ZipPasswordTest {
    private fun resource(name: String): ByteArray = javaClass.getResourceAsStream("/zip_encrypted/$name")!!.use { it.readBytes() }
    private fun open(name: String, bytes: ByteArray = resource(name)) = ZipArchive.open(BytesRandomAccess(bytes))
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val bigText = (0 until 2000).joinToString("") { "Line $it: the quick brown fox jumps over the lazy dog. Ünïcödé ✓\n" }.toByteArray()
    private val rndSha = "1e993999b883d30eac505157b345bf7261906c03eaed67dcf30cca553a98796c"
    private val aesPassword = "pässw0rd".toCharArray()
    private val simple = "pass123".toCharArray()

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // ---- The key derivation -----------------------------------------------------------------------------------

    @Test fun pbkdf2MatchesTheRfc6070Vectors() {
        fun k(p: String, s: String, c: Int, n: Int) = ZipDecryption.pbkdf2Sha1(p.toByteArray(), s.toByteArray(), c, n).joinToString("") { "%02x".format(it) }
        assertEquals("0c60c80f961f0e71f3a9b524af6012062fe037a6", k("password", "salt", 1, 20))
        assertEquals("ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957", k("password", "salt", 2, 20))
        assertEquals("4b007901b765489abead49d926f721d065a429c1", k("password", "salt", 4096, 20))
        assertEquals("3d2eec4fe41c849b80c8d83662c0e44a8b291a964cf2f07038", k("passwordPASSWORDpassword", "saltSALTsaltSALTsaltSALTsaltSALTsalt", 4096, 25))
    }

    // ---- WinZip AES -------------------------------------------------------------------------------------------

    @Test fun everyAesStrengthOpensWithTheRightPassword() {
        for ((name, strength) in listOf("aes128.zip" to 1, "aes192.zip" to 2, "aes256.zip" to 3)) {
            open(name).use { a ->
                val big = a.find("big.txt")!!
                assertTrue(name, big.encrypted); assertEquals(99, big.method); assertEquals(8, big.actualMethod)
                assertEquals(strength, big.aes!!.strengthCode)
                assertArrayEquals(name, bigText, a.readBytes(big, 10_000_000, aesPassword))
                assertEquals("hello zip\n", String(a.readBytes(a.find("dir/small.txt")!!, 1000, aesPassword)))
                assertEquals(0, a.readBytes(a.find("empty.txt")!!, 1000, aesPassword).size)
            }
        }
    }

    @Test fun aStoredAesFileOfSeveralKeystreamBlocksIsExact() {
        open("aes256_stored.zip").use { a ->
            val e = a.find("rnd.bin")!!
            assertEquals(0, e.actualMethod)
            val data = a.readBytes(e, 1_000_000, simple)
            assertEquals(20000, data.size); assertEquals(rndSha, sha256(data))
        }
    }

    @Test fun aWrongOrMissingPasswordIsRefusedForAes() {
        open("aes256.zip").use { a ->
            val e = a.find("big.txt")!!
            try { a.open(e, Long.MAX_VALUE, null); fail() } catch (_: ZipEncryptedException) { }
            try { a.open(e, Long.MAX_VALUE, CharArray(0)); fail() } catch (_: ZipEncryptedException) { }
            for (bad in listOf("pässw0rD", "pass", "PÄSSW0RD", " pässw0rd")) {
                try { a.open(e, Long.MAX_VALUE, bad.toCharArray()); fail("accepted $bad") } catch (_: ZipWrongPasswordException) { }
            }
        }
    }

    @Test fun damagedAesDataIsCaughtByTheAuthenticationCode() {
        val bytes = resource("aes256_stored.zip")
        val info = open("aes256_stored.zip").use { it.find("rnd.bin")!! }
        val nameLen = (bytes[(info.localHeaderOffset + 26).toInt()].toInt() and 0xFF) or ((bytes[(info.localHeaderOffset + 27).toInt()].toInt() and 0xFF) shl 8)
        val extraLen = (bytes[(info.localHeaderOffset + 28).toInt()].toInt() and 0xFF) or ((bytes[(info.localHeaderOffset + 29).toInt()].toInt() and 0xFF) shl 8)
        val dataStart = (info.localHeaderOffset + 30 + nameLen + extraLen).toInt()
        // A flipped bit in the middle of the data.
        val damaged = bytes.copyOf(); damaged[dataStart + 16 + 2 + 5000] = (damaged[dataStart + 16 + 2 + 5000].toInt() xor 1).toByte()
        open("x", damaged).use { a ->
            try { a.readBytes(a.find("rnd.bin")!!, 1_000_000, simple); fail("should not pass") } catch (_: ZipWrongPasswordException) { }
        }
        // A flipped bit in the stored password check.
        val badCheck = bytes.copyOf(); badCheck[dataStart + 16] = (badCheck[dataStart + 16].toInt() xor 0x40).toByte()
        open("x", badCheck).use { a ->
            try { a.open(a.find("rnd.bin")!!, 1_000_000, simple); fail() } catch (_: ZipWrongPasswordException) { }
        }
        // A flipped bit in the authentication code itself.
        val badMac = bytes.copyOf(); val macAt = dataStart + info.compressedSize.toInt() - 3; badMac[macAt] = (badMac[macAt].toInt() xor 1).toByte()
        open("x", badMac).use { a ->
            try { a.readBytes(a.find("rnd.bin")!!, 1_000_000, simple); fail() } catch (_: ZipWrongPasswordException) { }
        }
    }

    // ---- ZipCrypto --------------------------------------------------------------------------------------------

    @Test fun zipCryptoOpensDeflatedAndStoredFiles() {
        open("zipcrypto.zip").use { a ->
            assertEquals(listOf("src/big.txt", "src/small.txt", "src/rnd.bin"), a.entries.map { it.name })
            assertTrue(a.entries.all { it.encrypted && it.aes == null })
            assertArrayEquals(bigText, a.readBytes(a.find("src/big.txt")!!, 10_000_000, simple))
            assertEquals("hello zip\n", String(a.readBytes(a.find("src/small.txt")!!, 1000, simple)))
            assertEquals(rndSha, sha256(a.readBytes(a.find("src/rnd.bin")!!, 1_000_000, simple)))
        }
        open("zipcrypto_stored.zip").use { a -> assertEquals(rndSha, sha256(a.readBytes(a.entries[0], 1_000_000, simple))) }
    }

    @Test fun zipCryptoFromAStreamingWriterOpensToo() {
        // The sizes were written after the data (flag bit 3), so the password check uses the time, not the CRC.
        open("zipcrypto_stream.zip").use { a ->
            assertTrue((a.entries[0].flags and 8) != 0)
            assertEquals("hello zip\n", String(a.readBytes(a.entries[0], 1000, simple)))
        }
    }

    @Test fun aWrongZipCryptoPasswordNeverReturnsGarbage() {
        // About one wrong password in 128 passes the one-byte test; the checksum at the end catches those, so over many tries none gets through.
        open("zipcrypto_stored.zip").use { a ->
            val e = a.entries[0]
            var refused = 0
            for (i in 0 until 600) {
                try {
                    val data = a.readBytes(e, 1_000_000, "wrong-$i".toCharArray())
                    fail("a wrong password returned ${data.size} bytes")
                } catch (_: ZipWrongPasswordException) { refused++ }
            }
            assertEquals(600, refused)
        }
        open("zipcrypto.zip").use { a ->
            for (i in 0 until 300) {
                try { a.readBytes(a.find("src/big.txt")!!, 10_000_000, "nope$i".toCharArray()); fail() }
                catch (_: ZipWrongPasswordException) { } catch (_: ZipFormatException) { }
            }
        }
    }

    @Test fun plainEntriesNeedNoPasswordEvenInAMixedArchive() {
        open("mixed.zip").use { a ->
            val plain = a.find("src/small.txt")!!; val locked = a.find("src/rnd.bin")!!
            assertFalse(plain.encrypted); assertTrue(locked.encrypted)
            assertEquals("hello zip\n", String(a.readBytes(plain, 1000)))
            try { a.readBytes(locked, 1_000_000); fail() } catch (_: ZipEncryptedException) { }
            assertEquals(20000, a.readBytes(locked, 1_000_000, simple).size)
        }
        open("plain.zip").use { a -> assertNull(a.entries[0].aes); assertEquals("hello zip\n", String(a.readBytes(a.entries[0], 100))) }
    }

    @Test fun theSizeLimitStillAppliesToEncryptedFiles() {
        open("aes256.zip").use { a ->
            try { a.readBytes(a.find("big.txt")!!, 1000, aesPassword); fail() } catch (_: ZipLimitException) { }
            try { a.open(a.find("big.txt")!!, 1000, aesPassword).use { it.readBytes() }; fail() } catch (_: ZipLimitException) { }
        }
    }

    @Test fun unsupportedEncryptionIsReportedNotGuessed() {
        val e = ZipEntryInfo("x", false, 10, 10, 99, 0, 0, 1, 0, 0, 20, 0, null)
        assertTrue(e.unsupportedEncryption)
        val strong = ZipEntryInfo("x", false, 10, 10, 0, 0, 0, 1 or 0x40, 0, 0, 20)
        assertTrue(strong.unsupportedEncryption)
        assertFalse(ZipEntryInfo("x", false, 10, 10, 0, 0, 0, 1, 0, 0, 20).unsupportedEncryption)
    }

    // ---- Through the archive browser's backend ----------------------------------------------------------------

    private fun backend(name: String, password: CharArray? = null) = ZipBackend(open(name), password)

    @Test fun theBackendAsksForAPasswordThenOpens() {
        backend("aes256.zip").use { b ->
            assertFalse(b.hasPassword)
            assertTrue(b.entries.first { it.name == "big.txt" }.encrypted)
            try { b.openEntry(b.entries[0], 10_000_000).use { it.readBytes() }; fail() } catch (e: ArchiveException) { assertEquals(ArchiveException.Kind.PASSWORD_REQUIRED, e.kind) }
            b.usePassword("wrong".toCharArray())
            assertTrue(b.hasPassword)
            try { b.openEntry(b.entries[0], 10_000_000).use { it.readBytes() }; fail() } catch (e: ArchiveException) { assertEquals(ArchiveException.Kind.WRONG_PASSWORD, e.kind) }
            b.usePassword(aesPassword.copyOf())
            assertArrayEquals(bigText, b.openEntry(b.entries[0], 10_000_000).use { it.readBytes() })
        }
    }

    @Test fun thePasswordIsCheckedUpFrontAndWipedFromTheCallersArray() {
        val given = simple.copyOf()
        backend("zipcrypto.zip", given).use { b -> b.verifyPassword(); assertTrue(b.hasPassword) }
        val wrong = "nope".toCharArray()
        backend("aes256_stored.zip", wrong).use { b ->
            try { b.verifyPassword(); fail() } catch (e: ArchiveException) { assertEquals(ArchiveException.Kind.WRONG_PASSWORD, e.kind) }
        }
        val c = simple.copyOf()
        backend("zipcrypto.zip").use { b -> b.usePassword(c); assertTrue("the array handed over is wiped", c.all { it == '\u0000' }) }
        backend("aes256.zip").use { b -> try { b.verifyPassword(); fail() } catch (e: ArchiveException) { assertEquals(ArchiveException.Kind.PASSWORD_REQUIRED, e.kind) } }
        backend("plain.zip").use { b -> b.verifyPassword() } // nothing protected: nothing to check
    }

    @Test fun extractionWritesTheDecryptedFilesAndSkipsWhatHasNoPassword() {
        fun extract(b: ZipBackend): Pair<Map<String, ByteArray>, ArchiveExtractor.Result> {
            val files = LinkedHashMap<String, ByteArray>()
            val sink = object : ArchiveExtractor.Sink {
                override fun directory(parts: List<String>) {}
                override fun createFile(parent: List<String>, wantedName: String): ArchiveExtractor.Target {
                    val key = (parent + wantedName).joinToString("/"); val out = ByteArrayOutputStream()
                    return object : ArchiveExtractor.Target {
                        override val name = wantedName
                        override val stream = object : java.io.OutputStream() {
                            override fun write(x: Int) { out.write(x) }
                            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
                            override fun close() { files[key] = out.toByteArray() }
                        }
                        override fun discard() { files.remove(key) }
                    }
                }
            }
            val r = ArchiveExtractor(b, ArchivePolicy.Guard(100_000_000), sink, true).run(null, { false })
            return files to r
        }
        backend("mixed.zip").use { b ->
            val (files, r) = extract(b)
            assertEquals(setOf("src/small.txt"), files.keys); assertEquals(1, r.skippedEncrypted)
        }
        backend("mixed.zip", simple).use { b ->
            val (files, r) = extract(b)
            assertEquals(setOf("src/small.txt", "src/rnd.bin"), files.keys); assertEquals(0, r.skippedEncrypted)
            assertEquals(rndSha, sha256(files["src/rnd.bin"]!!))
        }
        backend("aes192.zip", aesPassword).use { b ->
            val (files, _) = extract(b)
            assertArrayEquals(bigText, files["big.txt"]); assertNotNull(files["dir/small.txt"])
        }
    }
}
