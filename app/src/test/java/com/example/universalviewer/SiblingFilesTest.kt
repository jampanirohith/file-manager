package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SiblingFilesTest {
    @Test fun primaryVolumeDocumentId() {
        assertEquals("/storage/emulated/0/DCIM/Camera/a.jpg", SiblingFiles.documentIdToPath("primary:DCIM/Camera/a.jpg"))
    }

    @Test fun sdCardDocumentId() {
        assertEquals("/storage/1A2B-3C4D/Pictures/a.png", SiblingFiles.documentIdToPath("1A2B-3C4D:Pictures/a.png"))
    }

    @Test fun rawDownloadsId() {
        assertEquals("/storage/emulated/0/Download/x.jpg", SiblingFiles.documentIdToPath("raw:/storage/emulated/0/Download/x.jpg"))
    }

    @Test fun mediaAndOpaqueIdsAreNotGuessed() {
        assertNull(SiblingFiles.documentIdToPath("image:1234"))
        assertNull(SiblingFiles.documentIdToPath("1234"))
        assertNull(SiblingFiles.documentIdToPath("raw:relative/path"))
    }

    @Test fun parentTraversalIsRejected() {
        assertNull(SiblingFiles.documentIdToPath("primary:../../data/data/x"))
    }
}
