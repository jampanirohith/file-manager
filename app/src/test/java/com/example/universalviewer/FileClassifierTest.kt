package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileClassifierTest {

    private fun classify(name: String?, mime: String? = null, head: ByteArray? = null, zip: List<String>? = null) =
        FileClassifier.classify(name, listOf(mime)) { head?.let { it to zip } }

    @Test fun extensionOfHandlesCaseAndOddNames() {
        assertEquals("py", FileClassifier.extensionOf("main.PY"))
        assertEquals("dockerfile", FileClassifier.extensionOf("Dockerfile"))
        assertEquals("gz", FileClassifier.extensionOf("a.tar.gz"))
        assertEquals("", FileClassifier.extensionOf("noext"))
        assertEquals("", FileClassifier.extensionOf("trailingdot."))
        assertEquals("pdf", FileClassifier.extensionOf("folder.v2/report.PDF"))
        assertEquals("txt", FileClassifier.extensionOf("\u0928\u094B\u091F\u094D\u0938 caf\u00e9.txt"))
    }

    @Test fun extensionBeatsGenericMime() {
        assertEquals(FileType.CODE, classify("script.py", "text/plain"))
        assertEquals(FileType.MARKDOWN, classify("README.md", "application/octet-stream"))
        assertEquals(FileType.CODE, classify("paper.tex", "text/plain"))
        assertEquals(FileType.PDF, classify("SCAN.PDF", "*/*"))
    }

    @Test fun zipBasedFormatsDoNotFallIntoGenericZip() {
        assertEquals(FileType.COMIC, classify("issue.cbz", "application/zip"))
        assertEquals(FileType.OFFICE, classify("a.docx", "application/zip"))
        assertEquals(FileType.OFFICE, classify("a.xlsx"))
        assertEquals(FileType.OFFICE, classify("a.pptx"))
        assertEquals(FileType.PACKAGE, classify("book.epub", "application/zip"))
        assertEquals(FileType.PACKAGE, classify("app.apk"))
        assertEquals(FileType.PACKAGE, classify("lib.jar"))
        assertEquals(FileType.ZIP, classify("plain.zip"))
        assertEquals(FileType.SEVEN_Z, classify("x.7z"))
        assertEquals(FileType.ARCHIVE_OTHER, classify("x.tar"))
    }

    @Test fun mimeDecidesWhenNameDoesNot() {
        assertEquals(FileType.IMAGE, classify("IMG_0001", "image/jpeg"))
        assertEquals(FileType.OFFICE, classify("download", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertEquals(FileType.COMIC, classify("download", "application/vnd.comicbook+zip"))
        assertEquals(FileType.HTML, classify("page", "text/html; charset=utf-8"))
        assertEquals(FileType.TEXT, classify("note", "text/x-whatever"))
        assertNull(FileClassifier.byMime("application/octet-stream"))
        assertNull(FileClassifier.byMime("*/*"))
    }

    @Test fun signatureFallbackWhenNothingElseKnown() {
        assertEquals(FileType.PDF, classify("blob", head = "%PDF-1.7\n".toByteArray()))
        assertEquals(FileType.IMAGE, classify("blob", head = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0)))
        assertEquals(FileType.OFFICE, classify("blob", head = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(), 0)))
        assertEquals(FileType.TEXT, classify("blob", head = "hello world\n".toByteArray()))
        assertEquals(FileType.UNKNOWN, classify("blob", head = ByteArray(64) { if (it % 2 == 0) 0 else 7 }))
        assertEquals(FileType.UNKNOWN, classify("blob", head = null))
    }

    @Test fun zipContentsDecideForExtensionlessArchives() {
        val zipHead = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0)
        assertEquals(FileType.OFFICE, classify("blob", head = zipHead, zip = listOf("[Content_Types].xml", "word/document.xml")))
        assertEquals(FileType.OFFICE, classify("blob", head = zipHead, zip = listOf("[Content_Types].xml", "xl/workbook.xml")))
        assertEquals(FileType.PACKAGE, classify("blob", head = zipHead, zip = listOf("AndroidManifest.xml", "classes.dex")))
        assertEquals(FileType.PACKAGE, classify("blob", head = zipHead, zip = listOf("mimetype", "META-INF/container.xml", "OEBPS/content.opf")))
        assertEquals(FileType.COMIC, classify("blob", head = zipHead, zip = listOf("001.jpg", "002.jpg", "010.png")))
        assertEquals(FileType.ZIP, classify("blob", head = zipHead, zip = listOf("notes.txt", "a.jpg")))
        assertEquals(FileType.ZIP, classify("blob", head = zipHead, zip = null))
    }

    @Test fun tsIsTypeScriptUnlessItIsAnMpegTransportStream() {
        assertEquals(FileType.CODE, classify("app.ts", head = "export const x = 1;\n".toByteArray()))
        val transport = ByteArray(400)
        transport[0] = 0x47; transport[188] = 0x47; transport[376] = 0x47
        assertEquals(FileType.VIDEO, classify("clip.ts", head = transport))
        assertEquals(FileType.CODE, classify("app.ts", head = null))
        assertEquals(FileType.VIDEO, classify("clip.m2ts"))
    }

    @Test fun mimeForNameIsDeterministicWithoutThePlatform() {
        assertEquals("text/markdown", FileClassifier.mimeForName("README.md"))
        assertEquals("text/x-python", FileClassifier.mimeForName("script.py"))
        assertEquals("application/vnd.comicbook+zip", FileClassifier.mimeForName("a.CBZ"))
        assertEquals("text/plain", FileClassifier.mimeForName("main.rs"))
        assertEquals("application/octet-stream", FileClassifier.mimeForName("blob.bin"))
        assertEquals("x/y", FileClassifier.mimeForName("blob.bin") { "x/y" })
    }

    @Test fun comicPageFilter() {
        assertTrue(FileClassifier.isComicPageName("pages/001.JPG"))
        assertFalse(FileClassifier.isComicPageName("__MACOSX/pages/._001.jpg"))
        assertFalse(FileClassifier.isComicPageName("pages/"))
        assertFalse(FileClassifier.isComicPageName("ComicInfo.xml"))
        assertFalse(FileClassifier.isComicPageName("pages/.hidden.png"))
    }
}

class SevenZClassificationTest {
    @Test fun sevenZIsItsOwnTypeAndOtherArchivesAreStillUnsupported() {
        assertEquals(FileType.SEVEN_Z, FileClassifier.byName("backup.7z"))
        assertEquals(FileType.SEVEN_Z, FileClassifier.byName("BACKUP.7Z"))
        for (other in listOf("x.rar", "x.tar", "x.gz", "x.tgz", "x.cb7", "x.cbr", "x.bz2", "x.xz", "x.zst")) {
            assertEquals(other, FileType.ARCHIVE_OTHER, FileClassifier.byName(other))
        }
        assertEquals(FileType.ZIP, FileClassifier.byName("x.zip"))
    }

    @Test fun theSignatureIdentifiesA7zWhateverItIsCalled() {
        val sig = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4)
        assertEquals(FileType.SEVEN_Z, FileClassifier.bySignature(sig))
        assertEquals(FileType.SEVEN_Z, FileClassifier.classify("download", emptyList()) { sig to null })
    }

    @Test fun theMimeTypeIdentifiesA7z() {
        assertEquals(FileType.SEVEN_Z, FileClassifier.classify("", listOf("application/x-7z-compressed")) { null })
    }

    @Test fun multiPartParts_stayOnTheFallbackRoute() {
        // ".7z.001" is only the first slice of a split archive: not offered as a browsable archive.
        assertEquals(null, FileClassifier.byName("big.7z.001"))
    }
}
