package com.example.universalviewer.archive

import com.example.universalviewer.ArchivePolicy
import com.example.universalviewer.archive.ArchiveException.Kind
import java.io.OutputStream

/**
 * The extraction loop shared by every archive format, free of Android types so its safety rules are unit tested.
 *
 * Rules enforced here, whatever the format and whatever the archive claims:
 *  - an entry whose path is unsafe (traversal `..`, absolute, drive letter, NUL, empty) is skipped and counted, never created;
 *  - only selected entries are read; folders are created on demand under the destination and nothing is ever created outside it
 *    (the [Sink] only ever receives relative path parts that already passed [ArchivePolicy.safeRelativePath]);
 *  - a name that already exists is never overwritten: the [Sink] picks a unique name;
 *  - the [ArchivePolicy.Guard] counts entries and the bytes actually written (not the declared sizes) and aborts past the limits,
 *    including the expansion-ratio check;
 *  - symbolic links are written as ordinary files holding the link text; no link is ever created, nothing is followed;
 *  - nested archives are written like any other file, never opened;
 *  - cancellation is checked between chunks, and a file that did not complete is discarded, so no half-written file is left behind.
 */
class ArchiveExtractor(
    private val backend: ArchiveBackend,
    private val guard: ArchivePolicy.Guard,
    private val sink: Sink,
    /** True when the backend can ask for passwords itself (7z): an entry that needs one is then handled by the backend, not skipped here. */
    private val passwordsSupported: Boolean
) {
    interface Sink {
        /** Makes sure the folder chain [parts] exists under the destination (creating what is missing) and returns nothing else. */
        fun directory(parts: List<String>)

        /** Creates a new file in folder [parent] (already created). It must pick a name that does not exist yet and never overwrite. */
        fun createFile(parent: List<String>, wantedName: String): Target
    }

    interface Target {
        val name: String
        val stream: OutputStream
        /** Removes the file (used when it did not complete). */
        fun discard()
    }

    class Result(val files: Int, val bytes: Long, val skippedUnsafe: Int, val skippedEncrypted: Int, val cancelled: Boolean)

    fun interface Progress { fun update(files: Int, bytes: Long, currentName: String) }

    fun run(selection: Set<String>?, cancelled: () -> Boolean, progress: Progress? = null): Result {
        var files = 0
        var bytes = 0L
        var unsafe = 0
        var encrypted = 0
        val buffer = ByteArray(64 * 1024)
        val madeDirs = HashSet<String>()

        fun ensure(parts: List<String>) {
            if (parts.isEmpty()) return
            val key = parts.joinToString("/")
            if (madeDirs.add(key)) sink.directory(parts)
        }

        for (entry in backend.entries) {
            if (cancelled()) break
            val path = ArchivePolicy.safeRelativePath(entry.name)
            if (path == null) { unsafe++; continue }
            if (!included(path, selection)) continue
            guard.startEntry(if (entry.isDirectory) -1L else entry.size)
            val parts = path.split('/')
            if (entry.isDirectory) { ensure(parts); continue }
            if (entry.encrypted && !passwordsSupported) { encrypted++; continue }
            ensure(parts.dropLast(1))
            val target = sink.createFile(parts.dropLast(1), parts.last())
            var complete = false
            try {
                target.stream.use { out ->
                    // The stream refuses to deliver more than the guard still allows, whatever the headers claim.
                    backend.openEntry(entry, guard.remainingForEntry() + 1, cancelled).use { input ->
                        while (true) {
                            if (cancelled()) break
                            val n = input.read(buffer)
                            if (n < 0) { complete = true; break }
                            guard.addBytes(n.toLong())
                            out.write(buffer, 0, n)
                            bytes += n
                            progress?.update(files, bytes, target.name)
                        }
                    }
                }
            } catch (e: ArchiveException) {
                // An entry whose password is missing is skipped like an encrypted ZIP entry; anything else ends the run.
                if (e.kind == Kind.PASSWORD_REQUIRED) encrypted++ else throw e
            } finally {
                if (!complete) runCatching { target.discard() } // never leave a half-written file behind
            }
            if (complete) files++
        }
        return Result(files, bytes, unsafe, encrypted, cancelled())
    }

    companion object {
        /** A selected folder (ends with "/") includes everything below it; a selected file includes only itself. No selection = everything. */
        fun included(path: String, selection: Set<String>?): Boolean {
            if (selection == null) return true
            return selection.any { s ->
                if (s.endsWith("/")) path == s.trimEnd('/') || path.startsWith(s) else path == s
            }
        }
    }
}
