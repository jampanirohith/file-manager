package com.personalserver.app.video

import java.util.Locale
import kotlin.math.abs

/** Player rules that don't need Android, so they can be unit tested. */
object VideoLogic {

    val SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)

    fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val s = total % 60
        val m = (total / 60) % 60
        val h = total / 3600
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    fun formatSpeed(speed: Float): String {
        val whole = speed.toInt()
        if (abs(speed - whole) < 0.001f) return "$whole×"
        val text = String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
        return "$text×"
    }

    /** Subtitle delay shown as "+0.5 s" / "−1.2 s" / "0 s". */
    fun formatDelay(ms: Long): String {
        if (ms == 0L) return "0 s"
        val sign = if (ms > 0) "+" else "−"
        return sign + String.format(Locale.ROOT, "%.1f", abs(ms) / 1000.0) + " s"
    }

    fun clampDelay(ms: Long): Long = ms.coerceIn(-30_000L, 30_000L)

    /** Where a seek lands: inside [0, duration] when the duration is known, otherwise never negative. */
    fun clampPosition(target: Long, durationMs: Long): Long =
        if (durationMs <= 0) target.coerceAtLeast(0) else target.coerceIn(0, durationMs)

    /** Resume point to store: nothing for a finished video, and nothing for the first seconds or the last seconds of one. */
    fun resumePointToStore(positionMs: Long, durationMs: Long, ended: Boolean): Long {
        if (ended) return 0
        if (positionMs < 5_000) return 0
        if (durationMs > 0 && durationMs - positionMs < 10_000) return 0
        return positionMs
    }

    /**
     * Repeated double-taps on the same side add up (10 s, 20 s, 30 s ...) like a streaming player, and start over when the
     * side changes or the taps pause for longer than [windowMs]. One tap pair therefore issues exactly one seek.
     */
    class SeekAccumulator(private val windowMs: Long = 900L) {
        private var side = 0
        private var lastAt = Long.MIN_VALUE
        private var total = 0L

        /** [direction] is -1 (back) or +1 (forward). Returns the cumulative delta to show and apply on top of the start point. */
        fun tap(direction: Int, nowMs: Long, stepMs: Long): Long {
            val continuing = side == direction && lastAt != Long.MIN_VALUE && nowMs - lastAt <= windowMs
            if (!continuing) total = 0
            side = direction
            lastAt = nowMs
            total += direction * stepMs
            return total
        }

        fun reset() { side = 0; lastAt = Long.MIN_VALUE; total = 0 }
    }

    // ---- subtitles ----------------------------------------------------------------------------------------------

    val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "smi", "ttml")

    class SubtitleCandidate(val name: String, val score: Int, val label: String)

    /**
     * Ranks files that sit next to a video by how safely they belong to it: exact base name first, then base name plus a
     * language/variant tag ("movie.en.srt"), and nothing that merely shares a prefix by accident. Returned best first.
     */
    fun matchSubtitles(videoName: String, siblings: List<String>): List<SubtitleCandidate> {
        val base = videoName.substringBeforeLast('.', videoName)
        val baseKey = base.lowercase(Locale.ROOT)
        val out = ArrayList<SubtitleCandidate>()
        for (name in siblings) {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext !in SUBTITLE_EXTENSIONS) continue
            val stem = name.substringBeforeLast('.')
            val stemKey = stem.lowercase(Locale.ROOT)
            when {
                stemKey == baseKey -> out.add(SubtitleCandidate(name, 100, "Same name"))
                stemKey.startsWith("$baseKey.") || stemKey.startsWith("$baseKey-") || stemKey.startsWith("${baseKey}_") -> {
                    val tag = stem.substring(base.length + 1)
                    // tags like "en", "eng", "pt-BR", "forced", "sdh", "english" are fine; long arbitrary tails are not a match
                    if (tag.length <= 24 && tag.none { it == '/' || it == '\\' }) out.add(SubtitleCandidate(name, 80 - tag.length / 4, tag))
                }
            }
        }
        return out.sortedWith(compareByDescending<SubtitleCandidate> { it.score }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    // ---- aspect ---------------------------------------------------------------------------------------------------

    /**
     * The two everyday ways to fill the screen: the whole picture in its true proportions (with black bars where the shapes
     * differ), or cropped to fill. Stretch, fixed 16:9 / 4:3 and 1:1 pixel sizes distort or mislead and are not offered; a value
     * saved by an older version for one of them reads back as [FIT].
     */
    enum class AspectMode(val label: String) {
        FIT("Fit (original proportions)"),
        FILL_CROP("Fill (crop the edges)");

        companion object {
            fun of(i: Int) = values().getOrElse(i) { FIT }
        }
    }

    /** The next mode when the Fit / Fill button is pressed: the two modes take turns. */
    fun nextAspect(current: AspectMode): AspectMode = if (current == AspectMode.FIT) AspectMode.FILL_CROP else AspectMode.FIT

    // ---- orientation ----------------------------------------------------------------------------------------------

    /** 0 follows the sensor, 1 is locked to landscape, 2 to portrait. Each press of the rotate button moves to the next one. */
    fun nextOrientation(current: Int): Int = (current.coerceIn(0, 2) + 1) % 3

    /**
     * Whether locking the orientation does anything. From Android 16 an app that targets it has every orientation request ignored on a
     * screen at least 600 dp wide (a tablet, an unfolded foldable), so there the rotate button would only look broken and is left out.
     */
    fun orientationLockWorks(smallestWidthDp: Int, sdk: Int): Boolean = !(sdk >= 36 && smallestWidthDp >= 600)

    // ---- repeat ---------------------------------------------------------------------------------------------------

    /** What happens when a video reaches its end: nothing (the queue goes on), the same video again, or the whole queue again. */
    enum class LoopMode(val label: String) {
        OFF("Off"),
        ALL("All videos"),
        ONE("This video");

        companion object {
            fun of(i: Int) = values().getOrElse(i) { OFF }

            /**
             * The next mode when the repeat button is pressed: off, all, this one, off. "All" only exists for a video that was opened
             * together with others; on its own the choice is just off and this video.
             */
            fun next(current: LoopMode, queueSize: Int): LoopMode = when (current) {
                OFF -> if (queueSize > 1) ALL else ONE
                ALL -> ONE
                ONE -> OFF
            }

            /** A value saved while a queue existed may not fit a lone video: "all" of one video is that video. */
            fun effective(mode: LoopMode, queueSize: Int): LoopMode = if (mode == ALL && queueSize <= 1) ONE else mode
        }
    }

    /** What the player does once a video has ended. */
    enum class AfterEnd { STOP, NEXT, RESTART, FIRST }

    /** The decision for a video at [index] of [size] that just ended with [mode]. Pure, so the rules are tested without a player. */
    fun afterEnd(mode: LoopMode, index: Int, size: Int): AfterEnd {
        val last = index >= size - 1
        return when (LoopMode.effective(mode, size)) {
            LoopMode.ONE -> AfterEnd.RESTART
            LoopMode.ALL -> if (last) AfterEnd.FIRST else AfterEnd.NEXT
            LoopMode.OFF -> if (last) AfterEnd.STOP else AfterEnd.NEXT
        }
    }

    // ---- touch gestures -------------------------------------------------------------------------------------

    enum class DragAxis { UNDECIDED, HORIZONTAL, VERTICAL }

    /**
     * Which way a drag is going, decided once from its *total* travel since the finger landed (the first few pixels of a
     * gesture are noise). Nothing happens until the finger has moved [slop] and one direction clearly dominates, so a vertical
     * brightness / volume swipe with a slightly sideways start never turns into a seek, and a diagonal wobble does nothing.
     */
    fun decideAxis(totalDx: Float, totalDy: Float, slop: Float): DragAxis {
        val ax = kotlin.math.abs(totalDx)
        val ay = kotlin.math.abs(totalDy)
        if (maxOf(ax, ay) < slop) return DragAxis.UNDECIDED
        return when {
            ax > ay * 1.25f -> DragAxis.HORIZONTAL
            ay > ax * 1.25f -> DragAxis.VERTICAL
            else -> DragAxis.UNDECIDED
        }
    }

    /**
     * How much of the timeline a swipe across the full screen width covers. A fixed span makes long films crawl and short clips
     * lurch; this scales with the duration within sensible limits (30 s to 3 min), and falls back to 90 s while it is unknown.
     */
    fun scrubSpanMs(durationMs: Long): Long =
        if (durationMs <= 0L) 90_000L else (durationMs / 5).coerceIn(30_000L, 180_000L)

    /** PiP only accepts ratios between 1:2.39 and 2.39:1. Returns (numerator, denominator) or null when unknown. */
    fun pipRatio(width: Int, height: Int, sarNum: Int = 1, sarDen: Int = 1): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val sar = if (sarNum > 0 && sarDen > 0) sarNum.toDouble() / sarDen else 1.0
        val ratio = (width * sar / height).coerceIn(1.0 / 2.39, 2.39)
        return Math.round(ratio * 10_000).toInt() to 10_000
    }

    /** The speed while a finger is held on the picture, like VLC and the streaming players: twice normal, until the finger lifts. */
    const val HOLD_SPEED = 2f

    /** The speed to use while holding: twice normal, but never slower than what is already chosen. */
    fun holdSpeed(current: Float): Float = maxOf(current, HOLD_SPEED)

    /**
     * Volume that goes past 100% like VLC. One "level" from 0 to 2: up to 1 it is the phone's own media volume (0 to maximum) with the
     * player at 100%; above 1 the phone stays at maximum and the player amplifies, up to 200%. Amplifying can distort loud sound and is
     * hard on ears, so the screen shows the percentage and the bar changes colour.
     */
    object VolumeBoost {
        const val MAX_LEVEL = 2f
        const val MAX_PERCENT = 200

        /** What to set for [level]: the phone's media volume as a fraction of its maximum, and the player's volume in percent. */
        class Split(val system: Float, val percent: Int)

        fun split(level: Float): Split {
            val l = level.coerceIn(0f, MAX_LEVEL)
            return if (l <= 1f) Split(l, 100) else Split(1f, Math.round(l * 100f).coerceIn(100, MAX_PERCENT))
        }

        /** The level that the phone's volume ([system], 0 to 1) and the player's [percent] stand for. */
        fun level(system: Float, percent: Int): Float =
            if (system >= 0.999f && percent > 100) (percent / 100f).coerceAtMost(MAX_LEVEL) else system.coerceIn(0f, 1f)

        fun percent(level: Float): Int = Math.round(level.coerceIn(0f, MAX_LEVEL) * 100f)

        /**
         * Moves [level] by a vertical drag of [fraction] of the screen height (up is positive). Below 100% the drag is as quick as the
         * old volume swipe; above 100% it is half as quick, so loud amplification is never reached by a careless flick.
         */
        fun drag(level: Float, fraction: Float): Float {
            var l = level.coerceIn(0f, MAX_LEVEL)
            var remaining = fraction * DRAG_GAIN
            if (remaining >= 0f) {
                if (l < 1f) {
                    val room = 1f - l
                    if (remaining <= room) return l + remaining
                    l = 1f; remaining -= room
                }
                return (l + remaining * ABOVE_FULL_SLOWDOWN).coerceAtMost(MAX_LEVEL)
            }
            if (l > 1f) {
                val need = -remaining * ABOVE_FULL_SLOWDOWN
                val room = l - 1f
                if (need <= room) return l - need
                l = 1f; remaining += room / ABOVE_FULL_SLOWDOWN
            }
            return (l + remaining).coerceAtLeast(0f)
        }

        private const val DRAG_GAIN = 1.4f
        private const val ABOVE_FULL_SLOWDOWN = 0.5f
    }

    /**
     * A-B repeat: the part of a video between two marked points plays over and over. Mark A, then B; B must be a little after A (so a
     * double tap cannot make a loop too short to hear). [jumpTarget] says where to go once playback reaches B.
     */
    class AbLoop(private val minSpanMs: Long = 500L) {
        enum class State { OFF, A_SET, ACTIVE }

        var a = -1L; private set
        var b = -1L; private set

        val state: State get() = when { a < 0 -> State.OFF; b < 0 -> State.A_SET; else -> State.ACTIVE }

        /** Marks the start. A loop that was running is dropped, since its end no longer matches. */
        fun setA(positionMs: Long) { a = positionMs.coerceAtLeast(0); b = -1 }

        /** Marks the end and starts the loop; false (nothing changes) when A is not marked or B is not at least [minSpanMs] after it. */
        fun setB(positionMs: Long): Boolean {
            if (a < 0 || positionMs < a + minSpanMs) return false
            b = positionMs
            return true
        }

        fun clear() { a = -1; b = -1; lastJumpAt = Long.MIN_VALUE }

        private var lastJumpAt = Long.MIN_VALUE

        /**
         * Where playback should jump to now that it is at [positionMs] (at time [nowMs]), or -1 to carry on. After a jump the player
         * may still report a position past B for a moment; [JUMP_COOLDOWN_MS] stops that from causing a second jump.
         */
        fun jumpTarget(positionMs: Long, nowMs: Long): Long {
            if (state != State.ACTIVE || positionMs < b) return -1L
            if (lastJumpAt != Long.MIN_VALUE && nowMs - lastJumpAt < JUMP_COOLDOWN_MS) return -1L
            lastJumpAt = nowMs
            return a
        }

        /** Latest point B may be marked at, so the loop jumps back before the video itself ends. */
        fun latestB(durationMs: Long): Long = if (durationMs > 0) (durationMs - END_MARGIN_MS).coerceAtLeast(0) else Long.MAX_VALUE

        companion object {
            const val JUMP_COOLDOWN_MS = 600L
            const val END_MARGIN_MS = 400L
        }

        fun summary(): String = when (state) {
            State.OFF -> "Off"
            State.A_SET -> "A at ${formatTime(a)}, now mark B"
            State.ACTIVE -> "${formatTime(a)} to ${formatTime(b)}"
        }
    }
}
