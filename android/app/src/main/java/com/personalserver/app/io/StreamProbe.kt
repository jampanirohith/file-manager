package com.personalserver.app.io

import com.personalserver.app.storage.StorageException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Reads the first bytes of a file that lives on another device or in Drive before a player is started for it. A player that is handed
 * an address that never answers shows a black screen; this turns that case into a sentence ("didn't answer", the other device's own
 * reason) before any player opens. Pure Java so it is unit tested without Android.
 */
object StreamProbe {
    const val TIMEOUT_MS = 15_000L

    /**
     * Opens the file with [open], reads up to a few kilobytes and returns null when something came back, or a message fit to show when
     * nothing did: the other side's own error text, "did not answer in time", or "sent nothing".
     */
    fun check(label: String, timeoutMs: Long = TIMEOUT_MS, open: () -> InputStream): String? {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-stream-probe").apply { isDaemon = true } }
        try {
            val read = worker.submit<Int> { open().use { it.read(ByteArray(4096)) } }
            val n = read.get(timeoutMs, TimeUnit.MILLISECONDS)
            return if (n > 0) null else "$label sent nothing for this file"
        } catch (e: TimeoutException) {
            return "$label didn't answer in time. Check that both devices are on the same Wi-Fi and Personal Server is open on the other one."
        } catch (e: ExecutionException) {
            val cause = e.cause
            return (cause as? StorageException)?.message?.takeIf { it.isNotBlank() } ?: "Couldn't read this file from $label"
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return "Stopped"
        } finally { worker.shutdownNow() }
    }
}
