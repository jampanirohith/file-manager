package com.personalserver.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageFactsTest {

    @Test fun exposureAndAperture() {
        assertEquals("1/250 s", ImageFacts.exposure(0.004))
        assertEquals("2.0 s", ImageFacts.exposure(2.0))
        assertEquals("1/2 s", ImageFacts.exposure(0.5))
        assertEquals("f/1.8", ImageFacts.aperture(1.8))
        assertEquals("f/2", ImageFacts.aperture(2.0))
        assertEquals("26 mm", ImageFacts.focalLength(26.0))
    }

    @Test fun orientationLabelsAndNeed() {
        assertEquals("Normal", ImageFacts.orientationLabel(1))
        assertEquals("Rotated 90° clockwise", ImageFacts.orientationLabel(6))
        assertFalse(ImageFacts.needsOrientation(0))
        assertFalse(ImageFacts.needsOrientation(1))
        assertTrue(ImageFacts.needsOrientation(6))
    }

    @Test fun dateIsTidiedOrLeftAlone() {
        assertEquals("2024-05-17 14:03", ImageFacts.date("2024:05:17 14:03:22"))
        assertEquals("sometime", ImageFacts.date(" sometime "))
    }

    @Test fun megapixels() {
        assertEquals("12.2 MP", ImageFacts.megapixels(4032, 3024))
        assertEquals("under 0.1 MP", ImageFacts.megapixels(100, 100))
    }

    @Test fun describeWithoutMetadataShowsOnlyDimensions() {
        val text = ImageFacts.describe(800, 600, null, null)
        assertTrue(text.startsWith("Dimensions\n800 × 600 px"))
        assertFalse(text.contains("Camera"))
    }

    @Test fun describeMergesRepeatedMakeAndNeverPrintsCoordinates() {
        val exif = ImageFacts.Exif(make = "Google", model = "Google Pixel 8", orientation = 6, hasLocation = true,
            exposureSeconds = 0.004, fNumber = 1.7, iso = 100, focalLengthMm = 6.9)
        val text = ImageFacts.describe(4000, 3000, exif, null)
        assertTrue(text.contains("Camera\nGoogle Pixel 8"))
        assertFalse(text.contains("Google Google"))
        assertTrue(text.contains("1/250 s · f/1.7 · ISO 100 · 7 mm"))
        assertTrue(text.contains("Rotated 90° clockwise (applied when shown)"))
        assertTrue(text.contains("Location\nIncluded in this photo"))
        assertFalse("only that the photo has a place, never where", text.contains("°N") || text.contains("°S"))
    }
}
