package com.example.universalviewer.util

/**
 * Sleep-timer state for the music service. Pure and clock-injected so it can be tested; the service owns one instance
 * so the timer keeps running (and fires) after the music screen is closed.
 */
class SleepTimer {

    enum class Mode { OFF, TIMED, END_OF_TRACK }

    var mode: Mode = Mode.OFF
        private set
    private var deadline = 0L

    fun startTimed(minutes: Int, now: Long) {
        val m = minutes.coerceIn(1, MAX_MINUTES)
        mode = Mode.TIMED
        deadline = now + m * 60_000L
    }

    fun startEndOfTrack() { mode = Mode.END_OF_TRACK }

    fun cancel() { mode = Mode.OFF }

    /** Milliseconds left for a timed sleep, or -1 when no timed sleep is running. */
    fun remainingMs(now: Long): Long = if (mode == Mode.TIMED) (deadline - now).coerceAtLeast(0L) else -1L

    fun due(now: Long): Boolean = mode == Mode.TIMED && now >= deadline

    /** Volume (0..1) to play at while the last seconds of a timed sleep run out; 1 when not fading. */
    fun fadeVolume(now: Long): Float {
        val left = remainingMs(now)
        if (left < 0 || left >= FADE_MS) return 1f
        return (left.toFloat() / FADE_MS).coerceIn(0f, 1f)
    }

    fun describe(now: Long): String = when (mode) {
        Mode.OFF -> "Off"
        Mode.END_OF_TRACK -> "At the end of this track"
        Mode.TIMED -> {
            val s = (remainingMs(now) + 999) / 1000
            val h = s / 3600
            val m = (s % 3600) / 60
            when {
                h > 0 -> "$h h ${m} min left"
                s >= 60 -> "${(s + 59) / 60} min left"
                else -> "$s s left"
            }
        }
    }

    companion object {
        const val MAX_MINUTES = 720
        const val FADE_MS = 5_000L
        const val ACTION_SET = "uv.sleep.set"
        const val ACTION_QUERY = "uv.sleep.query"
        const val KEY_MINUTES = "minutes"        // >0 minutes, 0 = cancel, -1 = end of this track
        const val KEY_MODE = "mode"              // result: OFF / TIMED / END_OF_TRACK
        const val KEY_REMAINING = "remainingMs"  // result: -1 unless TIMED
    }
}
