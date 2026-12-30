package com.personalserver.app.vault

/** How soon the vault locks itself after the person leaves Personal Server (it also locks the moment they leave the vault itself). */
enum class LockAfter(val label: String, val ms: Long) {
    NOW("As soon as I leave Personal Server", 0L),
    ONE_MINUTE("After 1 minute", 60_000L),
    FIVE_MINUTES("After 5 minutes", 5 * 60_000L);

    companion object {
        const val KEY = "fm.vault_lock_after"
        fun parse(stored: String?): LockAfter = values().firstOrNull { it.name == stored } ?: NOW
    }
}

/**
 * Locks the vault when none of this app's screens has been in front for long enough. Screens are counted together, so going from the file
 * list to a viewer (or back) is not "leaving". A short grace period covers the moment a screen is recreated (rotation, a theme change),
 * when the count dips to zero for an instant. Pure logic: the clock and the timer are passed in, so it is unit tested.
 */
class VaultAutoLock(
    private val lock: () -> Unit,
    private val delayMs: () -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Runs [action] after [ms]; returns something that cancels it. */
    private val schedule: (ms: Long, action: () -> Unit) -> () -> Unit = { _, _ -> {} }
) {
    private var started = 0
    private var leftAt = -1L
    private var cancelTimer: (() -> Unit)? = null

    fun screenStarted() {
        cancelTimer?.invoke(); cancelTimer = null
        // The timer may not have run (the process was frozen in the background): the clock decides.
        if (started == 0 && leftAt >= 0 && clock() - leftAt >= effectiveDelay()) lock()
        started++
        leftAt = -1L
    }

    fun screenStopped() {
        started = (started - 1).coerceAtLeast(0)
        if (started > 0) return
        leftAt = clock()
        val wait = effectiveDelay()
        cancelTimer?.invoke()
        cancelTimer = schedule(wait) { if (started == 0) lock() }
    }

    private fun effectiveDelay(): Long = delayMs().coerceAtLeast(GRACE_MS)

    companion object { const val GRACE_MS = 2_000L }
}
