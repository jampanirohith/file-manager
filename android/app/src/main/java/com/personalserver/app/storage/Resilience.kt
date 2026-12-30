package com.personalserver.app.storage

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Waits until the phone has a usable network again. [await] blocks for at most [maxMs] milliseconds and returns true when the network is
 * (or already was) usable, false when the time ran out or [cancel] was triggered. Android supplies the real one (`ConnectivityWait`);
 * tests pass a fake, and [NONE] says "always fine, don't wait" for code that has no network.
 */
fun interface NetworkWait {
    fun await(maxMs: Long, cancel: CancelToken?): Boolean

    companion object { val NONE = NetworkWait { _, _ -> true } }
}

/** How long and how often a broken connection is tried again. Pure data; the clock and the sleep are replaceable so tests run instantly. */
class RetryPolicy(
    /** How long one interruption may last before the transfer gives up (the clock restarts whenever data flows again). */
    val patienceMs: Long = 20L * 60_000L,
    /** Pauses between attempts; the last one repeats. A little random spread is added so several transfers do not retry in step. */
    val delaysMs: LongArray = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000),
    val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    val clock: () -> Long = System::currentTimeMillis,
    val jitter: (Long) -> Long = { (Math.random() * it * 0.25).toLong() }
) {
    fun delay(attempt: Int): Long { val base = delaysMs[(attempt - 1).coerceIn(0, delaysMs.size - 1)]; return base + jitter(base) }

    companion object {
        /** For a file the person is waiting to see (opening a Drive file): a short patience, so a dead connection says so soon. */
        val SHORT = RetryPolicy(patienceMs = 90_000L)
    }
}

/**
 * A stream over a file of a remote place (Google Drive, a paired phone) that survives the connection breaking in the middle.
 *
 * When a read fails (the connection dropped, a time-out, the server closed the stream early), it waits for the network, then asks the
 * provider for the rest of the file with a range request starting exactly where the bytes stopped, so nothing is read twice and a copy
 * of a 2 GB file does not start again from zero. Before it continues it checks that the file is still the same one (same size and
 * revision); if the file changed in the meantime the copy stops with a clear message rather than mixing two versions.
 *
 * What is never retried: the file is gone, access was refused, the destination is full, the person cancelled. If [expectedMd5] is given
 * the finished stream is checked against it when it ends, so a silently damaged copy is reported instead of kept.
 *
 * [onWait] is told when the stream starts waiting (true) and when data flows again (false), for a "Waiting for the connection" notice.
 */
class ResumableInput(
    private val provider: StorageProvider,
    private val item: StorageItem,
    private val cancel: CancelToken,
    private val net: NetworkWait = NetworkWait.NONE,
    private val policy: RetryPolicy = RetryPolicy(),
    startAt: Long = 0L,
    expectedMd5: String? = null,
    private val onWait: (Boolean) -> Unit = {}
) : InputStream() {

    private val size = item.size
    private var position = startAt
    private var current: InputStream? = null
    private var md5: MessageDigest? = if (expectedMd5 != null && startAt == 0L && Regex("[0-9a-fA-F]{32}").matches(expectedMd5)) MessageDigest.getInstance("MD5") else null
    private val wanted = expectedMd5?.lowercase()
    private var failures = 0
    private var interruptedSince = 0L
    private var waiting = false
    private var finished = false

    init { require(size >= 0) { "A stream that can resume needs the size of the file" } }

    /** Bytes handed out so far (including [startAt]). */
    val delivered: Long get() = position

    override fun read(): Int {
        val one = ByteArray(1)
        while (true) { val n = read(one, 0, 1); if (n < 0) return -1; if (n > 0) return one[0].toInt() and 0xFF }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (finished) return -1
        while (true) {
            cancel.check()
            if (position >= size) return finishNow()
            try {
                val input = current ?: open()
                val n = input.read(b, off, len)
                if (n < 0) throw IOException("The connection closed before the whole file arrived ($position of $size bytes)")
                if (n == 0) continue
                md5?.update(b, off, n)
                position += n
                recovered()
                return n
            } catch (e: Exception) {
                if (e is StorageException && e.kind == StorageException.Kind.CANCELLED) throw e
                recover(e)
            }
        }
    }

    private fun finishNow(): Int {
        finished = true
        current?.let { runCatching { it.close() } }; current = null
        val sum = md5
        if (sum != null && wanted != null) {
            val got = sum.digest().joinToString("") { "%02x".format(it) }
            if (got != wanted) throw StorageException(StorageException.Kind.IO, "The copy of \"${item.name}\" does not match the version that was listed (it changed, or was damaged on the way), so it was discarded. Try again.")
        }
        return -1
    }

    private fun open(): InputStream {
        if (position > 0 && failures > 0) verifyUnchanged()
        val s = if (position == 0L) provider.openRead(item.itemId) else provider.openRange(item.itemId, position, size - position)
        current = s
        return s
    }

    /** After an interruption: is it still the file we started with? */
    private fun verifyUnchanged() {
        val now = provider.getItem(item.itemId) ?: throw StorageException(StorageException.Kind.NOT_FOUND, "\"${item.name}\" was removed while it was being copied")
        val changed = (now.size >= 0 && now.size != size) || (item.revision != null && now.revision != null && now.revision != item.revision)
        if (changed) throw StorageException(StorageException.Kind.INVALID, "\"${item.name}\" changed while it was being copied. Copy it again.")
    }

    private fun recovered() {
        if (failures > 0 || waiting) { failures = 0; interruptedSince = 0L; setWaiting(false) }
    }

    private fun setWaiting(w: Boolean) { if (waiting != w) { waiting = w; onWait(w) } }

    /** Decides whether [e] is a broken connection worth waiting out. If so: waits, and returns so the caller reads again. Otherwise throws. */
    private fun recover(e: Exception) {
        current?.let { runCatching { it.close() } }; current = null
        if (!isRetryable(e)) throw if (e is StorageException) e else StorageException(StorageException.Kind.IO, e.message ?: "I/O error", e)
        val now = policy.clock()
        if (interruptedSince == 0L) interruptedSince = now
        if (now - interruptedSince > policy.patienceMs) {
            setWaiting(false)
            throw StorageException(StorageException.Kind.OFFLINE, "The connection was lost for too long. What was copied so far is kept where the app can continue from it; try again when you are back online.", e)
        }
        failures++
        setWaiting(true)
        val pause = policy.delay(failures)
        // Wait for the network itself first; if it is already up, this is only the pause between two attempts.
        val left = (policy.patienceMs - (now - interruptedSince)).coerceAtLeast(0)
        val online = net.await(minOf(left, 60_000L), cancel)
        cancel.check()
        if (online) policy.sleeper(pause) else policy.sleeper(minOf(pause, 1_000L))
    }

    private fun isRetryable(e: Exception): Boolean = when (e) {
        is StorageException -> e.kind == StorageException.Kind.OFFLINE || e.kind == StorageException.Kind.IO
        is IOException -> true
        else -> false
    }

    override fun available(): Int = try { current?.available() ?: 0 } catch (_: IOException) { 0 }

    override fun close() {
        current?.let { runCatching { it.close() } }; current = null
        finished = true
    }
}
