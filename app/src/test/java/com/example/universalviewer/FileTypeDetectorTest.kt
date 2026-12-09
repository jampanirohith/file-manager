package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTypeDetectorTest {
    @Test fun extensionOfPython() {
        assertEquals("py", FileTypeDetector.extensionOf("main.PY"))
    }

    @Test fun extensionOfDockerfile() {
        assertEquals("dockerfile", FileTypeDetector.extensionOf("Dockerfile"))
    }

    @Test fun mimeForMarkdown() {
        assertEquals("text/markdown", FileTypeDetector.mimeForName("README.md"))
    }

    @Test fun mimeForPython() {
        assertEquals("text/x-python", FileTypeDetector.mimeForName("script.py"))
    }
}
