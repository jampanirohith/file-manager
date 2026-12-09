package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectionPolicyTest {

    @Test fun sameKindBecomesACollection() {
        assertEquals(CollectionPolicy.Kind.IMAGE, CollectionPolicy.collectionKind(listOf(FileType.IMAGE, FileType.IMAGE, FileType.IMAGE)))
        assertEquals(CollectionPolicy.Kind.VIDEO, CollectionPolicy.collectionKind(listOf(FileType.VIDEO, FileType.VIDEO)))
    }

    @Test fun loneMixedOrOtherSharesAreNotCollections() {
        assertNull(CollectionPolicy.collectionKind(listOf(FileType.IMAGE)))
        assertNull(CollectionPolicy.collectionKind(emptyList()))
        assertNull(CollectionPolicy.collectionKind(listOf(FileType.IMAGE, FileType.VIDEO)))
        assertNull(CollectionPolicy.collectionKind(listOf(FileType.IMAGE, null)))
        assertNull(CollectionPolicy.collectionKind(listOf(FileType.PDF, FileType.PDF)))
    }

    private val isPicture = { n: String -> FileClassifier.byName(n) == FileType.IMAGE }

    @Test fun folderIsFilteredNaturallySortedAndCurrentFound() {
        val names = listOf("notes.txt", "img10.jpg", "img2.jpg", "IMG1.PNG", "clip.mp4")
        val a = CollectionPolicy.arrangeFolder(names, "img2.jpg", isPicture)
        assertEquals(listOf("IMG1.PNG", "img2.jpg", "img10.jpg"), a.order.map { names[it] })
        assertEquals(1, a.currentPosition)
    }

    @Test fun missingCurrentFileIsReportedNotGuessed() {
        val names = listOf("a.jpg", "b.jpg")
        assertEquals(-1, CollectionPolicy.arrangeFolder(names, "c.jpg", isPicture).currentPosition)
        assertEquals(-1, CollectionPolicy.arrangeFolder(names, null, isPicture).currentPosition)
    }

    @Test fun caseOnlyMatchWorksUnlessAmbiguous() {
        assertEquals(0, CollectionPolicy.arrangeFolder(listOf("Photo.JPG"), "photo.jpg", isPicture).currentPosition)
        // two files that differ only by case: refuse to guess which one the user opened
        assertEquals(-1, CollectionPolicy.arrangeFolder(listOf("photo.jpg", "PHOTO.jpg"), "Photo.jpg", isPicture).currentPosition)
        // an exact name always wins; "PHOTO.jpg" sorts before "photo.jpg", so the exact match sits at position 1
        assertEquals(1, CollectionPolicy.arrangeFolder(listOf("photo.jpg", "PHOTO.jpg"), "photo.jpg", isPicture).currentPosition)
    }

    @Test fun counterAndWrap() {
        assertEquals("1 / 5", CollectionPolicy.counter(0, 5))
        assertEquals(4, CollectionPolicy.wrap(0, -1, 5))
        assertEquals(0, CollectionPolicy.wrap(4, 1, 5))
        assertEquals(0, CollectionPolicy.wrap(3, 1, 0))
    }
}
