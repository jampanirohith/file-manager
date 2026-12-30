package com.personalserver.app.fm

import com.personalserver.app.hub.SyncSummary

/** One plain sentence for the result of a Common Storage sync. */
object SyncText {
    /** True when [thenMs] is less than a minute before [nowMs]: the relative-time text would say "0 minutes ago", so "just now" is shown instead. */
    fun isJustNow(thenMs: Long, nowMs: Long): Boolean = nowMs - thenMs < 60_000

    fun of(s: SyncSummary): String = when {
        s.skippedBecauseBusy -> "Already syncing"
        s.results.isEmpty() -> "No device to sync with. Add one first."
        s.reached == 0 -> s.results.firstOrNull { it.error != null }?.error ?: "Couldn't reach your devices"
        s.problems.isNotEmpty() && s.changed -> "Synced, but ${s.problems.first().deviceName} had a problem"
        s.problems.isNotEmpty() -> s.problems.first().error ?: "Synced, with problems"
        s.changed -> {
            val r = s.results.mapNotNull { it.report }
            val conflicts = r.sumOf { it.conflicts }
            "Synced" + if (conflicts > 0) ", $conflicts conflict ${if (conflicts == 1) "copy" else "copies"} kept" else ""
        }
        else -> "Everything is up to date"
    }
}
