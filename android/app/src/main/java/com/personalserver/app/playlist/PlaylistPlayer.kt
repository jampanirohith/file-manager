package com.personalserver.app.playlist

import android.app.Activity
import android.net.Uri
import com.personalserver.app.FileType
import com.personalserver.app.Redact
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.ViewerRouter
import java.io.File

/** Starts a playlist in the music or video player. Both players already step through a list of files; this hands them one. */
object PlaylistPlayer {

    /** What turning entries into addresses found. */
    class Resolved(val uris: List<Uri>, val missing: Int)

    /** Worker thread. Local files that are gone are skipped (counted in [Resolved.missing]); picked files keep their address. */
    fun resolve(activity: Activity, entries: List<PlaylistEntry>): Resolved {
        val uris = ArrayList<Uri>(entries.size)
        var missing = 0
        for (e in entries) {
            if (e.isLocalPath) {
                val f = File(e.uri)
                if (f.isFile) uris += ViewerOpenCoordinator.uriFor(activity, f) else missing++
            } else uris += Uri.parse(e.uri)
        }
        return Resolved(uris, missing)
    }

    /**
     * Plays [playlist] from [start] (an index into what it holds now). With [shuffle] the order is mixed first and [start] stays first.
     * [onMessage] gets a short sentence when there is nothing to play or some files are gone.
     */
    fun play(activity: Activity, playlist: Playlist, start: Int = 0, shuffle: Boolean = false, onMessage: (String) -> Unit) {
        Thread({
            try {
                var entries = PlaylistLogic.resolve(playlist)
                if (entries.isEmpty()) { activity.runOnUiThread { onMessage(if (playlist.followsFolder) "There are no ${playlist.kind.label.lowercase()} files in that folder" else "This playlist is empty") }; return@Thread }
                if (shuffle) entries = PlaylistLogic.shuffled(entries, first = if (start in entries.indices) start else -1)
                val at = if (shuffle) 0 else start.coerceIn(0, entries.size - 1)
                val resolved = resolve(activity, entries)
                if (resolved.uris.isEmpty()) { activity.runOnUiThread { onMessage("None of the files in this playlist can be found any more") }; return@Thread }
                // A missing file before the start moves the start up by one each, so the same file is still first.
                val gone = entries.take(at).count { it.isLocalPath && !File(it.uri).isFile }
                val type = if (playlist.kind == MediaKind.VIDEO) FileType.VIDEO else FileType.AUDIO
                val intent = ViewerRouter.forwardCollectionIntent(activity, resolved.uris, (at - gone).coerceIn(0, resolved.uris.size - 1), type)
                    .putExtra(EXTRA_PLAYLIST_NAME, playlist.name)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    try { activity.startActivity(intent) } catch (e: Exception) { android.util.Log.e("PersonalServerPlaylist", "Couldn't start the player: ${Redact.error(e)}"); onMessage("Couldn't start the player") }
                    if (resolved.missing > 0) onMessage("${resolved.missing} ${if (resolved.missing == 1) "file is" else "files are"} no longer there and will be skipped")
                }
            } catch (e: Exception) {
                android.util.Log.e("PersonalServerPlaylist", "Playlist failed: ${Redact.error(e)}")
                activity.runOnUiThread { onMessage("Couldn't start this playlist") }
            }
        }, "uv-playlist").start()
    }

    const val EXTRA_PLAYLIST_NAME = "com.personalserver.app.extra.PLAYLIST_NAME"
}
