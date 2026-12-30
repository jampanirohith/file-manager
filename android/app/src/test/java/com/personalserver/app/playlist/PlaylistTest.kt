package com.personalserver.app.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class PlaylistTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun touch(dir: File, name: String): File = File(dir, name).also { it.parentFile.mkdirs(); it.writeText("x") }
    private fun e(n: Int) = PlaylistEntry("/m/$n.mp3", "$n.mp3")

    @Test fun onlyAudioAndVideoFilesHaveAKind() {
        assertEquals(MediaKind.AUDIO, PlaylistLogic.kindOf("song.MP3")); assertEquals(MediaKind.AUDIO, PlaylistLogic.kindOf("a.flac"))
        assertEquals(MediaKind.VIDEO, PlaylistLogic.kindOf("clip.mkv")); assertEquals(MediaKind.VIDEO, PlaylistLogic.kindOf("clip.mp4"))
        assertNull(PlaylistLogic.kindOf("notes.txt")); assertNull(PlaylistLogic.kindOf("photo.jpg")); assertNull(PlaylistLogic.kindOf("noextension"))
    }

    @Test fun aFolderPlaysInTheOrderAnAlbumShouldWithTrackTwoBeforeTen() {
        val root = tmp.newFolder("album")
        for (n in listOf("track10.mp3", "track2.mp3", "track1.mp3", "cover.jpg", ".hidden.mp3")) touch(root, n)
        touch(root, "Disc 2/b.mp3"); touch(root, "Disc 1/a.mp3"); touch(root, ".trash/x.mp3")
        val names = PlaylistLogic.scanFolder(root, MediaKind.AUDIO).map { it.relativeTo(root).path }
        assertEquals(listOf("track1.mp3", "track2.mp3", "track10.mp3", "Disc 1/a.mp3", "Disc 2/b.mp3"), names)
    }

    @Test fun subFoldersCanBeLeftOutAndTheCountIsCapped() {
        val root = tmp.newFolder("cap")
        repeat(30) { touch(root, "a$it.mp3") }; touch(root, "sub/z.mp3")
        assertEquals(30, PlaylistLogic.scanFolder(root, MediaKind.AUDIO, recursive = false).size)
        assertEquals(7, PlaylistLogic.scanFolder(root, MediaKind.AUDIO, max = 7).size)
        assertTrue(PlaylistLogic.scanFolder(root, MediaKind.VIDEO).isEmpty())
    }

    @Test fun aMissingOrFileRootGivesNothingAndNeverCrashes() {
        assertTrue(PlaylistLogic.scanFolder(File(tmp.root, "none"), MediaKind.AUDIO).isEmpty())
        assertTrue(PlaylistLogic.scanFolder(touch(tmp.root, "f.mp3"), MediaKind.AUDIO).isEmpty())
    }

    @Test fun aVeryDeepTreeStopsAtTheDepthLimit() {
        var dir = tmp.newFolder("deep")
        repeat(PlaylistLogic.MAX_DEPTH + 3) { dir = File(dir, "d$it"); touch(dir, "s$it.mp3") }
        val found = PlaylistLogic.scanFolder(File(tmp.root, "deep"), MediaKind.AUDIO)
        assertEquals(PlaylistLogic.MAX_DEPTH, found.size)
    }

    @Test fun aSelectionOfFilesAndFoldersBecomesTheFilesOfOneKindWithoutRepeats() {
        val root = tmp.newFolder("sel")
        val a = touch(root, "a.mp3"); val v = touch(root, "v.mp4"); val txt = touch(root, "t.txt"); val dir = File(root, "Mix"); touch(dir, "b.mp3"); touch(dir, "c.mp4")
        assertEquals(listOf(a, File(dir, "b.mp3")), PlaylistLogic.expand(listOf(a, dir, a, txt, v), MediaKind.AUDIO))
        assertEquals(listOf(v, File(dir, "c.mp4")), PlaylistLogic.expand(listOf(v, dir), MediaKind.VIDEO))
        assertEquals(setOf(MediaKind.AUDIO, MediaKind.VIDEO), PlaylistLogic.kindsIn(listOf(dir)))
        assertEquals(setOf(MediaKind.VIDEO), PlaylistLogic.kindsIn(listOf(v, txt)))
        assertTrue(PlaylistLogic.kindsIn(listOf(txt)).isEmpty())
    }

    @Test fun aPlaylistThatFollowsAFolderSeesNewFilesAndOneThatDoesNotKeepsItsList() {
        val root = tmp.newFolder("follow"); touch(root, "a.mp3")
        val follows = Playlist("1", "F", MediaKind.AUDIO, folder = root.path)
        assertEquals(1, PlaylistLogic.resolve(follows).size)
        touch(root, "b.mp3")
        assertEquals(2, PlaylistLogic.resolve(follows).size)
        val fixed = Playlist("2", "X", MediaKind.AUDIO, listOf(e(9)))
        assertEquals(listOf(e(9)), PlaylistLogic.resolve(fixed))
        assertTrue(follows.followsFolder); assertFalse(fixed.followsFolder)
    }

    @Test fun addingSkipsRepeatsAndRespectsTheLimit() {
        assertEquals(listOf(e(1), e(2), e(3)), PlaylistLogic.withAdded(listOf(e(1), e(2)), listOf(e(2), e(3), e(3))))
        assertEquals(2, PlaylistLogic.withAdded(listOf(e(1)), listOf(e(2), e(3)), max = 2).size)
    }

    @Test fun movingAndRemovingIgnoreBadIndexes() {
        val l = listOf(e(1), e(2), e(3))
        assertEquals(listOf(e(2), e(3), e(1)), PlaylistLogic.moved(l, 0, 2))
        assertEquals(l, PlaylistLogic.moved(l, 0, 0)); assertEquals(l, PlaylistLogic.moved(l, -1, 1)); assertEquals(l, PlaylistLogic.moved(l, 0, 3))
        assertEquals(listOf(e(1), e(3)), PlaylistLogic.removed(l, 1))
        assertEquals(l, PlaylistLogic.removed(l, 5)); assertEquals(l, PlaylistLogic.removed(l, -1))
    }

    @Test fun newNamesNeverCollideIgnoringCase() {
        assertEquals("Road trip", PlaylistLogic.uniqueName("  Road trip ", emptyList()))
        assertEquals("Road trip 2", PlaylistLogic.uniqueName("Road trip", listOf("road TRIP")))
        assertEquals("Road trip 3", PlaylistLogic.uniqueName("Road trip", listOf("Road trip", "Road trip 2")))
        assertEquals("Playlist", PlaylistLogic.uniqueName("   ", emptyList()))
    }

    @Test fun shufflingKeepsTheTappedItemFirstAndLosesNothing() {
        val l = (1..20).map { e(it) }
        val s = PlaylistLogic.shuffled(l, Random(1), first = 7)
        assertEquals(l[7], s.first()); assertEquals(l.toSet(), s.toSet()); assertEquals(20, s.size)
        assertEquals(l.toSet(), PlaylistLogic.shuffled(l, Random(2)).toSet())
        assertEquals(listOf(e(1)), PlaylistLogic.shuffled(listOf(e(1))))
        assertTrue(PlaylistLogic.shuffled(emptyList()).isEmpty())
        assertEquals(20, PlaylistLogic.shuffled(l, Random(3), first = 99).size)
    }

    @Test fun listsSurviveARestart() {
        val file = File(tmp.root, "data/playlists.bin")
        val store = PlaylistStore(file)
        assertTrue(store.all().isEmpty())
        store.put(Playlist("a", "Gym ✓", MediaKind.AUDIO, listOf(PlaylistEntry("/m/ü.mp3", "ü.mp3"), PlaylistEntry("content://x/1", "picked.mp3"))))
        store.put(Playlist("b", "Movies", MediaKind.VIDEO, folder = "/storage/emulated/0/Movies", recursive = false))
        val again = PlaylistStore(file)
        assertEquals(listOf("Gym ✓", "Movies"), again.names())
        assertEquals(2, again.get("a")!!.entries.size); assertFalse(again.get("a")!!.entries[1].isLocalPath)
        assertEquals("/storage/emulated/0/Movies", again.get("b")!!.folder); assertFalse(again.get("b")!!.recursive)
        again.put(again.get("a")!!.copy(name = "Run")); again.remove("b")
        assertEquals(listOf("Run"), PlaylistStore(file).names())
    }

    @Test fun aDamagedFileReadsAsFarAsItCanAndNeverCrashes() {
        val file = File(tmp.root, "bad.bin")
        val store = PlaylistStore(file)
        store.put(Playlist("a", "One", MediaKind.AUDIO, listOf(e(1)))); store.put(Playlist("b", "Two", MediaKind.AUDIO, listOf(e(2))))
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size - 6))
        val again = PlaylistStore(file).all()
        assertNotNull(again); assertTrue(again.size <= 2); assertEquals("One", again.first().name)
        file.writeBytes(ByteArray(40) { 7 })
        assertTrue(PlaylistStore(file).all().isEmpty())
        file.writeBytes(ByteArray(0))
        assertTrue(PlaylistStore(file).all().isEmpty())
    }

    @Test fun savingReplacesRatherThanAppendsAndLeavesNoTemporaryFile() {
        val file = File(tmp.root, "p.bin"); val store = PlaylistStore(file)
        repeat(5) { store.put(Playlist("same", "N$it", MediaKind.VIDEO)) }
        assertEquals(1, store.all().size); assertEquals("N4", store.get("same")!!.name)
        assertFalse(File(file.path + ".tmp").exists())
        store.remove("missing")
        assertEquals(1, store.all().size)
    }

    @Test fun playlistsOnlyPlayLocalOrPickedFilesAndTheModuleNeverUsesTheNetwork() {
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/res").exists() }
        val src = File(dir, "src/main/java/com/personalserver/app/playlist/PlaylistPlayer.kt").readText()
        assertFalse(src.contains("http://") || src.contains("HttpURLConnection"))
    }
}
