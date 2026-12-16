package com.example.universalviewer

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

object TempFileManager {
    private const val PREFIX = "uv_"

    fun cleanup(context: Context) {
        val cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(6)
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith(PREFIX) && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    fun copyUriToCache(context: Context, uri: Uri, suggestedName: String): File {
        val safeName = sanitizeName(suggestedName).ifBlank { "file" }
        val file = File(context.cacheDir, "${PREFIX}${System.currentTimeMillis()}_$safeName")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> copyLimited(input, output, Long.MAX_VALUE) }
            } ?: throw IllegalStateException("Unable to read source file")
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    /** [cancelled] is checked between chunks: closing the viewer stops a long copy from a pipe-only provider instead of letting it finish unseen. */
    fun copyInputStreamToCache(context: Context, input: InputStream, suggestedName: String, maxBytes: Long = Long.MAX_VALUE, cancelled: () -> Boolean = { false }): File {
        val safeName = sanitizeName(suggestedName).ifBlank { "file" }
        val file = File(context.cacheDir, "${PREFIX}${System.currentTimeMillis()}_$safeName")
        try {
            file.outputStream().use { output -> copyLimited(input, output, maxBytes, cancelled) }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun writeDocument(input: InputStream, output: OutputStream, maxBytes: Long = Long.MAX_VALUE): Long {
        return copyLimited(input, output, maxBytes)
    }

    private fun copyLimited(input: InputStream, output: OutputStream, maxBytes: Long, cancelled: () -> Boolean = { false }): Long {
        // Larger chunks greatly reduce per-read overhead for multi-hundred-megabyte provider streams.
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        while (true) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Copy cancelled")
            val remaining = maxBytes - total
            if (remaining <= 0) break
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            output.write(buffer, 0, read)
            total += read
        }
        return total
    }

    private fun sanitizeName(name: String): String {
        return name
            .replace('\\', '_')
            .replace('/', '_')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .take(160)
    }
}
