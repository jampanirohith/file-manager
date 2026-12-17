package com.filemanager.app

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.Toolbar

/**
 * The on-screen controls of the video player, laid out the way VLC lays them out and nothing more:
 *
 *  - Top: back arrow, the file name (with its position in the folder), subtitles and the overflow menu, on a fade from black.
 *  - Bottom, on a fade from black: the seek bar between the elapsed and the total time, and under it one row of flat icons:
 *    lock on the left, previous / back 10 s / play / forward 10 s / next in the middle, playback settings on the right.
 *
 * The picture is never boxed in: the two fades are the only chrome, and they are full width like a system player. The play button
 * is the one round pane of glass. This class holds views only (no video engine), so the same layout is what the tests render.
 */
internal class VideoChrome(
    private val context: Context,
    toolbar: Toolbar,
    private val queueSize: Int,
    private val on: Callbacks
) {
    class Callbacks(
        val onPlayPause: () -> Unit,
        val onSkip: (Long) -> Unit,
        val onPrevious: () -> Unit,
        val onNext: () -> Unit,
        val onLock: () -> Unit,
        val onSettings: () -> Unit,
        val onToggleRemaining: () -> Unit,
        val onScrubStart: () -> Unit,
        val onScrub: (Long) -> Unit,
        val onScrubEnd: (Long) -> Unit
    )

    companion object {
        const val SKIP_MS = 10_000L
        /** Below this width the middle row drops back / forward 10 s when previous / next are present (double-tap still skips). */
        const val WIDE_DP = 520
    }

    private fun dp(v: Int) = ViewerUtils.dp(context, v)

    val topBar: FrameLayout
    val bottomBar: FrameLayout
    val seekBar: SeekBar
    val positionLabel: TextView
    val durationLabel: TextView
    val playButton: ImageButton
    val rewButton: ImageButton
    val ffButton: ImageButton
    val prevButton: ImageButton
    val nextButton: ImageButton
    val lockButton: ImageButton
    val settingsButton: ImageButton

    init {
        // ---- Top: back, title, actions on a fade from black. The toolbar itself is the shared one (same menu everywhere). ----
        toolbar.background = null
        toolbar.setContentInsetsRelative(dp(4), dp(4))
        topBar = FrameLayout(context).apply {
            background = ViewerUi.scrimBackground(context, 0xD9, bottomUp = false)
            addView(toolbar, FrameLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(4) })
            setPadding(0, 0, 0, dp(36))
        }
        ViewerUi.padForSystemBars(topBar, top = true, bottom = false)

        // ---- Bottom: seek row, then the transport row. ----
        positionLabel = timeLabel(Gravity.START or Gravity.CENTER_VERTICAL)
        durationLabel = timeLabel(Gravity.END or Gravity.CENTER_VERTICAL).apply {
            contentDescription = "Total time. Tap to show the time remaining."
            setOnClickListener { on.onToggleRemaining() }
        }
        seekBar = SeekBar(context).apply {
            ViewerUi.styleSeekBar(this)
            contentDescription = "Seek"
            setPadding(dp(14), 0, dp(14), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) on.onScrub(progress.toLong())
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = on.onScrubStart()
                override fun onStopTrackingTouch(bar: SeekBar?) = on.onScrubEnd((bar?.progress ?: 0).toLong())
            })
        }
        val seekRow = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(positionLabel, LinearLayout.LayoutParams(dp(52), dp(40)))
            addView(seekBar, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(durationLabel, LinearLayout.LayoutParams(dp(56), dp(40)))
        }

        lockButton = flat(R.drawable.ic_lock, "Lock controls") { on.onLock() }
        prevButton = flat(R.drawable.ic_prev, "Previous video") { on.onPrevious() }
        rewButton = flat(R.drawable.ic_rew10, "Back 10 seconds") { on.onSkip(-SKIP_MS) }
        playButton = ViewerUi.glassIconButton(context, R.drawable.ic_pause, "Play or pause", 68, 32) { on.onPlayPause() }
        ffButton = flat(R.drawable.ic_ff10, "Forward 10 seconds") { on.onSkip(SKIP_MS) }
        nextButton = flat(R.drawable.ic_next, "Next video") { on.onNext() }
        settingsButton = flat(R.drawable.ic_settings, "Playback settings") { on.onSettings() }

        val middle = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            clipChildren = false
            addView(prevButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
            addView(rewButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
            addView(playButton, LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(ffButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
            addView(nextButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        }
        val transport = FrameLayout(context).apply {
            clipChildren = false
            addView(lockButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(8) })
            addView(middle, FrameLayout.LayoutParams(-2, dp(68), Gravity.CENTER))
            addView(settingsButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(8) })
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(seekRow, LinearLayout.LayoutParams(-1, dp(40)).apply { setMargins(dp(8), 0, dp(8), 0) })
            addView(transport, LinearLayout.LayoutParams(-1, dp(72)))
        }
        bottomBar = FrameLayout(context).apply {
            background = ViewerUi.scrimBackground(context, 0xE0, bottomUp = true)
            setPadding(0, dp(40), 0, dp(6))
            addView(column, FrameLayout.LayoutParams(-1, -2))
        }
        ViewerUi.padForSystemBars(bottomBar, top = false, bottom = true)

        arrange(0, 0)
    }

    /**
     * Fits the transport row to the window: previous / next only for a real collection, and back / forward 10 s whenever there is
     * room beside them (always when previous / next are absent). Called on every layout change.
     */
    fun arrange(widthPx: Int, heightPx: Int) {
        val hasQueue = queueSize > 1
        val wide = widthPx >= dp(WIDE_DP)
        val tiny = widthPx in 1 until dp(300) || heightPx in 1 until dp(260)
        prevButton.visibility = if (hasQueue) View.VISIBLE else View.GONE
        nextButton.visibility = if (hasQueue) View.VISIBLE else View.GONE
        val showSkips = !tiny && (!hasQueue || wide)
        rewButton.visibility = if (showSkips) View.VISIBLE else View.GONE
        ffButton.visibility = if (showSkips) View.VISIBLE else View.GONE
    }

    fun setPlaying(playing: Boolean) {
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = if (playing) "Pause" else "Play"
    }

    /** At either end of the collection the arrow stays (it says so when pressed) but is dimmed. */
    fun setQueuePosition(index: Int, size: Int) {
        prevButton.alpha = if (index > 0) 1f else 0.38f
        nextButton.alpha = if (index < size - 1) 1f else 0.38f
    }

    private fun flat(iconRes: Int, description: String, onClick: () -> Unit): ImageButton =
        ViewerUi.iconButton(context, iconRes, description, 48, 24, onClick = onClick)

    private fun timeLabel(gravity: Int) = TextView(context).apply {
        text = "0:00"
        textSize = 13f
        this.gravity = gravity
        setTextColor(UvPalette.from(context).foreground)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(8), 0, dp(8), 0)
    }
}
