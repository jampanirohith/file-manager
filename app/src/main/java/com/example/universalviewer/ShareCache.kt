package com.example.universalviewer

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Copies of local `file://` documents that other apps may read through our FileProvider (Share, Open with another app).
 *
 * The earlier implementation named the copy after the source file and reused it whenever the *size* matched, so two different
 * documents called `report.pdf` of the same length shared the wrong bytes. Here a copy lives in `shared/<id>/<name>` where `<id>`
 * is derived from the source's absolute path, length and modification time: any change to the source selects a different
 * folder, and an existing copy is only reused when it is complete. Copies are written to a `.part` file and renamed into place,
 * so another app can never read half a file. Folders that were not used for a day are removed by [cleanup].
 *
 * The file-level functions take plain [File]s so the rules run in JVM unit tests.
 */
object ShareCache {

    const val DIR = "shared"
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** Stable identity of one version of a source file. */
    fun identity(absolutePath: String, length: Long, lastModified: Long): String =
        Redact.fingerprint("$absolutePath|$length|$lastModified", bytes = 8)

    /** Blocking. Returns the complete cached copy of [source] under [root], creating it when needed. Throws [IOException] on failure. */
    fun ensureCopy(root: File, source: File, nowMs: Long = System.currentTimeMillis()): File {
        if (!source.isFile) throw IOException("Source is not a readable file")
        val length = source.length()
        val modified = source.lastModified()
        val dir = File(root, identity(source.absolutePath, length, modified))
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create cache folder")
        val target = File(dir, ShareNaming.sanitizeFileName(source.name, 120))
        if (target.isFile && target.length() == length) {
            target.setLastModified(nowMs) // "last used", for cleanup
            return target
        }
        val part = File(dir, ".part-${UUID.randomUUID()}")
        try {
            source.inputStream().use { input -> part.outputStream().use { output -> input.copyTo(output, 128 * 1024) } }
            if (part.length() != length || source.length() != length || source.lastModified() != modified) {
                throw IOException("The file changed while it was being prepared")
            }
            if (target.exists() && !target.delete()) throw IOException("Cannot replace an incomplete copy")
            if (!part.renameTo(target)) throw IOException("Cannot move the copy into place")
            target.setLastModified(nowMs)
        } finally {
            if (part.exists()) part.delete()
        }
        return target
    }

    /** Removes copies that have not been used for [maxAgeMs], plus flat files left behind by older versions. Returns how many entries were removed. */
    fun cleanup(root: File, nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = MAX_AGE_MS): Int {
        val cutoff = nowMs - maxAgeMs
        var removed = 0
        root.listFiles()?.forEach { entry ->
            if (!entry.isDirectory) {
                if (entry.lastModified() < cutoff && entry.delete()) removed++
                return@forEach
            }
            val files = entry.listFiles().orEmpty()
            val lastUsed = files.maxOfOrNull { it.lastModified() } ?: entry.lastModified()
            if (lastUsed < cutoff) {
                files.forEach { it.delete() }
                if (entry.delete()) removed++
            }
        }
        return removed
    }

    // ---- Android wrappers ----------------------------------------------------------------------------------

    fun root(context: Context): File = File(context.cacheDir, DIR)

    /** Blocking (copies the file). Call from a background thread. */
    fun uriForLocalFile(context: Context, source: File): Uri {
        val copy = ensureCopy(root(context).apply { mkdirs() }, source)
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
    }

    fun cleanup(context: Context): Int = cleanup(root(context))
}
