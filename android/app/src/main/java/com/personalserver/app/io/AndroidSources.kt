package com.personalserver.app.io

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException

/**
 * Opens content/file URIs as [RandomAccess]. A seekable descriptor is used directly (nothing is copied or held in
 * memory). Providers that only offer a pipe are spilled to the app cache, bounded by [maxSpillBytes] and cancellable;
 * the spill file is deleted when the source is closed.
 */
object AndroidSources {

    class TooLargeException(message: String) : IOException(message)

    fun open(
        context: Context,
        uri: Uri,
        maxSpillBytes: Long = 1L * 1024 * 1024 * 1024,
        cancelled: () -> Boolean = { false },
        spillTag: String = "src"
    ): RandomAccess {
        val resolver = context.contentResolver
        val afd = try { resolver.openAssetFileDescriptor(uri, "r") } catch (e: java.io.FileNotFoundException) { null }
        if (afd != null) {
            var stream: FileInputStream? = null
            var handedOver = false
            try {
                stream = FileInputStream(afd.fileDescriptor)
                val channel = stream.channel
                val start = afd.startOffset.coerceAtLeast(0)
                val declared = afd.length
                val total = try { channel.size() } catch (_: IOException) { -1L }
                val seekable = total >= 0 && try {
                    // A positional read fails on pipes/sockets; on regular files it succeeds (or returns -1 at EOF).
                    channel.read(ByteBuffer.allocate(1), start); true
                } catch (_: IOException) { false }
                if (seekable) {
                    val size = if (declared >= 0) declared else (total - start).coerceAtLeast(0)
                    handedOver = true
                    return ChannelRandomAccess(channel, start, size) { try { afd.close() } catch (_: IOException) { } }
                }
                // Not seekable: fall through to spilling using the same descriptor.
                handedOver = true
                return spill(context, stream, maxSpillBytes, cancelled, spillTag) { try { afd.close() } catch (_: IOException) { } }
            } catch (e: Exception) {
                try { afd.close() } catch (_: IOException) { }
                if (e is TooLargeException || e is CancellationException) throw e
                // fall back to a plain stream below
            } finally {
                // Every path that does not hand the stream on closes it, so a failed probe never leaves a channel to the garbage collector.
                if (!handedOver) try { stream?.close() } catch (_: IOException) { }
            }
        }
        val input = resolver.openInputStream(uri) ?: throw IOException("The file could not be opened.")
        return spill(context, input, maxSpillBytes, cancelled, spillTag) { }
    }

    /**
     * A seekable source, or null when the provider only offers a pipe. Never copies anything: for cheap questions (what is in
     * this ZIP's directory?) where a pipe is better answered by streaming than by staging a copy.
     */
    fun openSeekable(context: Context, uri: Uri): RandomAccess? {
        val afd = try { context.contentResolver.openAssetFileDescriptor(uri, "r") } catch (_: Exception) { null } ?: return null
        var stream: FileInputStream? = null
        try {
            stream = FileInputStream(afd.fileDescriptor)
            val channel = stream.channel
            val start = afd.startOffset.coerceAtLeast(0)
            val declared = afd.length
            val total = try { channel.size() } catch (_: IOException) { -1L }
            val seekable = total >= 0 && try { channel.read(ByteBuffer.allocate(1), start); true } catch (_: IOException) { false }
            if (seekable) {
                val size = if (declared >= 0) declared else (total - start).coerceAtLeast(0)
                return ChannelRandomAccess(channel, start, size) { try { afd.close() } catch (_: IOException) { } }
            }
        } catch (_: Exception) {
        }
        try { stream?.close() } catch (_: IOException) { }
        try { afd.close() } catch (_: IOException) { }
        return null
    }

    private fun spill(
        context: Context,
        input: java.io.InputStream,
        maxBytes: Long,
        cancelled: () -> Boolean,
        tag: String,
        afterClose: () -> Unit
    ): RandomAccess {
        val dir = File(context.cacheDir, "uv_spill").apply { mkdirs() }
        val file = File.createTempFile("uv_${tag}_", ".bin", dir)
        var ok = false
        try {
            input.use { src ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        if (cancelled()) throw CancellationException("cancelled")
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw TooLargeException("This file is larger than ${maxBytes / (1024 * 1024)} MB and its provider doesn't allow random access.")
                        out.write(buf, 0, n)
                    }
                }
            }
            ok = true
        } finally {
            if (!ok) { file.delete(); afterClose() }
        }
        val raf = java.io.RandomAccessFile(file, "r")
        return ChannelRandomAccess(raf.channel, 0, file.length()) { file.delete(); afterClose() }
    }

    /** Removes spill files left by a previous process (called on app start). */
    fun cleanupSpills(context: Context) {
        val dir = File(context.cacheDir, "uv_spill")
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 60_000) it.delete() }
    }
}
