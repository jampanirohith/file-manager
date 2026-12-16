package com.example.universalviewer.text

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Text size as a *relative* scale, shared by every text reader.
 *
 * 1.0 (100 %) is the reader's own baseline size ([NORMAL_BASE_SP] for the normal reader, [LARGE_BASE_SP] for the very-large-file
 * reader). Pinch changes the scale between [MIN] and [MAX]; the stored value is the scale, not an absolute sp figure, so the
 * choice stays meaningful under any font-scale setting and any baseline. The old absolute 10-30 sp cap (200 % of the 15 sp
 * baseline) no longer exists. Android-free so the rules are unit tested.
 */
object TextScale {
    const val DEFAULT = 1f
    const val MIN = 0.75f
    const val MAX = 3f

    /** Baselines the scale is applied to. */
    const val NORMAL_BASE_SP = 15f
    const val LARGE_BASE_SP = 14f

    /** Smallest size ever handed to a TextView, whatever the scale and baseline. */
    private const val FLOOR_SP = 9f

    fun clamp(scale: Float): Float = if (scale.isNaN()) DEFAULT else scale.coerceIn(MIN, MAX)

    /** The size in sp for a reader with [baseSp] at [scale]. */
    fun sp(baseSp: Float, scale: Float): Float = (baseSp * clamp(scale)).coerceAtLeast(FLOOR_SP)

    /** One pinch step: [factor] is the detector's incremental scale factor. */
    fun next(current: Float, factor: Float): Float = clamp(current * factor)

    fun percent(scale: Float): Int = (clamp(scale) * 100f).roundToInt()

    /** True when a change is large enough to be worth re-laying text out (avoids thrash on tiny jitters). */
    fun isMeaningful(old: Float, new: Float): Boolean = abs(new - old) >= 0.004f

    /**
     * The old preference was an absolute size in sp relative to the 15 sp baseline (valid range 10-30). The same visual size
     * is the same fraction of the baseline, so nobody's chosen size changes on upgrade.
     */
    fun fromLegacySp(legacySp: Float): Float = clamp(legacySp / NORMAL_BASE_SP)
}
