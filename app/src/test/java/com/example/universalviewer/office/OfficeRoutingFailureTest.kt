package com.example.universalviewer.office

import com.example.universalviewer.office.OfficeFailure.Kind
import com.example.universalviewer.zip.ZipFormatException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeRoutingFailureTest {
    private val notZip = OfficeFailure.classify(ZipFormatException("Not a ZIP archive (no end-of-central-directory record)"))
    private val ole = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(), 0, 0)

    @Test fun passwordProtectedModernFileIsEncryptedNotUnknown() {
        // A password-protected .docx is an OLE2 container, so a naive "not a ZIP" message would be wrong.
        for (ext in listOf("docx", "xlsx", "pptx", "DOCM", "potx")) {
            assertEquals(ext, Kind.ENCRYPTED, OfficeFailure.refineForHead(notZip, ole, ext).kind)
        }
    }

    @Test fun genuineOlderBinaryFileIsLegacy() {
        for (ext in listOf("doc", "xls", "ppt", "bin", "")) {
            assertEquals(ext, Kind.LEGACY, OfficeFailure.refineForHead(notZip, ole, ext).kind)
        }
        assertFalse(Kind.LEGACY.retryable)
        assertTrue(OfficeFailure(Kind.LEGACY, "x").message().contains("older", ignoreCase = true))
    }

    @Test fun aZipThatLostItsDirectoryIsDamagedNotAnotherFormat() {
        val head = byteArrayOf(0x50, 0x4B, 3, 4, 20, 0, 0, 0)
        assertEquals(Kind.DAMAGED, OfficeFailure.refineForHead(notZip, head, "docx").kind)
    }

    @Test fun anEmptyDownloadIsEmpty() {
        assertEquals(Kind.EMPTY, OfficeFailure.refineForHead(notZip, ByteArray(0), "docx").kind)
    }

    @Test fun otherContentKeepsTheGenericMessage() {
        val html = "<html><body>".toByteArray()
        assertEquals(Kind.NOT_A_PACKAGE, OfficeFailure.refineForHead(notZip, html, "doc").kind)
    }

    @Test fun onlyNotAPackageIsRefined() {
        val damaged = OfficeFailure(Kind.DAMAGED, "x")
        assertEquals(Kind.DAMAGED, OfficeFailure.refineForHead(damaged, ole, "docx").kind)
        assertEquals(Kind.NOT_A_PACKAGE, OfficeFailure.refineForHead(notZip, null, "docx").kind)
    }

    @Test fun encryptedOdfIsRecognisedFromItsManifest() {
        assertTrue(OfficeFailure.isOdfEncrypted("<manifest:file-entry><manifest:encryption-data manifest:checksum-type=\"x\"/></manifest:file-entry>"))
        assertFalse(OfficeFailure.isOdfEncrypted("<manifest:file-entry manifest:full-path=\"content.xml\"/>"))
        assertFalse(OfficeFailure.isOdfEncrypted(null))
    }
}
