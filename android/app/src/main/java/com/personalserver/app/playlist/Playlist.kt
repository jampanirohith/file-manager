package com.personalserver.app.playlist

import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType
import com.personalserver.app.NaturalSort
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** What a playlist plays: music or videos. A playlist is one or the other, so the right player opens. */
enum class MediaKind(val label: String) { AUDIO("Audio"), VIDEO("Video") }

/**
 * One item of a playlist. [uri] is the absolute path of a file on this phone (starts with "/") or a content address
 * (`content://...`) of a file the person picked with Android's file picker.
 */
data class PlaylistEntry(val uri: String, val name: String) {
    val isLocalPath: Boolean get() = uri.startsWith("/")
}

/**
 * A saved playlist. When [folder] is set the playlist follows that folder: its items are whatever audio or video files are in it now (and
 * in the folders below it when [recursive]), read again each time it plays, so new files appear without editing anything. Otherwise
 * [entries] is the list.
 */
data class Playlist(
    val id: String,
    val name: String,
    val kind: MediaKind,
    val entries: List<PlaylistEntry> = emptyList(),
    val folder: String? = null,
    val recursive: Boolean = true
) {
    val followsFolder: Boolean get() = folder != null
}

/** Rules for building playlists. Plain `java.io`, so it is unit tested. */
object PlaylistLogic {
    const val MAX_ITEMS = 1000
    const val MAX_DEPTH = 8

    fun kindOf(fileName: String): MediaKind? = when (FileClassifier.byName(fileName)) {
        FileType.AUDIO -> MediaKind.AUDIO
        FileType.VIDEO -> MediaKind.VIDEO
        else -> null
    }

    /**
     * The files of [kind] in [dir], in the order a person expects an album to play: the files of a folder in natural order (track2 before
     * track10), then the folders below it, each the same way. Hidden files and folders are left out. At most [max] files.
     */
    fun scanFolder(dir: File, kind: MediaKind, recursive: Boolean = true, max: Int = MAX_ITEMS): List<File> {
        val out = ArrayList<File>()
        walk(dir, kind, recursive, max, 0, out)
        return out
    }

    private fun walk(dir: File, kind: MediaKind, recursive: Boolean, max: Int, depth: Int, out: MutableList<File>) {
        if (out.size >= max || depth > MAX_DEPTH) return
        val children = try { dir.listFiles() } catch (_: SecurityException) { null } ?: return
        val sorted = children.filter { !it.name.startsWith(".") }.sortedWith { a, b -> NaturalSort.compare(a.name, b.name) }
        for (f in sorted) {
            if (out.size >= max) return
            if (f.isFile && kindOf(f.name) == kind) out += f
        }
        if (!recursive) return
        for (f in sorted) {
            if (out.size >= max) return
            if (f.isDirectory) walk(f, kind, recursive, max, depth + 1, out)
        }
    }

    /** The files a selection stands for: each file of [kind] as it is, each folder as the files of [kind] inside it. */
    fun expand(selection: List<File>, kind: MediaKind, recursive: Boolean = true, max: Int = MAX_ITEMS): List<File> {
        val out = LinkedHashSet<File>()
        for (item in selection) {
            if (out.size >= max) break
            if (item.isDirectory) out.addAll(scanFolder(item, kind, recursive, max - out.size))
            else if (kindOf(item.name) == kind) out += item
        }
        return out.toList()
    }

    /** Which kinds a selection has something of. A folder counts when it holds at least one such file. */
    fun kindsIn(selection: List<File>, recursive: Boolean = true): Set<MediaKind> {
        val found = LinkedHashSet<MediaKind>()
        for (item in selection) {
            if (item.isDirectory) {
                for (kind in MediaKind.values()) if (scanFolder(item, kind, recursive, 1).isNotEmpty()) found += kind
            } else kindOf(item.name)?.let { found += it }
        }
        return found
    }

    fun entriesOf(files: List<File>): List<PlaylistEntry> = files.map { PlaylistEntry(it.absolutePath, it.name) }

    /** The entries that play now: for a playlist that follows a folder, what is in it now; otherwise its own list. */
    fun resolve(playlist: Playlist): List<PlaylistEntry> {
        val folder = playlist.folder ?: return playlist.entries
        return entriesOf(scanFolder(File(folder), playlist.kind, playlist.recursive))
    }

    /** [list] with [entry] added, unless it is already in it. */
    fun withAdded(list: List<PlaylistEntry>, add: List<PlaylistEntry>, max: Int = MAX_ITEMS): List<PlaylistEntry> {
        val seen = list.map { it.uri }.toHashSet()
        val out = ArrayList(list)
        for (e in add) if (out.size < max && seen.add(e.uri)) out += e
        return out
    }

    fun moved(list: List<PlaylistEntry>, from: Int, to: Int): List<PlaylistEntry> {
        if (from !in list.indices || to !in list.indices || from == to) return list
        val out = ArrayList(list)
        out.add(to, out.removeAt(from))
        return out
    }

    fun removed(list: List<PlaylistEntry>, index: Int): List<PlaylistEntry> =
        if (index in list.indices) list.filterIndexed { i, _ -> i != index } else list

    /** A name for a new playlist that no existing one has: "Road trip", then "Road trip 2" ... Case does not matter. */
    fun uniqueName(base: String, taken: Collection<String>): String {
        val clean = base.trim().ifEmpty { "Playlist" }
        val lower = taken.map { it.lowercase() }.toHashSet()
        if (clean.lowercase() !in lower) return clean
        var n = 2
        while ("$clean $n".lowercase() in lower) n++
        return "$clean $n"
    }

    /** [list] in a random order, with [first] (when given and present) kept as the first item so playback starts where the person tapped. */
    fun shuffled(list: List<PlaylistEntry>, random: java.util.Random = java.util.Random(), first: Int = -1): List<PlaylistEntry> {
        if (list.size < 2) return list
        val pinned = list.getOrNull(first)
        val rest = list.filterIndexed { i, _ -> i != first }.toMutableList()
        java.util.Collections.shuffle(rest, random)
        return if (pinned != null) listOf(pinned) + rest else rest
    }
}

/** The playlists on this phone, in one file next to the app's data. Thread safe; written whole and replaced, so a crash never leaves half a file. */
class PlaylistStore(private val file: File) {
    private var cache: MutableList<Playlist>? = null

    @Synchronized fun all(): List<Playlist> = load().toList()
    @Synchronized fun get(id: String): Playlist? = load().firstOrNull { it.id == id }
    @Synchronized fun names(): List<String> = load().map { it.name }

    /** Adds [playlist], or replaces the one with the same id. */
    @Synchronized fun put(playlist: Playlist) {
        val list = load()
        val at = list.indexOfFirst { it.id == playlist.id }
        if (at >= 0) list[at] = playlist else list += playlist
        save(list)
    }

    @Synchronized fun remove(id: String) { val list = load(); if (list.removeAll { it.id == id }) save(list) }

    @Synchronized private fun load(): MutableList<Playlist> {
        cache?.let { return it }
        val list = ArrayList<Playlist>()
        try {
            if (file.isFile) DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readInt() != MAGIC) return@use
                val count = input.readInt()
                repeat(count.coerceIn(0, 10_000)) {
                    val id = input.readUTF(); val name = input.readUTF()
                    val kind = MediaKind.values().getOrElse(input.readByte().toInt()) { MediaKind.AUDIO }
                    val folder = input.readUTF().ifEmpty { null }
                    val recursive = input.readBoolean()
                    val n = input.readInt().coerceIn(0, 50_000)
                    val entries = ArrayList<PlaylistEntry>(n)
                    repeat(n) { entries += PlaylistEntry(input.readUTF(), input.readUTF()) }
                    list += Playlist(id, name, kind, entries, folder, recursive)
                }
            }
        } catch (_: IOException) { /* a damaged file reads as far as it can; what was read is kept */ }
        cache = list
        return list
    }

    private fun save(list: List<Playlist>) {
        cache = list.toMutableList()
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC); out.writeInt(list.size)
                for (p in list) {
                    out.writeUTF(p.id); out.writeUTF(p.name); out.writeByte(p.kind.ordinal)
                    out.writeUTF(p.folder.orEmpty()); out.writeBoolean(p.recursive)
                    out.writeInt(p.entries.size)
                    for (e in p.entries) { out.writeUTF(e.uri); out.writeUTF(e.name) }
                }
            }
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        } catch (_: IOException) { /* storage full or gone: the in-memory list still works for now */ }
    }

    private companion object { const val MAGIC = 0x55504C31 }
}
