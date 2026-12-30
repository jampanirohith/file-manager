package com.personalserver.app.fm

import android.app.Activity
import com.personalserver.app.CollectionPolicy
import com.personalserver.app.FileType
import com.personalserver.app.Redact
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.ViewerRouter
import com.personalserver.app.playlist.PlaylistPlayer
import java.io.File
import java.util.Collections
import java.util.Random

/**
 * Which songs a press in Music hands to the player, and which one plays first. Pure; unit tested.
 *
 * The player takes at most [CollectionPolicy.MAX_ITEMS] songs in one hand-off. A folder with more is cut around the song that was tapped,
 * and a shuffle of a very large folder is a random selection of that many.
 */
object MusicQueue {
    /** The songs in the order they will play, and the position of the one that starts. */
    class Start(val files: List<File>, val index: Int)

    private val NOTHING = Start(emptyList(), 0)

    /** A tapped song: the folder's songs in their listed order, from the tapped one (cut around it when there are too many). */
    fun from(songs: List<File>, tapped: Int, max: Int = CollectionPolicy.MAX_ITEMS): Start {
        if (songs.isEmpty()) return NOTHING
        val at = tapped.coerceIn(0, songs.size - 1)
        val (from, to) = CollectionPolicy.window(songs.size, at, max)
        return Start(songs.subList(from, to).toList(), at - from)
    }

    /** A recording this long (a podcast, an audiobook, a mix) is the only kind that picks up where it was left. */
    const val LONG_AUDIO_MS = 10 * 60 * 1000L

    /**
     * Where a tapped song starts. A song starts from its beginning, like in any music player; a long recording that was left in the middle
     * ([savedMs] at least 5 s in and not within the last 10 s) carries on from there.
     */
    fun resumeAt(savedMs: Long, durationMs: Long): Long =
        if (durationMs >= LONG_AUDIO_MS && savedMs >= 5_000L && savedMs <= durationMs - 10_000L) savedMs else 0L

    /** Play: the songs in their listed order, from the first. */
    fun play(songs: List<File>, max: Int = CollectionPolicy.MAX_ITEMS): Start = from(songs, 0, max)

    /** Shuffle: every song once, in a random order (a random selection of [max] songs when there are more). */
    fun shuffle(songs: List<File>, random: Random = Random(), max: Int = CollectionPolicy.MAX_ITEMS): Start {
        if (songs.isEmpty()) return NOTHING
        val mixed = ArrayList(songs)
        Collections.shuffle(mixed, random)
        return Start(if (mixed.size > max) mixed.subList(0, max).toList() else mixed, 0)
    }

    /**
     * Opens the music player on [start]. Worker thread for the file checks; [name] (the folder) is what the player shows when a song has no artist.
     * Files that are gone are skipped; [onMessage] gets a short sentence when nothing can be played.
     */
    fun open(activity: Activity, start: Start, name: String?, onMessage: (String) -> Unit) {
        if (start.files.isEmpty()) { onMessage("There are no songs here"); return }
        Thread({
            try {
                val first = start.files.getOrNull(start.index)
                val present = start.files.filter { it.isFile }
                if (present.isEmpty()) { activity.runOnUiThread { onMessage("Those songs can't be found any more") }; return@Thread }
                val at = first?.let { present.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                val uris = present.map { ViewerOpenCoordinator.uriFor(activity, it) }
                val intent = ViewerRouter.forwardCollectionIntent(activity, uris, at, FileType.AUDIO)
                if (name != null) intent.putExtra(PlaylistPlayer.EXTRA_PLAYLIST_NAME, name)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    try { activity.startActivity(intent) } catch (e: Exception) { android.util.Log.e("PersonalServerMusic", "Couldn't start the player: ${Redact.error(e)}"); onMessage("Couldn't start the player") }
                }
            } catch (e: Exception) {
                android.util.Log.e("PersonalServerMusic", "Music failed: ${Redact.error(e)}")
                activity.runOnUiThread { onMessage("Couldn't start the music") }
            }
        }, "uv-music").start()
    }
}
