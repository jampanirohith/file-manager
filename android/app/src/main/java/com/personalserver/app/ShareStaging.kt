package com.personalserver.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * The first half of "Save to Personal Server" in Android's share sheet: the shared files are copied into a private folder
 * (`cache/share-in/<batch>/`), because the right to read them ends when the sharing screen closes. The second half is the normal
 * Browse screen in move mode, where the person picks the storage and the folder; the move empties the batch folder.
 *
 * Plain [File]s and streams only, so the rules run in JVM unit tests.
 */
object ShareStaging {

    const val DIR = "share-in"
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** One thing to copy: the name it should get and a way to read it. */
    class Source(val name: String, val open: () -> InputStream?)

    class Staged(val batch: File, val copied: Int, val failed: Int, val firstError: String?, val cancelled: Boolean)

    private val batchName = Regex("[A-Za-z0-9-]{8,80}")

    /** Copies every source into a fresh batch folder under [root]; a file that cannot be read is counted, not fatal. */
    fun stage(root: File, sources: List<Source>, now: Long = System.currentTimeMillis(), cancelled: () -> Boolean = { false }): Staged {
        val batch = File(root, "$now-${UUID.randomUUID().toString().take(8)}")
        if (!batch.mkdirs() && !batch.isDirectory) throw IOException("Cannot create a folder for the shared files")
        var copied = 0
        var failed = 0
        var firstError: String? = null
        for (source in sources) {
            if (cancelled()) { batch.deleteRecursively(); return Staged(batch, copied, failed, firstError, true) }
            val name = ShareNaming.uniqueName(ShareNaming.sanitizeFileName(source.name, 120)) { File(batch, it).exists() }
            val part = File(batch, ".part-${UUID.randomUUID()}")
            try {
                val input = source.open() ?: throw IOException("The sending app did not give the file")
                input.use { i -> part.outputStream().use { o -> i.copyTo(o, 128 * 1024) } }
                if (!part.renameTo(File(batch, name))) throw IOException("Cannot move the copy into place")
                copied++
            } catch (e: Exception) {
                failed++
                if (firstError == null) firstError = e.message ?: e.javaClass.simpleName
            } finally {
                if (part.exists()) part.delete()
            }
        }
        if (copied == 0) batch.deleteRecursively()
        return Staged(batch, copied, failed, firstError, false)
    }

    /** The file name for shared text: the subject when there is one, else the first words, else "Shared text". Always ends in .txt. */
    fun textFileName(subject: String?, text: String): String {
        val source = subject?.takeIf { it.isNotBlank() } ?: text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val words = source.trim().take(60)
        val base = ShareNaming.sanitizeFileName(words, 60).takeUnless { words.isBlank() } ?: "Shared text"
        return if (base.endsWith(".txt", ignoreCase = true)) base else "$base.txt"
    }

    /** [name] gets [extension] when it has none (a picture shared by an app that sends no file name). */
    fun withExtension(name: String, extension: String?): String {
        val ext = extension?.trim('.')?.takeIf { it.isNotEmpty() && it.length <= 10 } ?: return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && name.length - dot - 1 in 1..10) name else "$name.$ext"
    }

    /** A batch folder named by the Intent, or null unless it is a plain name of a folder that exists under [root] (nothing else is ever moved). */
    fun resolve(root: File, name: String?): File? {
        if (name == null || !batchName.matches(name)) return null
        val dir = File(root, name)
        return dir.takeIf { it.isDirectory && it.canonicalFile.parentFile == root.canonicalFile }
    }

    /** Removes batches that nobody finished saving. Returns how many were removed. */
    fun cleanup(root: File, now: Long = System.currentTimeMillis(), maxAgeMs: Long = MAX_AGE_MS): Int {
        val cutoff = now - maxAgeMs
        var removed = 0
        root.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoff && (if (f.isDirectory) f.deleteRecursively() else f.delete())) removed++
        }
        return removed
    }
}
