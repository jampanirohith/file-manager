package com.personalserver.app.fm

import com.personalserver.app.storage.SpaceCache
import com.personalserver.app.storage.StorageInfo
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Reads the size and free space of every storage the way a phone needs it done:
 *  - all storages at the same time, so a slow SD card never holds up the phone's own storage;
 *  - each answer is reported the moment it arrives, so a card is drawn as soon as its own number is known;
 *  - a storage that does not answer within [timeoutMs] is given up on for now (and its last known size is used), instead of leaving the
 *    screen on "…" for as long as a failing SD card or a stuck system call takes;
 *  - one read per storage at a time: a read that is still stuck is not started a second time, so threads do not pile up;
 *  - a reading that is recent enough (see [freshMs]) is reused instead of asking the system again on every resume.
 * No Android types are used here; the actual read is the [read] function given in.
 */
class SpaceReader(
    private val cache: SpaceCache,
    private val pool: ExecutorService,
    private val read: (VolumeInfo) -> StorageInfo?,
    private val timeoutMs: Long = 4_000,
    private val freshMs: Long = 15_000
) {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val listeners = CopyOnWriteArrayList<(Result) -> Unit>()

    /** Told (on the reading thread) whenever a storage has been read, including a read that finished after [refresh] had already given up on it. */
    fun addListener(l: (Result) -> Unit) { listeners += l }
    fun removeListener(l: (Result) -> Unit) { listeners -= l }

    /** What happened to one storage: [info] is the size to show (fresh, or the last known one), [current] says whether it was just read. */
    class Result(val id: String, val info: StorageInfo?, val current: Boolean)

    /**
     * Reads [volumes] and calls [onEach] once for each, from this thread, as soon as that storage has an answer. Blocks for at most
     * [timeoutMs]. Call it from a background thread.
     */
    fun refresh(volumes: List<VolumeInfo>, force: Boolean = false, onEach: (Result) -> Unit) {
        val completion = ExecutorCompletionService<Result>(pool)
        var waiting = 0
        val unanswered = LinkedHashMap<String, VolumeInfo>()
        cache.retain(volumes.map { it.id }.toSet())
        for (v in volumes) {
            if (!force && cache.isFresh(v.id, freshMs)) { onEach(Result(v.id, cache.get(v.id), true)); continue }
            if (!inFlight.add(v.id)) { onEach(Result(v.id, cache.get(v.id), false)); continue }
            unanswered[v.id] = v
            try {
                completion.submit(Callable {
                    try {
                        val info = try { read(v) } catch (_: Exception) { null }
                        if (info != null && info.total > 0) cache.put(v.id, info)
                        val current = info != null && info.total > 0
                        val result = Result(v.id, info?.takeIf { it.total > 0 } ?: cache.get(v.id), current)
                        for (l in listeners) try { l(result) } catch (_: Exception) { }
                        result
                    } finally { inFlight.remove(v.id) }
                })
                waiting++
            } catch (e: java.util.concurrent.RejectedExecutionException) { inFlight.remove(v.id); unanswered.remove(v.id); onEach(Result(v.id, cache.get(v.id), false)) }
        }
        val end = System.currentTimeMillis() + timeoutMs
        while (waiting > 0) {
            val left = end - System.currentTimeMillis()
            val done = (if (left > 0) completion.poll(left, TimeUnit.MILLISECONDS) else completion.poll()) ?: break
            waiting--
            val r = try { done.get() } catch (_: Exception) { null } ?: continue
            unanswered.remove(r.id)
            onEach(r)
        }
        // Whoever did not answer in time keeps its last known size, marked as not current. The read goes on in the background and the
        // cache has the answer for the next refresh.
        for (id in unanswered.keys) onEach(Result(id, cache.get(id), false))
    }

    /** The size to show for [id] without reading anything: the last one seen. */
    fun known(id: String): StorageInfo? = cache.get(id)

    fun snapshot(): Map<String, StorageInfo> = cache.snapshot()
}
