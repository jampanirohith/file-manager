package com.personalserver.app.pdf

import android.content.Context
import android.net.Uri
import com.personalserver.app.ChannelPdfSource
import com.personalserver.app.TempFileManager
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Android side of unlocking a password-protected PDF: finds a seekable way to read [uri], runs [PdfDecryptor] on it and leaves an
 * unprotected copy in the app's private cache (the `uv_` prefix means the cache sweeper removes it if the viewer never gets to).
 */
object PdfUnlock {

    sealed class Result {
        class Unlocked(val file: File, val openedWithOwnerPassword: Boolean) : Result()
        object WrongPassword : Result()
        /** The file is not protected after all (it opens without a password). */
        object NotProtected : Result()
        class Failed(val reason: String) : Result()
    }

    /** The largest file that is copied into the cache first because its provider cannot be read at random. */
    private const val MAX_COPY = 512L * 1024 * 1024

    /** Blocking. [password] is used once and not kept. */
    fun unlock(context: Context, uri: Uri, displayName: String, password: String, cancelled: () -> Boolean = { false }): Result {
        val target = File(context.cacheDir, "uv_unlocked_${System.nanoTime()}.pdf")
        var copy: File? = null
        try {
            val outcome = withSource(context, uri, displayName, cancelled, { copy = it }) { source ->
                PdfDecryptor.decrypt(source, password, target, cancelled)
            }
            return when (outcome) {
                is PdfDecryptor.Outcome.Done -> Result.Unlocked(target, outcome.openedWithOwnerPassword)
                PdfDecryptor.Outcome.NotEncrypted -> Result.NotProtected
                PdfDecryptor.Outcome.WrongPassword -> Result.WrongPassword
                PdfDecryptor.Outcome.Cancelled -> Result.Failed("Cancelled")
                is PdfDecryptor.Outcome.Unsupported -> Result.Failed(outcome.reason)
                is PdfDecryptor.Outcome.Failed -> Result.Failed("The file couldn't be unlocked (${outcome.reason})")
            }
        } catch (e: IOException) {
            return Result.Failed(e.message ?: "The file could not be read.")
        } catch (e: SecurityException) {
            return Result.Failed("Access to this file was withdrawn.")
        } catch (e: OutOfMemoryError) {
            return Result.Failed("Not enough memory to unlock this PDF.")
        } finally {
            runCatching { copy?.delete() }
            if (!target.exists() || target.length() == 0L) runCatching { target.delete() }
        }
    }

    /** Runs [block] on a seekable source for [uri]: its own descriptor when it has one, otherwise a bounded copy (reported through [onCopy]). */
    private fun <T> withSource(
        context: Context,
        uri: Uri,
        displayName: String,
        cancelled: () -> Boolean,
        onCopy: (File) -> Unit,
        block: (com.personalserver.app.PdfByteSource) -> T
    ): T {
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    channel.position(0) // throws on a pipe; the copy below takes over
                    return block(ChannelPdfSource(channel))
                }
            }
        } catch (e: IOException) {
            // not seekable: copy below
        }
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("The file could not be opened.")
        val copy = input.use { TempFileManager.copyInputStreamToCache(context, it, displayName, MAX_COPY + 1, cancelled) }
        onCopy(copy)
        if (copy.length() > MAX_COPY) throw IOException("This PDF is too large to unlock from this source.")
        return RandomAccessFile(copy, "r").use { raf -> block(ChannelPdfSource(raf.channel)) }
    }
}
