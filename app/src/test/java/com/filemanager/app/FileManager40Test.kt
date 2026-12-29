package com.filemanager.app

import com.filemanager.app.fm.MusicQueue
import com.filemanager.app.storage.Albums
import com.filemanager.app.storage.CancelToken
import com.filemanager.app.storage.Category
import com.filemanager.app.storage.DateGroups
import com.filemanager.app.storage.GalleryFilter
import com.filemanager.app.storage.GalleryTab
import com.filemanager.app.storage.HeadedRows
import com.filemanager.app.storage.HomeCategories
import com.filemanager.app.storage.LocalStorageProvider
import com.filemanager.app.storage.LocationKind
import com.filemanager.app.storage.PathUtil
import com.filemanager.app.storage.SongText
import com.filemanager.app.storage.StorageException
import com.filemanager.app.storage.StorageItem
import com.filemanager.app.storage.TransferKind
import com.filemanager.app.storage.TransferManager
import com.filemanager.app.storage.TransferRequest
import com.filemanager.app.storage.TransferState
import com.filemanager.app.storage.TransferStatus
import com.filemanager.app.vault.VaultCrypto
import com.filemanager.app.vault.VaultIndex
import com.filemanager.app.vault.VaultProvider
import com.filemanager.app.vault.VaultSession
import com.filemanager.app.vault.VaultStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tests for 4.0: the Gallery (date headings, the Show filter, albums), Music (folders, queues, shuffle), the Home tiles, copying into and out of
 * the private vault, the video settings sheet and the build setup.
 */
class FileManager40Test {
    @get:Rule val tmp = TemporaryFolder()

    private val appDir get() = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
    private val pkgDir get() = File(appDir, "src/main/java/com/filemanager/app")
    private fun source(relative: String) = File(pkgDir, relative).readText()

    // ---- Gallery: headings by day ------------------------------------------------------------------------------------

    private val india: ZoneId = ZoneId.of("Asia/Kolkata")
    private val london: ZoneId = ZoneId.of("Europe/London")

    private fun at(zone: ZoneId, y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0): Long = ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()

    /** Tuesday 29 December 2026, 10:00 in India. */
    private val now get() = at(india, 2026, 12, 29, 10)

    private fun label(millis: Long, zone: ZoneId = india) = DateGroups.label(millis, now, zone, Locale.ENGLISH)

    @Test fun todayAndYesterdayAreNamedAndTheRestOfTheWeekUsesTheWeekday() {
        assertEquals("Today", label(at(india, 2026, 12, 29, 0, 5)))
        assertEquals("Today", label(at(india, 2026, 12, 29, 9)))
        assertEquals("Yesterday", label(at(india, 2026, 12, 28, 23, 59)))
        assertEquals("Sunday", label(at(india, 2026, 12, 27)))
        assertEquals("Wednesday", label(at(india, 2026, 12, 23)))
    }

    @Test fun olderDaysShowTheDateAndAnotherYearAddsTheYear() {
        assertEquals("22 December", label(at(india, 2026, 12, 22)))
        assertEquals("5 March", label(at(india, 2026, 3, 5)))
        assertEquals("31 December 2025", label(at(india, 2025, 12, 31)))
        assertEquals("1 January 2020", label(at(india, 2020, 1, 1)))
    }

    @Test fun aFileWithNoDateHasItsOwnHeading() {
        assertEquals("No date", label(0L))
        assertEquals("No date", label(-1L))
    }

    @Test fun aHeadingStartsOnlyWhereANewDayBegins() {
        val dates = listOf(at(india, 2026, 12, 29, 9), at(india, 2026, 12, 29, 8), at(india, 2026, 12, 28, 20), at(india, 2026, 12, 28, 1), at(india, 2026, 12, 27), 0L, 0L)
        assertEquals(listOf("Today", null, "Yesterday", null, "Sunday", "No date", null), DateGroups.starts(dates, now, india, Locale.ENGLISH))
    }

    @Test fun anEmptyListHasNoHeadingsAndALongOneHasOnePerDay() {
        assertEquals(emptyList<String?>(), DateGroups.starts(emptyList(), now, india, Locale.ENGLISH))
        val sameDay = List(10_000) { at(india, 2026, 12, 29, 9) - it }
        val heads = DateGroups.starts(sameDay, now, india, Locale.ENGLISH)
        assertEquals(10_000, heads.size)
        assertEquals("Today", heads[0])
        assertEquals(1, heads.count { it != null })
    }

    @Test fun theSameMomentIsOnDifferentDaysInDifferentTimeZones() {
        // 20:00 UTC on the 28th is already the 29th in India, and still the 28th in London.
        val moment = ZonedDateTime.of(2026, 12, 28, 20, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals("Today", label(moment, india))
        assertEquals("Yesterday", DateGroups.label(moment, now, london, Locale.ENGLISH))
    }

    @Test fun aDayThatHasTwentyFiveHoursIsStillOneHeading() {
        // The clocks in London go back on Sunday 25 October 2026, so that day is 25 hours long.
        val dates = listOf(at(london, 2026, 10, 26, 0, 10), at(london, 2026, 10, 25, 23, 30), at(london, 2026, 10, 25, 0, 30), at(london, 2026, 10, 24, 23, 50))
        assertEquals(listOf("26 October", "25 October", null, "24 October"), DateGroups.starts(dates, now, london, Locale.ENGLISH))
    }

    // ---- Gallery: the rows of a list with headings --------------------------------------------------------------------------

    @Test fun headingsAreRowsOfTheirOwnAndEveryEntryKeepsItsNumber() {
        // Three days: two pictures, one, then two more.
        val rows = HeadedRows(5, listOf("Today", null, "Yesterday", "Sunday", null))
        assertEquals(8, rows.count)
        assertEquals(listOf("Today", null, null, "Yesterday", null, "Sunday", null, null), List(8) { rows.headingAt(it) })
        assertEquals(listOf(true, false, false, true, false, true, false, false), List(8) { rows.isHeading(it) })
        assertEquals(listOf(-1, 0, 1, -1, 2, -1, 3, 4), List(8) { rows.entryAt(it) })
        assertEquals(listOf(1, 2, 4, 6, 7), List(5) { rows.rowOf(it) })
    }

    @Test fun everyEntryIsFoundAgainFromItsRowAndTheHeadingsDoNotShiftAnything() {
        val heads = List(1000) { if (it % 7 == 0) "Day ${it / 7}" else null }
        val rows = HeadedRows(1000, heads)
        assertEquals(1000 + heads.count { it != null }, rows.count)
        for (entry in 0 until 1000) {
            val row = rows.rowOf(entry)
            assertEquals(entry, rows.entryAt(row))
            assertFalse(rows.isHeading(row))
            if (entry % 7 == 0) {
                assertTrue("a heading sits just above the entry it starts", rows.isHeading(row - 1))
                assertEquals("Day ${entry / 7}", rows.headingAt(row - 1))
            }
        }
        assertEquals((0 until rows.count).count { rows.isHeading(it) }, heads.count { it != null })
    }

    @Test fun aRowThatIsNotThereIsNeitherAnEntryNorAHeading() {
        val rows = HeadedRows(2, listOf("Today", null))
        assertEquals(3, rows.count)
        assertEquals(-1, rows.entryAt(3)); assertEquals(-1, rows.entryAt(-1))
        assertFalse(rows.isHeading(3)); assertNull(rows.headingAt(3)); assertNull(rows.headingAt(-1))
        assertEquals(-1, rows.rowOf(2)); assertEquals(-1, rows.rowOf(-1))
        val empty = HeadedRows(0, emptyList())
        assertEquals(0, empty.count)
        assertEquals(-1, empty.entryAt(0))
    }

    @Test fun headingsBeyondTheLastEntryAreIgnoredAndMissingOnesMeanNone() {
        val long = HeadedRows(2, listOf("A", null, "B", "C"))
        assertEquals(3, long.count)
        assertEquals(listOf("A", null, null), List(3) { long.headingAt(it) })
        val short = HeadedRows(3, listOf("A"))
        assertEquals(4, short.count)
        assertEquals(listOf(-1, 0, 1, 2), List(4) { short.entryAt(it) })
    }

    // ---- Gallery: Show filter, tabs and Home texts ---------------------------------------------------------------------

    @Test fun theShowFilterKeepsPicturesVideosOrBoth() {
        assertEquals(listOf(GalleryFilter.ALL, GalleryFilter.PHOTOS, GalleryFilter.VIDEOS), GalleryFilter.values().toList())
        val names = listOf("a.jpg", "b.PNG", "c.mp4", "d.MKV", "e.txt")
        assertEquals(names, names.filter { GalleryFilter.ALL.matches(it) })
        assertEquals(listOf("a.jpg", "b.PNG"), names.filter { GalleryFilter.PHOTOS.matches(it) })
        assertEquals(listOf("c.mp4", "d.MKV"), names.filter { GalleryFilter.VIDEOS.matches(it) })
        assertEquals("Photos and videos", GalleryFilter.ALL.label)
        assertEquals("No photos or videos", GalleryFilter.ALL.emptyText)
        assertEquals("No photos", GalleryFilter.PHOTOS.emptyText)
        assertEquals("No videos", GalleryFilter.VIDEOS.emptyText)
    }

    @Test fun theGalleryHasTwoTabsAndTheHomeScreenThreeTiles() {
        assertEquals(listOf("Photos", "Albums"), GalleryTab.values().map { it.label })
        assertEquals(listOf(Category.GALLERY, Category.AUDIO, Category.APK), HomeCategories.ALL)
        assertEquals(listOf("Gallery", "Music", "Apps"), HomeCategories.ALL.map { HomeCategories.title(it) })
        assertEquals("No photos or videos", HomeCategories.emptyText(Category.GALLERY))
        assertEquals("No music", HomeCategories.emptyText(Category.AUDIO))
        assertEquals("1 song", HomeCategories.countText(Category.AUDIO, 1))
        assertEquals("86 songs", HomeCategories.countText(Category.AUDIO, 86))
        assertEquals("1 item", HomeCategories.countText(Category.GALLERY, 1))
        assertEquals("12 items", HomeCategories.countText(Category.GALLERY, 12))
    }

    @Test fun theHomeScreenHasNoPlaylistsDocumentsOrDownloadsAndTheGalleryHeadingsAreWiredIn() {
        val home = source("fm/HomeScreen.kt")
        assertTrue(home.contains("plainRow(\"Recently deleted\"") && home.contains("plainRow(\"Storage analyzer\", null)"))
        assertFalse(home.contains("plainRow(\"Playlists\""))
        assertFalse(home.contains("Category.DOCUMENTS") || home.contains("Category.DOWNLOADS"))
        val adapter = source("fm/BrowseAdapter.kt")
        assertTrue(adapter.contains("const val VIEW_HEADER = 5") && adapter.contains("fun isHeader(position: Int)"))
        assertTrue(adapter.contains("fun headings(entries: List<Entry>): List<String?>?"))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("override fun headings(entries: List<Entry>): List<String?>?"))
        assertTrue("a day heading runs across the whole row", browse.contains("GridLayoutManager.SpanSizeLookup()") && browse.contains("adapter.isHeader(position)"))
        assertTrue(browse.contains("private fun chooseGalleryFilter()") && browse.contains("MenuAction(\"show\", \"Show\""))
        assertTrue("headings only while sorted by date and not searching", browse.contains("effectiveSort().key != SortKey.DATE") && browse.contains("|| searching ||"))
    }

    // ---- Albums and Music folders ----------------------------------------------------------------------------------------

    private val phone = "/storage/emulated/0/"

    private fun media(path: String, modified: Long = 1L, mime: String = "audio/mpeg", label: String = "Phone", duration: Long = 0L) = StorageItem(
        "phone", path, path.substringBeforeLast('/'), path.substringAfterLast('/'), false, 4_000_000L, modified, mime,
        relativePath = path.removePrefix(phone), sourceLabel = label, durationMs = duration
    )

    @Test fun musicFoldersAreListedAlphabeticallyWithTheirSongCounts() {
        val songs = listOf(
            media(phone + "Music/Rock/a.mp3", 5), media(phone + "Music/Rock/b.mp3", 9), media(phone + "Music/Jazz/c.mp3", 3),
            media(phone + "Download/d.mp3", 7), media(phone + "e.mp3", 1)
        )
        val folders = Albums.folders(songs)
        assertEquals(listOf("Download", "Jazz", "Phone", "Rock"), folders.map { it.name })
        assertEquals(listOf(1, 1, 1, 2), folders.map { it.count })
        assertEquals("the newest song is the folder's cover", "b.mp3", folders.last().cover.name)
        assertEquals(listOf("a.mp3", "b.mp3"), Albums.inFolder(songs, phone.trimEnd('/') + "/Music/Rock").map { it.name })
    }

    @Test fun twoFoldersWithTheSameNameAreToldApartByWhereTheyAre() {
        val songs = listOf(media(phone + "Music/Rock/a.mp3"), media(phone + "Old/Rock/b.mp3"), media(phone + "Music/Jazz/c.mp3"))
        val folders = Albums.folders(songs)
        assertEquals(setOf("Rock"), Albums.duplicateNames(folders))
        val rock = folders.filter { it.name == "Rock" }
        assertEquals(setOf("Music", "Old"), rock.map { Albums.where(it) }.toSet())
        assertEquals("a folder at the top of a storage is in the storage", "Phone", Albums.where(Albums.folders(listOf(media(phone + "Download/d.mp3"))).single()))
    }

    @Test fun theGalleryPutsCameraAndScreenshotsFirstThenTheNewestFolders() {
        val pictures = listOf(
            media(phone + "Pictures/Zebra/z.jpg", 50, "image/jpeg"), media(phone + "Download/d.jpg", 100, "image/jpeg"),
            media(phone + "Pictures/Screenshots/s.png", 10, "image/png"), media(phone + "DCIM/Camera/c.jpg", 1, "image/jpeg"),
            media(phone + "DCIM/Camera/c2.jpg", 2, "image/jpeg")
        )
        val albums = Albums.group(pictures)
        assertEquals(listOf("Camera", "Screenshots", "Download", "Zebra"), albums.map { it.name })
        assertEquals(2, albums.first().count)
    }

    // ---- Music: what a press hands to the player ----------------------------------------------------------------------------

    private fun songFiles(n: Int) = List(n) { File("/music/song%04d.mp3".format(it)) }

    @Test fun aTappedSongStartsTheFolderFromThatSong() {
        val songs = songFiles(5)
        val start = MusicQueue.from(songs, 2)
        assertEquals(songs, start.files)
        assertEquals(2, start.index)
        assertEquals("a tap beyond the end is the last song", 4, MusicQueue.from(songs, 99).index)
        assertEquals("a tap before the start is the first song", 0, MusicQueue.from(songs, -3).index)
        assertEquals(songs, MusicQueue.play(songs).files)
        assertEquals(0, MusicQueue.play(songs).index)
    }

    @Test fun aFolderWithMoreSongsThanThePlayerTakesIsCutAroundTheTappedOne() {
        val songs = songFiles(1000)
        for (tapped in listOf(0, 1, 149, 150, 500, 850, 999)) {
            val start = MusicQueue.from(songs, tapped)
            assertEquals(300, start.files.size)
            assertEquals("the tapped song is the one that starts", songs[tapped], start.files[start.index])
        }
        val small = MusicQueue.from(songs.take(10), 5, max = 4)
        assertEquals(4, small.files.size)
        assertEquals(songs[5], small.files[small.index])
    }

    @Test fun shufflePlaysEverySongOnceInARandomOrderAndLeavesTheListAlone() {
        val songs = songFiles(50)
        val before = songs.toList()
        val first = MusicQueue.shuffle(songs, Random(7))
        assertEquals(before, songs)
        assertEquals(0, first.index)
        assertEquals(songs.toSet(), first.files.toSet())
        assertEquals("every song once", 50, first.files.size)
        assertFalse("a shuffle is not the listed order", first.files == songs)
        assertEquals("the same seed gives the same order", first.files, MusicQueue.shuffle(songs, Random(7)).files)
        assertFalse("another seed gives another order", first.files == MusicQueue.shuffle(songs, Random(8)).files)
    }

    @Test fun shufflingMoreSongsThanThePlayerTakesPicksThatManyWithoutRepeats() {
        val songs = songFiles(1000)
        val start = MusicQueue.shuffle(songs, Random(1))
        assertEquals(300, start.files.size)
        assertEquals(300, start.files.toSet().size)
        assertTrue(songs.containsAll(start.files))
    }

    @Test fun nothingToPlayStartsNothing() {
        assertTrue(MusicQueue.from(emptyList(), 3).files.isEmpty())
        assertTrue(MusicQueue.play(emptyList()).files.isEmpty())
        assertTrue(MusicQueue.shuffle(emptyList()).files.isEmpty())
        assertEquals(0, MusicQueue.from(emptyList(), 3).index)
    }

    @Test fun theMusicScreenHasPlayAndShuffleForAFolderAndShuffleAllAboveTheFolders() {
        // 4.1 moved the two buttons from the top of the screen to the strip above the bottom player (MusicDock).
        val dock = source("fm/MusicDock.kt")
        assertTrue(dock.contains("pill(R.drawable.ic_play, \"Play\"") && dock.contains("pill(R.drawable.ic_shuffle, \"Shuffle\""))
        assertTrue(dock.contains("if (pills == Pills.SHUFFLE_ALL) \"Shuffle all\" else \"Shuffle\""))
        val browse = source("fm/BrowseScreen.kt")
        assertTrue("a tapped song starts the folder from that song", browse.contains("MusicQueue.from(songs, at)"))
        assertTrue("a folder with songs shows both buttons, the list of folders only Shuffle all", browse.contains("MusicDock.Pills.PLAY_AND_SHUFFLE") && browse.contains("MusicDock.Pills.SHUFFLE_ALL"))
        val adapter = source("fm/BrowseAdapter.kt")
        assertTrue("every folder row has its own shuffle", adapter.contains("VIEW_FOLDER") && adapter.contains("fun onShuffle(entry: Entry)"))
    }

    // ---- Songs as they are written ---------------------------------------------------------------------------------------------

    @Test fun aSongIsNamedWithoutItsExtensionAndAgesAreWrittenLikeAPlayerWritesThem() {
        assertEquals("Song", SongText.title("Song.mp3"))
        assertEquals("a.b.c", SongText.title("a.b.c.flac"))
        assertEquals("noextension", SongText.title("noextension"))
        assertEquals("a name that starts with a dot is kept", ".hidden", SongText.title(".hidden"))
        assertEquals("", SongText.length(0))
        assertEquals("", SongText.length(-5))
        assertEquals("0:59", SongText.length(59_999))
        assertEquals("1:05", SongText.length(65_000))
        assertEquals("1:02:05", SongText.length(3_725_000))
    }

    @Test fun theLineUnderASongHasItsLengthAndSizeAndNothingElse() {
        assertEquals("3:45 | " + PathUtil.formatSize(4_404_019), SongText.subtitle(225_000, 4_404_019))
        assertEquals("without a length only the size shows", PathUtil.formatSize(2048), SongText.subtitle(0, 2048))
    }

    // ---- Private vault: copying into and out of it ---------------------------------------------------------------------------

    private val phoneKey = ByteArray(32) { (it + 100).toByte() }
    private fun wrap(master: ByteArray) = VaultCrypto.seal(phoneKey, master)

    private class Vault(val session: VaultSession, val provider: VaultProvider, val master: ByteArray)

    private fun openVault(): Vault {
        val store = VaultStore(File(tmp.root, "vault"), iterations = 1_000)
        val created = store.create(::wrap)
        val session = VaultSession(store, File(tmp.root, "viewer-copies"))
        session.unlock(created.master)
        return Vault(session, VaultProvider(session), created.master)
    }

    private fun assertDenied(block: () -> Unit) {
        try { block(); fail("expected the vault to say it is locked") } catch (e: StorageException) { assertEquals(StorageException.Kind.DENIED, e.kind) }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check()) {
            if (System.nanoTime() > until) fail(what)
            Thread.sleep(10)
        }
    }

    @Test fun lockingWithNothingRunningWipesTheKeyAtOnce() {
        val v = openVault()
        assertTrue(v.session.isUnlocked)
        v.session.lock()
        assertFalse(v.session.isUnlocked)
        assertDenied { v.session.read { _, _ -> 0 } }
    }

    @Test fun aLockWhileACopyRunsLocksTheScreensButKeepsTheKeyUntilTheCopyEnds() {
        val v = openVault()
        val hold = v.session.hold()
        v.session.lock()
        assertFalse("the screens see a locked vault", v.session.isUnlocked)
        assertTrue(v.session.isHeld())
        assertEquals("the copy can still read the list", 0, v.session.read { index, _ -> index.fileCount() })
        hold.close()
        assertFalse(v.session.isHeld())
        assertDenied { v.session.read { _, _ -> 0 } }
    }

    @Test fun closingAHandleTwiceDoesNotLetGoOfAnotherCopysHold() {
        val v = openVault()
        val first = v.session.hold(); val second = v.session.hold()
        first.close(); first.close()
        assertTrue(v.session.isHeld())
        v.session.lock()
        assertEquals(0, v.session.read { index, _ -> index.fileCount() })
        second.close()
        assertFalse(v.session.isHeld())
        assertDenied { v.session.read { _, _ -> 0 } }
    }

    @Test fun deletingTheVaultWipesTheKeyEvenWhileACopyHoldsIt() {
        val v = openVault()
        val hold = v.session.hold()
        v.session.lock(force = true)
        assertDenied { v.session.read { _, _ -> 0 } }
        hold.close()
        assertDenied { v.session.read { _, _ -> 0 } }
    }

    @Test fun unlockingAgainWhileACopyRunsKeepsItsHalfWrittenFile() {
        val v = openVault()
        val part = v.session.store.pendingBlob("running")
        part.parentFile!!.mkdirs(); part.writeText("half")
        val hold = v.session.hold()
        v.session.unlock(v.master)
        assertTrue("a copy that is running is not a leftover of a crash", part.exists())
        hold.close()
        v.session.unlock(v.master)
        assertFalse("with nothing running the leftover is removed", part.exists())
    }

    @Test fun aLockedVaultStillShowsAsAFolderSoItCanBeChosenAsADestination() {
        val v = openVault()
        v.session.lock()
        val root = v.provider.getItem(VaultIndex.ROOT)
        assertNotNull(root)
        assertTrue(root!!.isDirectory)
        assertEquals(VaultProvider.ID, root.storageId)
        assertEquals("Private vault", root.name)
        assertDenied { v.provider.listChildren(VaultIndex.ROOT) }
        assertDenied { v.provider.getItem("anything-inside") }
    }

    @Test fun searchingTheVaultFindsNothingOnceItIsLockedEvenWhileACopyHoldsTheKey() {
        val v = openVault()
        assertEquals(0, v.provider.search(VaultIndex.ROOT, "a", 10, CancelToken()).size)
        val hold = v.session.hold()
        v.session.lock()
        assertDenied { v.provider.search(VaultIndex.ROOT, "a", 10, CancelToken()) }
        hold.close()
    }

    private fun await(tm: TransferManager, id: Long): TransferStatus {
        val latch = CountDownLatch(1)
        var result: TransferStatus? = null
        val listener = object : TransferManager.Listener {
            override fun onTransferChanged(status: TransferStatus) { if (status.id == id && status.isFinished) { result = status; latch.countDown() } }
        }
        tm.addListener(listener)
        tm.snapshot().firstOrNull { it.id == id && it.isFinished }?.let { tm.removeListener(listener); return it }
        assertTrue("the transfer did not finish", latch.await(10, TimeUnit.SECONDS))
        tm.removeListener(listener)
        return result!!
    }

    private class Blocked(val manager: TransferManager, val release: () -> Unit)

    /** A transfer manager that keeps a job queued until [Blocked.release] is called, and holds the vault like the app does. */
    private fun blockedManager(v: Vault): Blocked {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-transfers").apply { isDaemon = true } }
        val gate = CountDownLatch(1)
        executor.execute { gate.await(15, TimeUnit.SECONDS) }
        return Blocked(TransferManager(executor = executor, guard = { p -> if (p.kind == LocationKind.VAULT) v.session.hold() else null }), { gate.countDown() })
    }

    private class Phone(val provider: LocalStorageProvider, val root: File) {
        fun put(name: String, text: String): StorageItem { val f = File(root, name); f.writeText(text); return provider.getItem(f.canonicalPath)!! }
    }

    private fun phoneStorage(): Phone { val root = tmp.newFolder("phone"); return Phone(LocalStorageProvider("phone", "Phone", LocationKind.PHONE, root), root) }

    @Test fun aCopyIntoTheVaultFinishesEvenIfTheVaultIsLockedWhileItWaits() {
        val v = openVault()
        val phone = phoneStorage()
        val item = phone.put("a.txt", "hello vault")
        val blocked = blockedManager(v)
        try {
            val id = blocked.manager.submit(TransferRequest(TransferKind.COPY, phone.provider, listOf(item), v.provider, v.provider.rootId))
            assertTrue("the vault is held from the moment the copy is queued", v.session.isHeld())
            v.session.lock()
            assertFalse(v.session.isUnlocked)
            blocked.release()
            val done = await(blocked.manager, id)
            assertEquals(TransferState.DONE, done.state)
            eventually("the key should be let go when the copy has ended") { !v.session.isHeld() }
            assertDenied { v.session.read { _, _ -> 0 } }
            v.session.unlock(v.master)
            val stored = v.provider.listChildren(v.provider.rootId).single()
            assertEquals("a.txt", stored.name)
            assertEquals("hello vault", v.provider.openRead(stored.itemId).use { String(it.readBytes()) })
        } finally { blocked.manager.shutdown() }
    }

    @Test fun aCopyThatIsCancelledWhileItWaitsLetsGoOfTheKey() {
        val v = openVault()
        val phone = phoneStorage()
        val item = phone.put("a.txt", "x")
        val blocked = blockedManager(v)
        try {
            val id = blocked.manager.submit(TransferRequest(TransferKind.COPY, phone.provider, listOf(item), v.provider, v.provider.rootId))
            assertTrue(v.session.isHeld())
            blocked.manager.cancel(id)
            assertFalse(v.session.isHeld())
            blocked.release()
            assertEquals(TransferState.CANCELLED, await(blocked.manager, id).state)
        } finally { blocked.manager.shutdown() }
    }

    @Test fun aCopyThatCannotRunLetsGoOfTheKeyToo() {
        val v = openVault()
        val phone = phoneStorage()
        val item = phone.put("gone.txt", "x")
        assertTrue(File(phone.root, "gone.txt").delete())
        val manager = TransferManager(guard = { p -> if (p.kind == LocationKind.VAULT) v.session.hold() else null })
        try {
            val id = manager.submit(TransferRequest(TransferKind.COPY, phone.provider, listOf(item), v.provider, v.provider.rootId))
            assertTrue(await(manager, id).isFinished)
            eventually("the key should be let go when the copy has ended") { !v.session.isHeld() }
        } finally { manager.shutdown() }
    }

    @Test fun aGuardThatFailsDoesNotStopTheCopy() {
        val a = phoneStorage()
        val item = a.put("x.txt", "hi")
        val b = LocalStorageProvider("sd", "Card", LocationKind.REMOVABLE, tmp.newFolder("card"))
        val manager = TransferManager(guard = { throw IllegalStateException("no guard today") })
        try {
            val id = manager.submit(TransferRequest(TransferKind.COPY, a.provider, listOf(item), b, b.rootId))
            assertEquals(TransferState.DONE, await(manager, id).state)
        } finally { manager.shutdown() }
    }

    @Test fun theVaultScreensAskForTheFingerprintAgainWhenARetryNeedsTheVault() {
        val browse = source("fm/BrowseScreen.kt")
        assertTrue(browse.contains("private fun vaultLocked(storageId: String): Boolean"))
        assertTrue(browse.contains("host.unlockVault { onClick(entry) }"))
        assertTrue(browse.contains("private fun retryTransfer(id: Long)") && browse.contains("host.unlockVault { services.transfers.retry(id) }"))
        assertTrue(browse.contains("bannerAction.setOnClickListener { retryTransfer(status.id) }"))
        val services = source("fm/AppServices.kt")
        assertTrue(services.contains("if (provider.kind == LocationKind.VAULT) vault.hold() else null"))
        assertTrue("deleting the vault does not wait for a copy", services.contains("vault.lock(force = true)"))
        assertTrue(source("fm/SelectionActions.kt").contains("Move to private vault"))
    }

    // ---- Video settings sheet ------------------------------------------------------------------------------------------------

    @Test fun theVideoSettingsSheetRedrawsOnceWhenTheTrackEventsComeInABurst() {
        val sheet = source("SheetPanel.kt")
        assertTrue("never taller than its limit, whatever the page", sheet.contains("private class CappedScrollView(context: Context, private val maxHeight: () -> Int) : ScrollView(context)"))
        assertTrue(sheet.contains("fun refreshSoon()") && sheet.contains("host.postDelayed(refreshSoonRunnable, 150)"))
        assertTrue("rows that would come out the same are left alone", sheet.contains("signatureOf(page, model) == shownSignature"))
        assertTrue("a page opens at its top and Back returns to where it was", sheet.contains("scrollStack.add(scrollView?.scrollY ?: 0)") && sheet.contains("scrollView?.scrollTo(0, 0)") && sheet.contains("sv.scrollTo(0, back)"))
        assertTrue("the bars are accounted for before the first frame", sheet.contains("ViewCompat.getRootWindowInsets(host)"))
        assertTrue("a pending redraw is dropped with the sheet", sheet.contains("host.removeCallbacks(refreshSoonRunnable)"))
        val video = source("VideoViewerActivity.kt")
        assertTrue(video.contains("override fun onTracksChanged() { sheet.refreshSoon() }"))
    }

    // ---- Plain wording ---------------------------------------------------------------------------------------------------------------

    @Test fun theScreensHaveNoVersionTextAndNoExplanationsThatRepeatTheScreen() {
        val settings = source("fm/SettingsActivity.kt")
        assertFalse(settings.contains("Storage analyzer"))
        assertTrue(settings.contains("choiceRow(\"Set up the private vault\", null)"))
        assertFalse(settings.contains("BuildConfig") || settings.contains("versionName") || settings.contains("\"Version\""))
        val diag = source("fm/DiagReport.kt")
        assertFalse(diag.contains("BuildConfig") || diag.contains("versionName") || diag.contains("VERSION_NAME"))
        assertTrue(source("fm/TrashActivity.kt").contains("\"Items are removed after 30 days.\""))
        assertTrue(source("fm/FileManagerActivity.kt").contains("\"One folder kept in sync on your own phones and available offline on each.\""))
        assertTrue(source("DocumentViewerActivity.kt").contains("\"An Android app package.\"") && source("DocumentViewerActivity.kt").contains("\"A Java archive.\""))
        assertTrue(source("ArchiveViewerActivity.kt").contains("\"Preparing “\$name”…\""))
        assertTrue(source("ImageFacts.kt").contains("\"Location\\nIncluded in this photo\""))
        assertTrue(source("PdfViewerActivity.kt").contains("\"Enter the password to open this PDF.\""))
    }

    // ---- Build setup -------------------------------------------------------------------------------------------------------------------

    @Test fun theReleaseBuildIsSignedWithTheDebugKeyAndCarriesTheBaselineProfile() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 23") && gradle.contains("versionName = \"4.1\""))
        val release = gradle.substringAfter("release {").substringBefore("compileOptions")
        assertTrue("same key as the debug build, so it installs over it and Google sign-in keeps working", release.contains("signingConfig = signingConfigs.getByName(\"debug\")"))
        assertTrue(release.contains("optimization {") && release.contains("enable = false"))
        val profile = File(appDir, "src/main/baseline-prof.txt")
        assertTrue(profile.exists())
        val rules = profile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(rules.contains("HSPLcom/filemanager/app/**;->**(**)**"))
        assertTrue(rules.contains("Lcom/filemanager/app/**;"))
    }
}
