package com.personalserver.app.fm

import com.personalserver.app.storage.MapKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pins (home screen icons and the Quick access widget): the encoding, the signature, the list, and what the source and manifest promise. */
class PinTest {

    private val folder = Pin(PinKind.FOLDER, "phone", "/storage/emulated/0/Download", "Download")
    private val file = Pin(PinKind.FILE, "phone", "/storage/emulated/0/Documents/Résumé \u2013 final.pdf", "Résumé \u2013 final.pdf")
    private val storage = Pin(PinKind.STORAGE, "vol:ABCD-1234", "", "SD card")

    // ---- Encoding ---------------------------------------------------------------------------------------------

    @Test fun everyKindSurvivesTheRoundTrip() {
        for (p in listOf(folder, file, storage, Pin(PinKind.FOLDER, "dev:abc", "a\tb\nc", "tab\tand\nline break"))) {
            val text = p.encode()
            assertFalse("one line, so a list can keep one per line", text.contains('\n'))
            assertEquals(p, Pin.decode(text))
        }
    }

    @Test fun damagedOrForgedTextIsNotAPin() {
        assertNull(Pin.decode(null))
        assertNull(Pin.decode(""))
        assertNull(Pin.decode("not a pin"))
        assertNull(Pin.decode("a\tb\tc"))
        assertNull(Pin.decode(folder.encode() + "\textra"))
        assertNull("unknown kind", Pin.decode(listOf("NOPE", "phone", "/x", "x").joinToString("\t") { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }))
        assertNull("a storage never carries an item", Pin.decode(Pin(PinKind.STORAGE, "phone", "/x", "x").encode()))
        assertNull("a folder needs an item", Pin.decode(Pin(PinKind.FOLDER, "phone", "", "x").encode()))
        assertNull("a pin needs a storage", Pin.decode(Pin(PinKind.FOLDER, "", "/x", "x").encode()))
        assertNull("far too long", Pin.decode("a".repeat(Pin.MAX_ENCODED + 1)))
    }

    @Test fun theNameIsNotPartOfWhatIsPinned() {
        assertEquals(folder.key, folder.copy(name = "Renamed").key)
        assertEquals(folder.shortcutId, folder.copy(name = "Renamed").shortcutId)
        assertNotEquals(folder.shortcutId, file.shortcutId)
        assertNotEquals("a folder and a file with the same id are two things", folder.shortcutId, folder.copy(kind = PinKind.FILE).shortcutId)
        assertTrue(folder.shortcutId.startsWith("pin_"))
    }

    // ---- Signature --------------------------------------------------------------------------------------------

    @Test fun aSignedPinVerifiesAndAnythingElseDoesNot() {
        val signer = PinSigner(ByteArray(32) { it.toByte() })
        val sig = signer.sign(folder)
        assertEquals(32, sig.length)
        assertTrue(signer.verify(folder, sig))
        assertFalse("another folder", signer.verify(file, sig))
        assertFalse("changed id", signer.verify(folder.copy(itemId = "/storage/emulated/0/DCIM"), sig))
        assertFalse("missing", signer.verify(folder, null))
        assertFalse("empty", signer.verify(folder, ""))
        assertFalse("short", signer.verify(folder, sig.take(31)))
        assertFalse("not the same text", signer.verify(folder, sig.replace(sig[0], if (sig[0] == 'a') 'b' else 'a')))
    }

    @Test fun anotherInstallsSignatureIsRefused() {
        val mine = PinSigner(ByteArray(32) { 1 })
        val theirs = PinSigner(ByteArray(32) { 2 })
        assertFalse(mine.verify(folder, theirs.sign(folder)))
    }

    @Test fun theSecretIsMadeOnceAndKept() {
        val store = MapKeyValueStore()
        val a = PinSigner.forStore(store).sign(folder)
        val b = PinSigner.forStore(store).sign(folder)
        assertEquals("the same install signs the same way every time", a, b)
        assertNotNull(store.getString("pin.secret", null))
        assertNotEquals("a fresh install has its own secret", a, PinSigner.forStore(MapKeyValueStore()).sign(folder))
        store.putString("pin.secret", "!!not base64!!")
        assertEquals("a damaged secret is replaced, never used", 32, PinSigner.forStore(store).sign(folder).length)
    }

    // ---- The list ---------------------------------------------------------------------------------------------

    @Test fun theListKeepsTheOrderAndNeverHoldsTheSameThingTwice() {
        val q = QuickAccess(MapKeyValueStore())
        assertTrue(q.all().isEmpty())
        assertTrue(q.add(folder)); assertTrue(q.add(file)); assertTrue(q.add(storage))
        assertEquals(listOf(folder, file, storage), q.all())
        assertTrue(q.add(folder.copy(name = "Downloads (renamed)")))
        assertEquals("pinning it again only refreshes the name", 3, q.size)
        assertEquals("Downloads (renamed)", q.all()[0].name)
        assertTrue(q.contains(file.key))
        assertTrue(q.remove(file.key)); assertFalse(q.remove(file.key))
        assertEquals(2, q.size)
        q.clear(); assertEquals(0, q.size)
    }

    @Test fun theListHoldsAtMostTheLimit() {
        val q = QuickAccess(MapKeyValueStore(), max = 3)
        val many = (1..5).map { Pin(PinKind.FOLDER, "phone", "/f$it", "f$it") }
        assertEquals(3, q.addAll(many))
        assertEquals(many.take(3), q.all())
        assertFalse(q.add(many[4]))
        assertTrue("one that is already there is not refused when full", q.add(many[0]))
        assertEquals(24, QuickAccess.MAX)
    }

    @Test fun aDamagedLineIsSkippedNotFatal() {
        val store = MapKeyValueStore()
        store.putString("quick.pins", listOf(folder.encode(), "garbage", "", file.encode(), folder.encode()).joinToString("\n"))
        assertEquals(listOf(folder, file), QuickAccess(store).all())
    }

    @Test fun theLabelsAreShortAndPlain() {
        assertEquals("Personal Server", PinText.shortLabel("  "))
        assertEquals("Download", PinText.shortLabel("Download"))
        val long = PinText.shortLabel("A very long folder name that goes on and on")
        assertTrue(long.length <= 24 && long.endsWith("…"))
        assertEquals("Storage", PinText.subtitle(storage, "SD card"))
        assertEquals("Folder · This phone", PinText.subtitle(folder, PinText.where("phone")))
        assertEquals("File", PinText.subtitle(file, null))
        assertEquals("SD card", PinText.where("vol:ABCD-1234"))
        assertEquals("Google Drive", PinText.where("drive:me@example.com"))
        assertEquals(StorageGlyph.DEVICE, storageGlyphOf("dev:123"))
        assertEquals(StorageGlyph.COMMON, storageGlyphOf("common"))
        assertEquals(StorageGlyph.GENERIC, storageGlyphOf("somewhere"))
    }

    // ---- What the source and the manifest promise ---------------------------------------------------------------

    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/personalserver/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()
    private fun manifest() = File(appDir, "src/main/AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    @Test fun theWidgetIsDeclaredAndNeitherPartIsExported() {
        val m = manifest()
        val receiver = Regex("<receiver\\s[^>]*QuickAccessWidget[^>]*>").find(m)!!.value
        assertTrue(receiver.contains("android:exported=\"false\""))
        assertTrue(m.contains("android.appwidget.action.APPWIDGET_UPDATE") && m.contains("@xml/quick_access_widget_info"))
        val service = Regex("<service\\s[^>]*QuickAccessService[^>]*>").find(m)!!.value
        assertTrue("only the system may bind the row service", service.contains("android.permission.BIND_REMOTEVIEWS") && service.contains("android:exported=\"false\""))
        assertTrue(File(appDir, "src/main/res/layout/widget_quick_access.xml").isFile)
        assertTrue(File(appDir, "src/main/res/layout/widget_quick_item.xml").isFile)
        assertTrue(File(appDir, "src/main/res/xml/quick_access_widget_info.xml").isFile)
        // the widget never wakes the phone by itself: updates are pushed when the list changes
        assertTrue(File(appDir, "src/main/res/xml/quick_access_widget_info.xml").readText().contains("updatePeriodMillis=\"0\""))
    }

    @Test fun aPinIsCheckedBeforeAnythingIsOpened() {
        val a = source("fm/PersonalServerActivity.kt")
        assertTrue("an already open screen is reused", a.contains("override fun onNewIntent"))
        val open = a.substringAfter("private fun openPinFrom")
        assertTrue(open.indexOf("PinActions.verified") in 0 until open.indexOf("services.inBackground"))
        assertTrue("an unsigned or old pin is refused with a message", open.contains("out of date"))
        assertTrue("handled once", open.contains("intent.action = Intent.ACTION_MAIN"))
        val p = source("fm/PinActions.kt")
        assertTrue(p.substringAfter("fun verified").substringBefore("fun isPinIntent").contains("verify("))
        assertTrue("the template for the widget's rows is a mutable PendingIntent aimed at the activity by class", source("fm/QuickAccessWidget.kt").contains("FLAG_MUTABLE") && source("fm/QuickAccessWidget.kt").contains("PersonalServerActivity::class.java"))
    }

    @Test fun onlyWhatIsReallyOnThePhoneCanBePinnedAsAFile() {
        val p = source("fm/PinActions.kt").substringAfter("fun pinFor").substringBefore("// ---- Intents")
        assertTrue(p.contains("localFile(item.itemId) != null -> Pin(PinKind.FILE"))
        assertTrue("a listing of a file on another device is not offered", p.contains("else -> null"))
    }

    @Test fun pinsCanBeAddedFromEveryPlaceThePersonLooks() {
        assertTrue("selection menu", source("fm/SelectionActions.kt").contains("PinActions.menuRows"))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue("storage list long press", browse.contains("PinActions.storageOptions"))
        assertTrue("folder menu", browse.contains("Add this folder to home screen"))
        assertTrue("Home cards", source("fm/HomeScreen.kt").contains("PinActions.storageOptions") && source("fm/ExtraCards.kt").contains("PinActions.storageOptions"))
        assertTrue("Settings lists and removes", source("fm/SettingsActivity.kt").contains("PinActions.manage"))
    }
}
