package com.filemanager.app.storage

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class TransferKind { COPY, MOVE, DELETE }
enum class TransferState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

/** What a job should do, kept so that a failed job can be retried with exactly the same input. */
class TransferRequest(
    val kind: TransferKind,
    val source: StorageProvider,
    val items: List<StorageItem>,
    val destination: StorageProvider? = null,
    val destinationParentId: String? = null,
    val policy: ConflictPolicy = ConflictPolicy.KEEP_BOTH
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
    val failedItems: List<String>
) {
    val fraction: Float get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else if (itemCount > 0) itemsDone.toFloat() / itemCount else 0f
    val isFinished: Boolean get() = state == TransferState.DONE || state == TransferState.FAILED || state == TransferState.CANCELLED
}

/**
 * Runs copy / move / delete jobs one after another on a background thread and tells listeners about every change.
 * Listeners are called on the thread given as [notify] (the main thread in the app, direct in tests).
 */
class TransferManager(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "uv-transfers").apply { isDaemon = true } },
    private val notify: (() -> Unit) -> Unit = { it() }
) {
    interface Listener { fun onTransferChanged(status: TransferStatus) }

    private class Job(val id: Long, val request: TransferRequest) {
        val cancel = CancelToken()
        @Volatile var state = TransferState.QUEUED
        @Volatile var itemsDone = 0
        @Volatile var totalBytes = 0L
        @Volatile var doneBytes = 0L
        @Volatile var current = ""
        @Volatile var message: String? = null
        val failed = CopyOnWriteArrayList<String>()
        fun status() = TransferStatus(id, request.kind, state, request.items.size, itemsDone, totalBytes, doneBytes, current, message, failed.toList())
    }

    private val ids = AtomicLong(0)
    private val jobs = CopyOnWriteArrayList<Job>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    fun snapshot(): List<TransferStatus> = jobs.map { it.status() }

    /** Queues a job and returns its id. */
    fun submit(request: TransferRequest): Long {
        val job = Job(ids.incrementAndGet(), request)
        jobs += job
        publish(job)
        executor.execute { run(job) }
        return job.id
    }

    fun cancel(id: Long) {
        val job = jobs.firstOrNull { it.id == id } ?: return
        job.cancel.cancel()
        if (job.state == TransferState.QUEUED) { job.state = TransferState.CANCELLED; publish(job) }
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

    private fun run(job: Job) {
        if (job.state == TransferState.CANCELLED) return
        job.state = TransferState.RUNNING
        publish(job)
        val req = job.request
        try {
            var sizes: List<Long> = emptyList()
            if (req.kind != TransferKind.DELETE) {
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
                    val tick: (OpProgress) -> Unit = { p -> job.doneBytes = base + p.doneBytes; job.current = p.currentName; publish(job) }
                    when (req.kind) {
                        TransferKind.COPY -> FileOps.copy(req.source, item, req.destination!!, req.destinationParentId!!, req.policy, job.cancel, tick)
                        TransferKind.MOVE -> FileOps.move(req.source, item, req.destination!!, req.destinationParentId!!, req.policy, job.cancel, tick)
                        TransferKind.DELETE -> FileOps.delete(req.source, item)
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
        publish(job)
    }
}

/** The one-line wording of a transfer for the banner and the notification. Pure; unit tested. */
object TransferText {
    private fun noun(count: Int) = if (count == 1) "1 item" else "$count items"

    private fun base(kind: TransferKind) = when (kind) { TransferKind.COPY -> "copy"; TransferKind.MOVE -> "move"; TransferKind.DELETE -> "delete" }
    private fun ing(kind: TransferKind) = when (kind) { TransferKind.COPY -> "Copying"; TransferKind.MOVE -> "Moving"; TransferKind.DELETE -> "Deleting" }
    private fun done(kind: TransferKind) = when (kind) { TransferKind.COPY -> "copied"; TransferKind.MOVE -> "moved"; TransferKind.DELETE -> "deleted" }

    fun describe(s: TransferStatus): String {
        val what = if (s.itemCount == 1 && s.currentName.isNotEmpty()) "\"${s.currentName}\"" else noun(s.itemCount)
        return when (s.state) {
            TransferState.QUEUED -> "Waiting to ${base(s.kind)} ${noun(s.itemCount)}"
            TransferState.RUNNING -> if (s.totalBytes > 0) "${ing(s.kind)} $what… ${(s.fraction * 100).toInt()}%" else "${ing(s.kind)} $what…"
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
