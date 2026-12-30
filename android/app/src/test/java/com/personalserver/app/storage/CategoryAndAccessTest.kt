package com.personalserver.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryAndAccessTest {
    @Test fun namesMapToTheirCategory() {
        assertEquals(Category.IMAGES, Categories.of("a.JPG"))
        assertEquals(Category.VIDEOS, Categories.of("a.mkv"))
        assertEquals(Category.AUDIO, Categories.of("a.flac"))
        assertEquals(Category.DOCUMENTS, Categories.of("a.pdf"))
        assertEquals(Category.DOCUMENTS, Categories.of("a.docx"))
        assertEquals(Category.DOCUMENTS, Categories.of("notes.txt"))
        assertEquals(Category.DOCUMENTS, Categories.of("book.epub"))
        assertEquals(Category.ARCHIVES, Categories.of("a.zip"))
        assertEquals(Category.ARCHIVES, Categories.of("a.7z"))
        assertEquals(Category.ARCHIVES, Categories.of("a.tar"))
        assertEquals(Category.APK, Categories.of("app.apk"))
        assertEquals(Category.APK, Categories.of("app.xapk"))
        assertEquals(Category.OTHER, Categories.of("data.bin"))
        assertEquals(Category.OTHER, Categories.of("noextension"))
        assertEquals(Category.OTHER, Categories.of("main.kt"))
    }

    @Test fun everyKindOfFileIsInExactlyOneCategory() {
        for (c in listOf(Category.IMAGES, Category.VIDEOS, Category.AUDIO, Category.DOCUMENTS, Category.ARCHIVES, Category.APK))
            for (e in Categories.extensions(c)) assertEquals("$e should be in $c", c, Categories.of("x.$e"))
    }

    @Test fun mediaCategoriesQueryTheMediaType() {
        assertEquals("media_type = ?", Categories.selection(Category.IMAGES)!!.clause)
        assertEquals(listOf("1"), Categories.selection(Category.IMAGES)!!.args)
        assertEquals(listOf("2"), Categories.selection(Category.AUDIO)!!.args)
        assertEquals(listOf("3"), Categories.selection(Category.VIDEOS)!!.args)
    }

    @Test fun extensionCategoriesUseOnePlaceholderPerExtension() {
        val s = Categories.selection(Category.APK)!!
        assertEquals(Categories.APK_EXTENSIONS.size, s.args.size)
        assertEquals(s.args.size, s.clause.count { it == '?' })
        assertTrue(s.args.all { it.startsWith("%.") && it == it.lowercase() })
        assertTrue(s.clause.startsWith("(") && s.clause.endsWith(")"))
    }

    @Test fun otherExcludesKnownExtensionsAndFolders() {
        val s = Categories.selection(Category.OTHER)!!
        assertEquals(s.clause.count { it == '?' }, s.args.size)
        assertTrue(s.clause.contains("NOT ("))
        assertTrue(s.args.contains("%.pdf"))
        assertTrue(s.args.contains("%/.%"))
    }

    @Test fun downloadsIsAFolderNotAQuery() {
        assertNull(Categories.selection(Category.DOWNLOADS))
        assertNotNull(Category.fromId("downloads"))
        assertNull(Category.fromId("nope"))
    }

    @Test fun queriesUseOnlyPlainColumnsBecauseNewAndroidRefusesFunctions() {
        // Android 11+ validates MediaStore queries against a strict grammar; a refused query used to show up as an empty category.
        assertEquals("date_modified DESC", Categories.QUERY_ORDER)
        for (c in Category.values()) {
            val s = Categories.selection(c) ?: continue
            assertTrue("$c: ${s.clause}", !s.clause.contains("lower(", ignoreCase = true))
        }
        assertTrue(Categories.isVisual(Category.IMAGES) && Categories.isVisual(Category.VIDEOS))
        assertTrue(!Categories.isVisual(Category.AUDIO) && !Categories.isVisual(Category.DOCUMENTS))
    }

    // ---- access ----
    private fun mode(sdk: Int, all: Boolean = false, read: Boolean = false, write: Boolean = false, img: Boolean = false, vid: Boolean = false, aud: Boolean = false) =
        AccessPolicy.mode(AccessPolicy.Facts(sdk, all, read, write, img, vid, aud))

    @Test fun allFilesAccessGivesFullAccessFromAndroid11() {
        assertEquals(AccessMode.FULL, mode(30, all = true))
        assertEquals(AccessMode.FULL, mode(37, all = true))
        assertEquals(AccessMode.NONE, mode(37))
    }
    @Test fun android9NeedsReadAndWrite() {
        assertEquals(AccessMode.FULL, mode(28, read = true, write = true))
        assertEquals(AccessMode.LIMITED_MEDIA, mode(28, read = true))
        assertEquals(AccessMode.NONE, mode(28))
    }
    @Test fun android10To12ReadPermissionIsMediaOnly() {
        for (sdk in 29..32) assertEquals(AccessMode.LIMITED_MEDIA, mode(sdk, read = true))
        assertEquals(AccessMode.NONE, mode(31))
    }
    @Test fun android13UsesTheThreeMediaPermissions() {
        assertEquals(AccessMode.LIMITED_MEDIA, mode(33, img = true))
        assertEquals(AccessMode.LIMITED_MEDIA, mode(34, aud = true))
        assertEquals(AccessMode.NONE, mode(33, read = true))
    }
    @Test fun requestedPermissionsFollowTheAndroidLevel() {
        assertEquals(3, AccessPolicy.limitedPermissions(33).size)
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), AccessPolicy.limitedPermissions(32))
        assertEquals(2, AccessPolicy.legacyFullPermissions(28).size)
        assertTrue(AccessPolicy.legacyFullPermissions(30).isEmpty())
        assertTrue(AccessPolicy.needsAllFilesPage(30)); assertFalse(AccessPolicy.needsAllFilesPage(29))
    }
    @Test fun limitedModeListsOnlyMedia() {
        assertTrue(AccessPolicy.canList(Category.IMAGES, AccessMode.LIMITED_MEDIA))
        assertFalse(AccessPolicy.canList(Category.DOCUMENTS, AccessMode.LIMITED_MEDIA))
        assertFalse(AccessPolicy.canList(Category.IMAGES, AccessMode.NONE))
        assertTrue(AccessPolicy.canList(Category.OTHER, AccessMode.FULL))
    }

    // ---- settings ----
    @Test fun settingsHaveSafeDefaultsAndRoundTrip() {
        val s = FmSettings(MapKeyValueStore())
        assertEquals(ViewMode.LIST, s.viewMode); assertEquals(SortSpec(), s.sort); assertFalse(s.showHidden); assertFalse(s.syncOnMobileData)
        s.viewMode = ViewMode.GRID; s.sort = SortSpec(SortKey.SIZE, false); s.showHidden = true
        assertEquals(ViewMode.GRID, s.viewMode); assertEquals(SortSpec(SortKey.SIZE, false), s.sort); assertTrue(s.showHidden)
    }
    @Test fun corruptStoredSettingsFallBackToDefaults() {
        val store = MapKeyValueStore(); store.putString("fm.view_mode", "SIDEWAYS"); store.putString("fm.sort", "???")
        val s = FmSettings(store)
        assertEquals(ViewMode.LIST, s.viewMode); assertEquals(SortSpec(), s.sort)
    }

    // ---- registry ----
    @Test fun registryFindsTheDeepestOwner() {
        val tmp = java.nio.file.Files.createTempDirectory("reg").toFile()
        try {
            val inner = java.io.File(tmp, "sd").apply { mkdirs() }
            val reg = StorageRegistry()
            reg.register(LocalStorageProvider("phone", "Phone", LocationKind.PHONE, tmp))
            reg.register(LocalStorageProvider("sd", "SD", LocationKind.REMOVABLE, inner))
            assertEquals("sd", reg.localOwnerOf(java.io.File(inner, "x.txt").path)!!.id)
            assertEquals("phone", reg.localOwnerOf(java.io.File(tmp, "y.txt").path)!!.id)
            assertNull(reg.localOwnerOf("/definitely/elsewhere"))
            var changes = 0; reg.onChanged { changes++ }
            reg.unregister("sd"); assertEquals(1, changes); assertNull(reg.get("sd"))
            reg.replacePrefix("p", emptyList()); assertNull(reg.get("phone"))
        } finally { tmp.deleteRecursively() }
    }
}
