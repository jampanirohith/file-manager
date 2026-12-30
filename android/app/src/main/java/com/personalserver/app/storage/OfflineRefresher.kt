package com.personalserver.app.storage

/**
 * Keeps the offline copies ("Save offline") in step with their sources: when a saved file changed on the other phone or in Google Drive,
 * the new version is fetched, new files in a saved folder are added and what was removed from it is forgotten, with no tap from the person.
 * It does the same work as "Update offline copy" (the store lists the source and fetches only what is missing or out of date), quietly:
 * there is no progress notification, and a source that cannot be reached right now is simply left for later.
 *
 * One run at a time. A request that arrives during a run is remembered and served when it finishes; requests for the same storage close
 * together are merged by [minGapMs]. Plain Kotlin, so it is unit tested without Android.
 */
class OfflineRefresher(
    private val store: OfflineStore,
    /** The place with this id, or null when it is gone. */
    private val providerFor: (storageId: String) -> StorageProvider?,
    /** True when the place can be read now (a device that is connected, Drive with a network). Checked before each place. */
    private val reachable: (StorageProvider) -> Boolean,
    private val network: NetworkWait = NetworkWait.NONE,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called once for every place whose copies changed (a file fetched or a listing that changed), on the thread of the run. */
    private val onUpdated: (storageId: String) -> Unit = {}
) {
    class Result(val checked: Int, val fetched: Int, val failed: Int, val stoppedForSpace: Boolean = false)

    private val lock = Any()
    private var running = false
    private val queued = LinkedHashSet<String>()
    private var queuedAll = false
    private val lastRun = HashMap<String, Long>()

    /**
     * Refreshes the copies of [storageId] (every place when null), unless that place was refreshed less than [minGapMs] ago. Blocking; the
     * caller supplies the thread. Returns null when nothing was done because a run is going (it is queued and served after that run).
     */
    fun refresh(storageId: String? = null, minGapMs: Long = 30_000L, cancel: CancelToken = CancelToken()): Result? {
        synchronized(lock) {
            if (running) { if (storageId == null) queuedAll = true else queued += storageId; return null }
            running = true
        }
        var total = Result(0, 0, 0)
        try {
            var target: String? = storageId
            var all = storageId == null
            var gap = minGapMs
            while (true) {
                total = merge(total, runOnce(if (all) null else target, gap, cancel))
                synchronized(lock) {
                    if (cancel.cancelled || (!queuedAll && queued.isEmpty())) { running = false; return total }
                    // Serve what arrived meanwhile.
                    all = queuedAll; target = queued.firstOrNull()
                    if (!all) queued.remove(target!!)
                    queuedAll = false
                    if (all) queued.clear()
                    gap = minGapMs
                }
            }
        } finally { synchronized(lock) { running = false } }
    }

    private fun merge(a: Result, b: Result) = Result(a.checked + b.checked, a.fetched + b.fetched, a.failed + b.failed, a.stoppedForSpace || b.stoppedForSpace)

    private fun runOnce(storageId: String?, minGapMs: Long, cancel: CancelToken): Result {
        var checked = 0; var fetched = 0; var failed = 0; var noSpace = false
        val marks = store.marks().filter { storageId == null || it.storageId == storageId }
        val done = HashSet<String>()
        for (mark in marks) {
            if (cancel.cancelled || noSpace) break
            val provider = providerFor(mark.storageId) ?: continue
            val now = clock()
            val stamp = synchronized(lock) { lastRun[mark.storageId + "\u0000" + mark.itemId] ?: 0L }
            if (minGapMs > 0 && now - stamp < minGapMs && stamp != 0L) continue
            if (!reachable(provider)) continue
            try {
                val item = provider.getItem(mark.itemId) ?: continue         // gone from the source: the copy stays until the person removes it
                checked++
                val plan = store.plan(provider, item, cancel)
                synchronized(lock) { lastRun[mark.storageId + "\u0000" + mark.itemId] = clock() }
                if (plan.files.isEmpty()) continue
                if (plan.bytes > store.freeBytes()) { noSpace = true; failed++; continue }
                store.download(provider, plan, cancel, network, RetryPolicy(patienceMs = 60_000L)) { }
                fetched += plan.files.size
                done += mark.storageId
            } catch (e: StorageException) {
                when (e.kind) {
                    StorageException.Kind.CANCELLED -> break
                    StorageException.Kind.NO_SPACE -> { noSpace = true; failed++ }
                    // The device went away or the network dropped: the rest of this place waits for the next time.
                    StorageException.Kind.OFFLINE -> failed++
                    else -> failed++
                }
            } catch (_: Exception) { failed++ }
        }
        done.forEach { try { onUpdated(it) } catch (_: Exception) { } }
        return Result(checked, fetched, failed, noSpace)
    }
}
