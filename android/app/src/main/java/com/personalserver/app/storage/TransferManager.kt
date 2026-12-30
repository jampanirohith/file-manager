package com.personalserver.app.storage

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** OFFLINE_SAVE keeps a copy of a remote file or folder on this phone ([TransferRequest.offline]); OFFLINE_REMOVE deletes that copy again. */
enum class TransferKind { COPY, MOVE, DELETE, OFFLINE_SAVE, OFFLINE_REMOVE }
enum class TransferState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

/** What a job should do, kept so that a failed job can be retried with exactly the same input. */
class TransferRequest(
    val kind: TransferKind,
    val source: StorageProvider,
    val items: List<StorageItem>,
    val destination: StorageProvider? = null,
    val destinationParentId: String? = null,
    val policy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    /** The store that receives the copies (OFFLINE_SAVE) or loses them (OFFLINE_REMOVE). */
    val offline: OfflineStore? = null
)

/** A read-only snapshot of one job, safe to hand to the UI thread. */
data class TransferStatus(
    val id: Long,
    val kind: TransferKind,
    val state: TransferState,
    val itemCount: Int,
    val itemsDone: Int,
    val totalBytes: Long,
    val doneBytes: Long,
    val currentName: String,
    val message: String?,
    val failedItems: List<String>,
    /** True while the job is paused because the connection broke: it continues by itself when the network is back. */
    val waiting: Boolean = false
) {
    val fraction: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else if (itemCount > 0) itemsDone.toFloat() / itemCount else 0f
    val isFinished: Boolean get() = state == TransferState.DONE || state == TransferState.FAILED || state == TransferState.CANCELLED
}

/** The shortest time between two progress reports of a running copy (see [TransferManager]). */
private const val PROGRESS_INTERVAL_MS = 200L

/**
 * Runs copy / move / delete jobs one after another on a background thread and tells listeners about every change.
 * Listeners are called on the thread given as [notify] (the main thread in the app, direct in tests).
 */
class TransferManager(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-transfers").apply { isDaemon = true } },
    /** Waits for the network when a copy from Drive or another phone loses its connection (see [ResumableInput]). */
    private val net: NetworkWait = NetworkWait.NONE,
    private val retry: RetryPolicy = RetryPolicy(),
    /**
     * Asked once for every location a job reads from or writes to, when the job is queued. What it returns is closed when the job is over
     * (finished, failed or cancelled). The private vault uses it to keep its key until then.
     */
    private val guard: (StorageProvider) -> AutoCloseable? = { null },
    private val notify: (() -> Unit) -> Unit = { it() }
) {
    interface Listener { fun onTransferChanged(status: TransferStatus) }

    private class Job(val id: Long, val request: TransferRequest, private val holds: List<AutoCloseable> = emptyList()) {
        val cancel = CancelToken()
        /** Lets go of what [guard] returned; safe to call more than once. */
        fun releaseHolds() { holds.forEach { try { it.close() } catch (_: Exception) { } } }
        @Volatile var state = TransferState.QUEUED
        @Volatile var itemsDone = 0
        @Volatile var totalBytes = 0L
        @Volatile var doneBytes = 0L
        @Volatile var current = ""
        @Volatile var message: String? = null
        @Volatile var waiting = false
        /** When progress was last reported, and whether it said "waiting for the connection" (see [publishProgress]). Only the transfer thread touches these. */
        var reportedAt = 0L
        var reportedWaiting = false
        val failed = CopyOnWriteArrayList<String>()
        fun status() = TransferStatus(id, request.kind, state, request.items.size, itemsDone, totalBytes, doneBytes, current, message, failed.toList(), waiting)
    }

    private val ids = AtomicLong(0)
    private val jobs = CopyOnWriteArrayList<Job>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    fun snapshot(): List<TransferStatus> = jobs.map { it.status() }

    /** Queues a job and returns its id. */
    fun submit(request: TransferRequest): Long {
        val holds = listOfNotNull(request.source, request.destination).distinctBy { it.id }.mapNotNull { try { guard(it) } catch (_: Exception) { null } }
        val job = Job(ids.incrementAndGet(), request, holds)
        jobs += job
        publish(job)
        executor.execute { run(job) }
        return job.id
    }

    fun cancel(id: Long) {
        val job = jobs.firstOrNull { it.id == id } ?: return
        job.cancel.cancel()
        if (job.state == TransferState.QUEUED) { job.state = TransferState.CANCELLED; job.releaseHolds(); publish(job) }
    }

    /** Queues a new job with the same input as a failed or cancelled one. */
    fun retry(id: Long): Long? {
        val job = jobs.firstOrNull { it.id == id } ?: return null
        if (!job.status().isFinished || job.state == TransferState.DONE) return null
        return submit(job.request)
    }

    /** Removes finished jobs from the list. */
    fun clearFinished() { jobs.removeAll { it.status().isFinished } }

    fun shutdown() { executor.shutdownNow() }

    private fun publish(job: Job) {
        val s = job.status()
        notify { listeners.forEach { it.onTransferChanged(s) } }
    }

    /**
     * Progress of a file being copied, at most [PROGRESS_INTERVAL_MS] apart. A copy reports after every 256 KB it moves, which on a fast
     * card or on this phone's own storage is hundreds of times a second; every report is a message to the main thread (the banner is
     * redrawn) and an update of the notification, enough to make the whole app stutter while files are copied. The latest numbers are
     * always the ones read when a report does go out, and a change of state, the end of an item and the end of the job are never held back.
     */
    private fun publishProgress(job: Job) {
        val now = System.nanoTime()
        if (job.waiting == job.reportedWaiting && now - job.reportedAt < PROGRESS_INTERVAL_MS * 1_000_000L) return
        job.reportedAt = now
        job.reportedWaiting = job.waiting
        publish(job)
    }

    private fun run(job: Job) {
        try { runJob(job) } finally { job.releaseHolds() }
    }

    private fun runJob(job: Job) {
        if (job.state == TransferState.CANCELLED) return
        job.state = TransferState.RUNNING
        publish(job)
        val req = job.request
        try {
            var sizes: List<Long> = emptyList()
            var plans: List<OfflineStore.Plan> = emptyList()
            val store = req.offline
            if (req.kind == TransferKind.OFFLINE_SAVE) {
                // Listing everything first gives an honest total (and keeps the folder listings for browsing without a connection).
                val st = requireNotNull(store)
                plans = req.items.map { st.plan(req.source, it, job.cancel) }
                sizes = plans.map { it.bytes }
                job.totalBytes = sizes.sum()
                if (job.totalBytes > st.freeBytes()) throw StorageException(StorageException.Kind.NO_SPACE, "Not enough free space on this phone for ${com.personalserver.app.storage.PathUtil.formatSize(job.totalBytes)}")
            } else if (req.kind == TransferKind.COPY || req.kind == TransferKind.MOVE) {
                val dst = requireNotNull(req.destination); requireNotNull(req.destinationParentId)
                sizes = req.items.map { FileOps.sizeOf(req.source, it, job.cancel) }
                job.totalBytes = sizes.sum()
                dst.info()?.let { space ->
                    if (req.kind == TransferKind.COPY || req.source.id != dst.id) {
                        if (job.totalBytes > space.free && space.free >= 0) throw StorageException(StorageException.Kind.NO_SPACE, "Not enough free space")
                    }
                }
            }
            var base = 0L
            for ((index, item) in req.items.withIndex()) {
                job.cancel.check()
                job.current = item.name
                try {
                    val tick: (OpProgress) -> Unit = { p -> job.doneBytes = base + p.doneBytes; job.current = p.currentName; job.waiting = p.waiting; publishProgress(job) }
                    when (req.kind) {
                        TransferKind.COPY -> FileOps.copy(req.source, item, req.destination!!, req.destinationParentId!!, req.policy, job.cancel, net, retry, tick)
                        TransferKind.MOVE -> FileOps.move(req.source, item, req.destination!!, req.destinationParentId!!, req.policy, job.cancel, net, retry, tick)
                        TransferKind.DELETE -> FileOps.delete(req.source, item)
                        TransferKind.OFFLINE_SAVE -> { requireNotNull(store).download(req.source, plans[index], job.cancel, net, retry, tick); store.addMark(item) }
                        TransferKind.OFFLINE_REMOVE -> requireNotNull(store).forget(req.source.id, item)
                    }
                    if (sizes.isNotEmpty()) { base += sizes[index]; job.doneBytes = base }
                    job.itemsDone++
                } catch (e: StorageException) {
                    if (e.kind == StorageException.Kind.CANCELLED) throw e
                    // One bad item doesn't stop the others; it is reported at the end.
                    job.failed += item.name
                    job.message = e.message
                    if (sizes.isNotEmpty()) { base += sizes[index]; job.doneBytes = base }
                }
                publish(job)
            }
            job.state = if (job.failed.isEmpty()) TransferState.DONE else TransferState.FAILED
        } catch (e: StorageException) {
            job.state = if (e.kind == StorageException.Kind.CANCELLED) TransferState.CANCELLED else TransferState.FAILED
            job.message = e.message
        } catch (e: Throwable) {
            job.state = TransferState.FAILED
            job.message = e.message ?: "Something went wrong"
        }
        job.current = ""
        job.waiting = false
        publish(job)
    }
}

/** The one-line wording of a transfer for the banner and the notification. Pure; unit tested. */
object TransferText {
    private fun noun(count: Int) = if (count == 1) "1 item" else "$count items"

    private fun base(kind: TransferKind) = when (kind) {
        TransferKind.COPY -> "copy"; TransferKind.MOVE -> "move"; TransferKind.DELETE -> "delete"
        TransferKind.OFFLINE_SAVE -> "save offline"; TransferKind.OFFLINE_REMOVE -> "remove offline copy of"
    }
    private fun ing(kind: TransferKind) = when (kind) {
        TransferKind.COPY -> "Copying"; TransferKind.MOVE -> "Moving"; TransferKind.DELETE -> "Deleting"
        TransferKind.OFFLINE_SAVE -> "Saving"; TransferKind.OFFLINE_REMOVE -> "Removing the offline copy of"
    }
    private fun done(kind: TransferKind) = when (kind) {
        TransferKind.COPY -> "copied"; TransferKind.MOVE -> "moved"; TransferKind.DELETE -> "deleted"
        TransferKind.OFFLINE_SAVE -> "saved offline"; TransferKind.OFFLINE_REMOVE -> "removed from offline"
    }

    private fun offline(s: TransferStatus, what: String): String {
        val save = s.kind == TransferKind.OFFLINE_SAVE
        return when (s.state) {
            TransferState.QUEUED -> "Waiting to ${base(s.kind)} ${noun(s.itemCount)}"
            TransferState.RUNNING -> when {
                s.waiting -> "Waiting for the connection to continue saving $what…"
                !save -> "Removing the offline copy of $what…"
                s.totalBytes > 0 -> "Saving $what offline… ${(s.fraction * 100).toInt()}%"
                else -> "Getting ready to save $what offline…"
            }
            TransferState.DONE -> if (save) "Saved ${noun(s.itemCount)} offline" else "Removed the offline copy of ${noun(s.itemCount)}"
            TransferState.CANCELLED -> "Cancelled"
            TransferState.FAILED -> (if (save) "Couldn't save ${noun(s.failedItems.size.coerceAtLeast(1))} offline" else "Couldn't remove the offline copy") + (s.message?.let { ": $it" } ?: "")
        }
    }

    fun describe(s: TransferStatus): String {
        val what = if (s.itemCount == 1 && s.currentName.isNotEmpty()) "\"${s.currentName}\"" else noun(s.itemCount)
        if (s.kind == TransferKind.OFFLINE_SAVE || s.kind == TransferKind.OFFLINE_REMOVE) return offline(s, what)
        return when (s.state) {
            TransferState.QUEUED -> "Waiting to ${base(s.kind)} ${noun(s.itemCount)}"
            TransferState.RUNNING -> if (s.waiting) "Waiting for the connection to continue ${base(s.kind)} $what… ${(s.fraction * 100).toInt()}%"
                else if (s.totalBytes > 0) "${ing(s.kind)} $what… ${(s.fraction * 100).toInt()}%" else "${ing(s.kind)} $what…"
            TransferState.DONE -> "${done(s.kind).replaceFirstChar { it.uppercase() }} ${noun(s.itemCount)}"
            TransferState.CANCELLED -> "Cancelled"
            TransferState.FAILED -> {
                val failed = s.failedItems.size.coerceAtLeast(1)
                val head = if (failed >= s.itemCount) "Couldn't ${base(s.kind)} ${noun(failed)}" else "$failed of ${s.itemCount} items couldn't be ${done(s.kind)}"
                head + (s.message?.let { ": $it" } ?: "")
            }
        }
    }
}
