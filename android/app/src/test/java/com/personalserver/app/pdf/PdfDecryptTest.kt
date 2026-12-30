package com.personalserver.app.pdf

import com.personalserver.app.ByteArrayPdfSource
import com.personalserver.app.PdfOutlineReader
import com.personalserver.app.PdfOutlineResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Password-protected PDFs. The fixtures were written by qpdf (an independent implementation) from the same three-page document, so
 * "decrypts correctly" is checked against that document's own text, title and outline rather than against this code's idea of it.
 * The user password is `user1` and the owner password `owner1` in every file; `emptyuser.pdf` has only an owner password.
 */
class PdfDecryptTest {

    private fun bytes(name: String): ByteArray = javaClass.getResourceAsStream("/pdf_encrypted/$name")!!.use { it.readBytes() }

    private fun norm(s: String) = s.replace(Regex("\\s+"), " ").trim()

    private val plainText: List<String> by lazy {
        val c = PdfContent.open(bytes("plain.pdf"))!!
        (0 until c.pageCount).map { norm(c.pageText(it).text) }
    }

    private fun outline(data: ByteArray, password: String? = null): PdfOutlineResult.Ready {
        val r = PdfOutlineReader.read(ByteArrayPdfSource(data), password)
        assertTrue("outline: $r", r is PdfOutlineResult.Ready)
        return r as PdfOutlineResult.Ready
    }

    private fun unlock(name: String, password: String?): Pair<PdfDecryptor.Outcome, ByteArray?> {
        val target = File.createTempFile("pdfdecrypt", ".pdf")
        try {
            val outcome = PdfDecryptor.decrypt(ByteArrayPdfSource(bytes(name)), password, target)
            val dump = System.getenv("PDF_DECRYPT_DUMP")
            if (dump != null && outcome is PdfDecryptor.Outcome.Done) {
                File(dump).mkdirs()
                target.copyTo(File(dump, "decrypted_$name"), overwrite = true)
            }
            // the temp file exists before the call (createTempFile); a file that was written has content
            return outcome to target.takeIf { it.exists() && it.length() > 0 }?.readBytes()
        } finally {
            target.delete()
        }
    }

    private val protectedFiles = listOf(
        "rc4_40.pdf", "rc4_128.pdf", "aes_128.pdf", "aes_256.pdf", "aes_256_r5.pdf",
        "aes_256_clearmeta.pdf", "aes128_clearmeta.pdf", "objstm_aes256.pdf", "objstm_rc4.pdf"
    )

    @Test fun theReferenceDocumentHasWhatTheTestsExpect() {
        assertEquals(3, plainText.size)
        assertTrue(plainText[0], plainText[0].contains("Page 1 heading"))
        val o = outline(bytes("plain.pdf"))
        assertEquals("Plain test", o.info.title)
        assertTrue("the fixture has an outline", o.entries.isNotEmpty())
    }

    @Test fun everyKindOfProtectionIsReadWithTheUserPassword() {
        val expected = outline(bytes("plain.pdf"))
        for (name in protectedFiles) {
            val data = bytes(name)
            val c = PdfContent.open(data, "user1")
            assertNotNull("$name opens with its password", c)
            assertEquals(name, 3, c!!.pageCount)
            for (p in 0 until 3) assertEquals("$name page $p", plainText[p], norm(c.pageText(p).text))
            val o = outline(data, "user1")
            assertEquals("$name title", "Plain test", o.info.title)
            assertEquals("$name outline", expected.entries, o.entries)
        }
    }

    @Test fun theOwnerPasswordOpensTheFileToo() {
        for (name in protectedFiles) {
            val c = PdfContent.open(bytes(name), "owner1")
            assertNotNull("$name with the owner password", c)
            assertEquals(name, plainText[0], norm(c!!.pageText(0).text))
        }
    }

    @Test fun aWrongOrMissingPasswordOpensNothing() {
        for (name in protectedFiles) {
            assertNull("$name without a password", PdfContent.open(bytes(name)))
            assertNull("$name with the empty password", PdfContent.open(bytes(name), ""))
            assertNull("$name with a wrong password", PdfContent.open(bytes(name), "user2"))
            assertNull("$name with a password that is only a prefix", PdfContent.open(bytes(name), "user"))
            assertNull("$name with different case", PdfContent.open(bytes(name), "USER1"))
            assertTrue("$name says it needs a password", PdfDecryptor.needsPassword(ByteArrayPdfSource(bytes(name))))
        }
    }

    @Test fun theOutlineReaderDoesNotGuessEither() {
        val r = PdfOutlineReader.read(ByteArrayPdfSource(bytes("aes_256.pdf")), "nope")
        assertTrue(r.toString(), r is PdfOutlineResult.Unavailable)
    }

    @Test fun aFileThatOnlyHasAnOwnerPasswordOpensWithoutAsking() {
        val data = bytes("emptyuser.pdf")
        assertFalse(PdfDecryptor.needsPassword(ByteArrayPdfSource(data)))
        val c = PdfContent.open(data)
        assertNotNull("opens with no password", c)
        assertEquals(plainText[1], norm(c!!.pageText(1).text))
        assertEquals("Plain test", outline(data).info.title)
        // and the owner password still works on it
        assertNotNull(PdfContent.open(data, "owner1"))
    }

    @Test fun anUnprotectedFileIsLeftAlone() {
        val (outcome, written) = unlock("plain.pdf", null)
        assertTrue(outcome.toString(), outcome is PdfDecryptor.Outcome.NotEncrypted)
        assertTrue("nothing is written", written == null || written.isEmpty())
        assertFalse(PdfDecryptor.needsPassword(ByteArrayPdfSource(bytes("plain.pdf"))))
    }

    @Test fun theUnlockedCopyIsAnUnprotectedPdfWithTheSameContent() {
        val expected = outline(bytes("plain.pdf"))
        for (name in protectedFiles) {
            val (outcome, copy) = unlock(name, "user1")
            assertTrue("$name -> $outcome", outcome is PdfDecryptor.Outcome.Done)
            assertFalse("$name opened as owner", (outcome as PdfDecryptor.Outcome.Done).openedWithOwnerPassword)
            val data = copy!!
            val head = String(data, 0, 8, Charsets.ISO_8859_1)
            assertTrue(head, head.startsWith("%PDF-"))
            assertFalse("$name still mentions /Encrypt", String(data, Charsets.ISO_8859_1).contains("/Encrypt"))
            assertFalse("$name is still protected", PdfDecryptor.needsPassword(ByteArrayPdfSource(data)))
            val c = PdfContent.open(data)
            assertNotNull("$name unlocked copy opens with no password", c)
            assertEquals(3, c!!.pageCount)
            for (p in 0 until 3) assertEquals("$name page $p", plainText[p], norm(c.pageText(p).text))
            val o = outline(data)
            assertEquals("$name title", "Plain test", o.info.title)
            assertEquals("$name outline", expected.entries, o.entries)
            assertEquals("$name pages", 3, o.info.pageCount)
        }
    }

    @Test fun theOwnerPasswordUnlocksACopyAndIsReportedAsSuch() {
        val (outcome, copy) = unlock("aes_128.pdf", "owner1")
        assertTrue(outcome.toString(), outcome is PdfDecryptor.Outcome.Done)
        assertTrue((outcome as PdfDecryptor.Outcome.Done).openedWithOwnerPassword)
        assertNotNull(PdfContent.open(copy!!))
    }

    @Test fun aWrongPasswordWritesNothing() {
        for (name in protectedFiles) {
            val (outcome, copy) = unlock(name, "wrong")
            assertTrue("$name -> $outcome", outcome is PdfDecryptor.Outcome.WrongPassword)
            assertTrue("$name left a file behind", copy == null)
        }
        val (none, _) = unlock("aes_256.pdf", null)
        assertTrue(none is PdfDecryptor.Outcome.WrongPassword)
    }

    @Test fun anOwnerOnlyFileUnlocksWithNoPassword() {
        val (outcome, copy) = unlock("emptyuser.pdf", null)
        assertTrue(outcome.toString(), outcome is PdfDecryptor.Outcome.Done)
        assertFalse("without /Encrypt", String(copy!!, Charsets.ISO_8859_1).contains("/Encrypt"))
        assertEquals(plainText[2], norm(PdfContent.open(copy)!!.pageText(2).text))
    }

    @Test fun unlockingTwiceGivesTheSameBytes() {
        val a = unlock("objstm_aes256.pdf", "user1").second!!
        val b = unlock("objstm_aes256.pdf", "user1").second!!
        assertTrue(a.contentEquals(b))
    }

    @Test fun aCancelledUnlockLeavesNothing() {
        val target = File.createTempFile("pdfdecrypt", ".pdf")
        try {
            val outcome = PdfDecryptor.decrypt(ByteArrayPdfSource(bytes("aes_256.pdf")), "user1", target) { true }
            assertTrue(outcome.toString(), outcome is PdfDecryptor.Outcome.Cancelled)
            assertFalse(target.exists())
        } finally {
            target.delete()
        }
    }

    @Test fun somethingThatIsNotAPdfIsReportedNotCrashed() {
        val target = File.createTempFile("pdfdecrypt", ".pdf")
        try {
            val outcome = PdfDecryptor.decrypt(ByteArrayPdfSource("not a pdf at all".toByteArray()), "x", target)
            assertTrue(outcome.toString(), outcome is PdfDecryptor.Outcome.Unsupported)
        } finally {
            target.delete()
        }
    }

    @Test fun aDamagedProtectedFileDoesNotCrash() {
        val data = bytes("aes_128.pdf")
        // chop the file in the middle of the objects: the result may or may not open, but it must come back as an outcome
        val cut = data.copyOf(data.size / 2)
        val target = File.createTempFile("pdfdecrypt", ".pdf")
        try {
            val outcome = PdfDecryptor.decrypt(ByteArrayPdfSource(cut), "user1", target)
            assertFalse(outcome.toString(), outcome is PdfDecryptor.Outcome.Done)
        } finally {
            target.delete()
        }
    }
}
