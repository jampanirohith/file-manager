package com.personalserver.app.playlist

import android.app.Activity
import android.os.Environment
import android.widget.Toast
import com.personalserver.app.R
import com.personalserver.app.ViewerUi
import com.personalserver.app.fm.AppServices
import com.personalserver.app.fm.FmDialogs
import java.io.File
import java.util.UUID

/** The small conversations of playlists: which kind, which playlist, what to call it, which folder. Shared by the file list and the Playlists screen. */
object PlaylistDialogs {

    /** One kind when the selection has one; otherwise a choice between music and video. */
    fun chooseKind(activity: Activity, kinds: Set<MediaKind>, then: (MediaKind) -> Unit) {
        when (kinds.size) {
            0 -> Toast.makeText(activity, "There is no music or video to play here", Toast.LENGTH_SHORT).show()
            1 -> then(kinds.first())
            else -> ViewerUi.showChoiceDialog(
                activity, "Music or video?",
                listOf(ViewerUi.ChoiceOption("Music", R.drawable.ic_music, "Only the audio files"), ViewerUi.ChoiceOption("Videos", R.drawable.ic_video, "Only the video files")), -1
            ) { i -> then(if (i == 0) MediaKind.AUDIO else MediaKind.VIDEO) }
        }
    }

    /** Asks for a name (a suggestion is filled in), then [then] gets a name no other playlist has. */
    fun askName(activity: Activity, suggestion: String, then: (String) -> Unit) {
        val taken = AppServices.get(activity).playlists.names()
        FmDialogs.prompt(activity, "Name the playlist", PlaylistLogic.uniqueName(suggestion, taken), "Playlist name", "Save", selectBaseName = false,
            validate = { if (it.isBlank()) "Give it a name" else null }) { then(PlaylistLogic.uniqueName(it, taken)) }
    }

    /** Adds [files] (already of one [kind]) to a playlist the person chooses, or to a new one. */
    fun addTo(activity: Activity, files: List<File>, kind: MediaKind, suggestedName: String, onDone: (String) -> Unit = {}) {
        val store = AppServices.get(activity).playlists
        val existing = store.all().filter { it.kind == kind && !it.followsFolder }
        val options = ArrayList<ViewerUi.ChoiceOption>()
        options += ViewerUi.ChoiceOption("New playlist…", R.drawable.ic_add)
        existing.forEach { options += ViewerUi.ChoiceOption(it.name, if (kind == MediaKind.AUDIO) R.drawable.ic_music else R.drawable.ic_video, "${it.entries.size} items") }
        ViewerUi.showChoiceDialog(activity, "Add ${files.size} ${if (files.size == 1) "item" else "items"} to", options, -1) { i ->
            val entries = PlaylistLogic.entriesOf(files)
            if (i == 0) askName(activity, suggestedName) { name ->
                store.put(Playlist(UUID.randomUUID().toString(), name, kind, PlaylistLogic.withAdded(emptyList(), entries)))
                onDone("Saved the playlist \"$name\"")
            } else {
                val target = existing[i - 1]
                store.put(target.copy(entries = PlaylistLogic.withAdded(target.entries, entries)))
                onDone("Added to \"${target.name}\"")
            }
        }
    }

    /** A playlist that follows [folder]: whatever music or video is in it (and below it) is what plays. */
    fun followFolder(activity: Activity, folder: File, kind: MediaKind, onDone: (String) -> Unit = {}) {
        val store = AppServices.get(activity).playlists
        askName(activity, folder.name.ifBlank { "Playlist" }) { name ->
            store.put(Playlist(UUID.randomUUID().toString(), name, kind, emptyList(), folder.absolutePath, recursive = true))
            onDone("Saved \"$name\": it follows the folder")
        }
    }

    /**
     * A folder picker that works on paths, for a playlist that follows a folder: shows the folders inside the one it is in, with "Use this
     * folder" on top. It starts in shared storage.
     */
    fun pickFolder(activity: Activity, start: File? = null, onPicked: (File) -> Unit) {
        @Suppress("DEPRECATION") val root = Environment.getExternalStorageDirectory()
        val dir = (start ?: root).takeIf { it.isDirectory } ?: root
        val subs = (try { dir.listFiles() } catch (_: SecurityException) { null } ?: emptyArray<File>())
            .filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy { it.name.lowercase() }
        val options = ArrayList<ViewerUi.ChoiceOption>()
        options += ViewerUi.ChoiceOption("Use this folder", R.drawable.ic_check, dir.absolutePath.removePrefix(root.absolutePath).ifEmpty { "/" })
        val up = dir.parentFile?.takeIf { dir.absolutePath != root.absolutePath && dir.absolutePath.startsWith(root.absolutePath) }
        if (up != null) options += ViewerUi.ChoiceOption("Up", R.drawable.ic_back, up.name.ifBlank { "Storage" })
        subs.forEach { options += ViewerUi.ChoiceOption(it.name, R.drawable.ic_folder) }
        ViewerUi.showChoiceDialog(activity, "Choose a folder", options, -1) { i ->
            when {
                i == 0 -> onPicked(dir)
                up != null && i == 1 -> pickFolder(activity, up, onPicked)
                else -> pickFolder(activity, subs[i - (if (up != null) 2 else 1)], onPicked)
            }
        }
    }
}
