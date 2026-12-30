package com.personalserver.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The 3D viewer: what it opens, which companion files the page may reach, what it is told by the page, and how locked down the page is. */
class Model3dTest {

    @get:Rule val tmp = TemporaryFolder()

    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/personalserver/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()

    // ---- Recognising models ---------------------------------------------------------------------------------------

    @Test fun everySupportedExtensionIsA3dModelByName() {
        for (e in Model3dLogic.EXTENSIONS) assertEquals(e, FileType.MODEL_3D, FileClassifier.byName("thing.$e"))
        assertEquals(FileType.MODEL_3D, FileClassifier.byName("SCAN.STL"))
        assertEquals(Model3dLogic.EXTENSIONS, FileClassifier.extensionsOf(FileType.MODEL_3D))
        assertEquals("a picture is still a picture", FileType.IMAGE, FileClassifier.byName("a.png"))
    }

    @Test fun modelsAreRecognisedByMimeTypeAndByTheStartOfAGlb() {
        assertEquals(FileType.MODEL_3D, FileClassifier.byMime("model/gltf-binary"))
        assertEquals(FileType.MODEL_3D, FileClassifier.byMime("model/stl"))
        assertEquals(FileType.MODEL_3D, FileClassifier.byMime("application/sla"))
        assertEquals(FileType.MODEL_3D, FileClassifier.bySignature("glTF".toByteArray() + ByteArray(20)))
        assertEquals("share and open-with carry a real type", "model/gltf-binary", FileClassifier.mimeForName("duck.glb"))
        assertEquals("model/stl", FileClassifier.mimeForName("part.stl"))
    }

    @Test fun theViewerFormatComesFromTheNameThenFromTheContent() {
        assertEquals("glb", Model3dLogic.formatOf("duck.GLB", null))
        assertEquals("obj", Model3dLogic.formatOf("a.obj", ByteArray(0)))
        assertEquals("a file with no extension that starts with glTF is a GLB", "glb", Model3dLogic.formatOf("download", "glTF\u0002\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("gltf", Model3dLogic.formatOf("download", "  {\"asset\":{\"version\":\"2.0\"}}".toByteArray()))
        assertNull("some other JSON", Model3dLogic.formatOf("download", "{\"name\":1}".toByteArray()))
        assertNull(Model3dLogic.formatOf("notes.txt", "hello world".toByteArray()))
        assertNull(Model3dLogic.formatOf("download", null))
    }

    @Test fun theRouterOpensModelsInTheModelViewer() {
        assertTrue(source("ViewerRouter.kt").contains("FileType.MODEL_3D -> ModelViewerActivity::class.java"))
        assertEquals("3D", com.personalserver.app.fm.FileIcons.specFor("duck.glb").label)
    }

    // ---- Companion files -------------------------------------------------------------------------------------------

    @Test fun aCompanionFileNextToTheModelIsServedAndNothingOutsideItIs() {
        val base = tmp.newFolder("models")
        File(base, "wood.png").writeText("png")
        File(base, "my texture.jpg").writeText("jpg")
        File(base, "textures").mkdir(); File(base, "textures/bark.jpg").writeText("x")
        File(base, "dir").mkdir()
        val outside = tmp.newFile("secret.txt")
        assertEquals("wood.png", Model3dLogic.companionFile(base, "wood.png")?.name)
        assertEquals("a space arrives percent-encoded", "my texture.jpg", Model3dLogic.companionFile(base, "my%20texture.jpg")?.name)
        assertEquals("bark.jpg", Model3dLogic.companionFile(base, "textures/bark.jpg")?.name)
        assertNull("not there", Model3dLogic.companionFile(base, "missing.png"))
        assertNull("a folder is not a file", Model3dLogic.companionFile(base, "dir"))
        for (bad in listOf("../secret.txt", "textures/../../secret.txt", "..%2Fsecret.txt", "%2e%2e/secret.txt", "/etc/passwd", "textures//bark.jpg", ".", "", "a\\b.png", "wood.png%00.txt", "x".repeat(500))) {
            assertNull("refused: $bad", Model3dLogic.companionFile(base, bad))
        }
        assertTrue(outside.isFile)
    }

    @Test fun aLinkThatLeadsOutOfTheFolderIsRefused() {
        val base = tmp.newFolder("m2")
        val outside = tmp.newFile("private.png")
        try { java.nio.file.Files.createSymbolicLink(File(base, "link.png").toPath(), outside.toPath()) } catch (e: Exception) { return }   // no links on this file system
        assertNull(Model3dLogic.companionFile(base, "link.png"))
    }

    @Test fun aMissingPictureIsAnsweredWithAClearOne() {
        assertTrue(Model3dLogic.isImageName("textures/a.PNG") && Model3dLogic.isImageName("b.jpeg"))
        assertFalse(Model3dLogic.isImageName("scene.bin"))
        val png = Model3dLogic.TRANSPARENT_PNG
        assertEquals(0x89.toByte(), png[0]); assertEquals('P'.code.toByte(), png[1])
    }

    // ---- What the page says ------------------------------------------------------------------------------------------

    @Test fun onlyLinesFromTheViewerAreHeard() {
        assertNull(Model3dLogic.parseLine("hello"))
        assertNull(Model3dLogic.parseLine("FM3D|"))
        assertNull(Model3dLogic.parseLine(null))
        val l = Model3dLogic.parseLine("FM3D|ready|{\"a\":1}")!!
        assertEquals("ready", l.kind); assertEquals("{\"a\":1}", l.payload)
        assertEquals("a bar inside the payload stays in the payload", "{\"m\":\"a|b\"}", Model3dLogic.parseLine("FM3D|error|{\"m\":\"a|b\"}")!!.payload)
    }

    @Test fun theFactsOfAModelAreReadAndDescribed() {
        val payload = "{\"bytes\":41988,\"ext\":\"glb\",\"size\":[2.700000047683716,2.700000047683716,0.699999988079071],\"zUp\":false,\"meshes\":3,\"vertices\":1024,\"triangles\":2048,\"points\":0,\"materials\":2,\"textures\":1,\"animations\":1}"
        val f = Model3dLogic.parseFacts(payload)!!
        assertEquals(2048L, f.triangles); assertEquals(1024L, f.vertices); assertEquals(3, f.meshes); assertEquals(1, f.animations); assertFalse(f.zUp)
        assertEquals(3, f.size!!.size)
        val text = Model3dLogic.describe(f, listOf("wood.png"), hasFolderAccess = false)
        assertTrue(text.contains("3D model (GLB)") && text.contains("Triangles: 2,048") && text.contains("Size: 2.70 x 2.70 x 0.70"))
        assertTrue("says what was missing and how to fix it", text.contains("wood.png") && text.contains("All files access"))
        assertFalse(Model3dLogic.describe(f, listOf("wood.png"), true).contains("All files access"))
        assertTrue(Model3dLogic.parseFacts("{\"zUp\":true,\"meshes\":1,\"vertices\":3}")!!.zUp)
        assertNull(Model3dLogic.parseFacts("{}"))
        val point = Model3dLogic.parseFacts("{\"bytes\":9,\"ext\":\"ply\",\"meshes\":0,\"vertices\":0,\"triangles\":0,\"points\":4000}")!!
        assertTrue(Model3dLogic.describe(point, emptyList(), true).contains("Points: 4,000"))
    }

    @Test fun anErrorLineGivesItsCodeAndMessage() {
        assertEquals("parse" to "This file could not be read. bad \"thing\"", Model3dLogic.errorOf("{\"code\":\"parse\",\"message\":\"This file could not be read. bad \\\"thing\\\"\"}"))
        assertNull(Model3dLogic.errorOf("{}"))
    }

    // ---- How locked down the page is -------------------------------------------------------------------------------------

    @Test fun theViewerFilesAreInTheApp() {
        val dir = File(appDir, "src/main/assets/viewer3d")
        for (f in listOf("index.html", "viewer3d.js", "draco/draco_wasm_wrapper.js", "draco/draco_decoder.wasm")) assertTrue("$f is bundled", File(dir, f).isFile && File(dir, f).length() > 100)
        assertTrue("the page's own source and build script are kept", File(appDir.canonicalFile.parentFile, "tools/viewer3d/main.js").isFile && File(appDir.canonicalFile.parentFile, "tools/viewer3d/build.mjs").isFile)
    }

    @Test fun thePageAllowsNoNetworkAndNoOutsideScripts() {
        val html = File(appDir, "src/main/assets/viewer3d/index.html").readText()
        val csp = Regex("Content-Security-Policy\" content=\"([^\"]+)\"").find(html)!!.groupValues[1]
        assertTrue(csp.startsWith("default-src 'none'"))
        assertTrue("scripts only from the page's own origin, plus the decoder workers", csp.contains("script-src 'self' 'wasm-unsafe-eval' blob:"))
        assertFalse("script-src must not allow inline script", Regex("script-src[^;]*'unsafe-inline'").containsMatchIn(csp))
        assertFalse("script-src must not allow eval", Regex("script-src[^;]*'unsafe-eval'").containsMatchIn(csp))
        assertFalse("nothing may be fetched from the internet", csp.contains("http:") || csp.contains("https:") || csp.contains("*"))
        assertTrue(csp.contains("connect-src 'self' blob: data:"))
        assertFalse("the page has no inline script", Regex("<script(?![^>]*\\bsrc=)[^>]*>").containsMatchIn(html))
    }

    @Test fun theActivityLocksTheWebViewDown() {
        val a = source("ModelViewerActivity.kt")
        assertFalse("no bridge object into the app", a.contains("addJavascriptInterface"))
        for (setting in listOf("allowFileAccess = false", "allowContentAccess = false", "allowFileAccessFromFileURLs = false", "allowUniversalAccessFromFileURLs = false", "domStorageEnabled = false", "MIXED_CONTENT_NEVER_ALLOW")) {
            assertTrue("$setting", a.contains(setting))
        }
        assertTrue("every address outside the private origin is refused, never passed on to the network", a.contains("if (scheme != \"https\" || url.host != HOST) return refused(403"))
        assertTrue("the page never navigates", a.contains("shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true"))
        assertTrue(a.contains("HOST = \"model3d.viewer.invalid\""))
        assertTrue("only these two decoder files are served", a.contains("draco_wasm_wrapper.js") && a.contains("draco_decoder.wasm"))
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue(Regex("<activity\\s[^>]*ModelViewerActivity[^>]*android:exported=\"false\"").containsMatchIn(manifest))
    }

    @Test fun theLicenceOfTheLibraryIsShownInTheApp() {
        val notices = File(appDir, "src/main/res/raw/notices.txt").readText()
        assertTrue(notices.contains("three.js") && notices.contains("MIT") && notices.contains("Draco"))
        assertNotNull(Regex("2010-20\\d\\d three\\.js authors").find(notices))
    }
}
