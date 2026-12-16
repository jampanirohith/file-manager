package com.example.universalviewer

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.content.ContextCompat
import com.example.universalviewer.video.VideoLogic
import com.example.universalviewer.video.VlcEngine
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Video viewer on LibVLC (through [VlcEngine]), with a streaming-style interface drawn from this app's own design tokens.
 *
 * Every window owns its own player, so a second video opened in another window never replaces this one. Music stays on
 * Media3 and the shared playback service. Playback never loads the file into memory: the engine reads it through the
 * content resolver's file descriptor.
 *
 * Full screen from the first frame: the system bars are hidden as soon as the player opens and stay hidden. The on-screen controls
 * are a separate, fading layer: showing them never brings the status or navigation bars back (a swipe from the screen edge
 * reveals them transiently, and they hide again by themselves). The picture may extend behind a camera cut-out; every control sits
 * inside the safe area.
 *
 * The controls follow the usual streaming-player vocabulary: tap to show or hide, double-tap either side to skip (taps add
 * up), drag sideways to scrub, drag the left or right half vertically for brightness or volume (the direction is decided once,
 * so the two never mix), one compact settings sheet (speed, subtitles, audio track when there is a choice, aspect Fit / Fill,
 * orientation, picture-in-picture, lock), and previous/next when the video was opened together with others.
 */
class VideoViewerActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_PIP_CONTROL = "com.example.universalviewer.PIP_CONTROL"
        private const val EXTRA_CONTROL = "control"
        private const val CONTROL_REWIND = 1
        private const val CONTROL_PLAY_PAUSE = 2
        private const val CONTROL_FORWARD = 3
        /** Controls fade out this long after the last touch while playing; paused playback keeps them up. */
        private const val AUTO_HIDE_MS = 2400L
        private const val CHROME_FADE_MS = 160L
        private const val SKIP_MS = 10_000L
        private const val SLOW_LOAD_MS = 8_000L
        private const val MAX_SUBTITLE_BYTES = 8L * 1024 * 1024
    }

    private lateinit var engine: VlcEngine

    private var queue: List<Uri> = emptyList()
    private var queueIndex = 0
    private lateinit var uri: Uri
    private lateinit var fileName: String

    private lateinit var frame: FrameLayout
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var toolbar: Toolbar
    private lateinit var topBar: FrameLayout
    private lateinit var centerRow: LinearLayout
    private lateinit var bottomBar: FrameLayout
    private lateinit var lockHint: ImageButton
    private lateinit var feedback: TextView
    private lateinit var tapFeedback: TextView
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var loadingBox: LinearLayout
    private lateinit var loadingLabel: TextView
    private lateinit var loadingAction: View
    private lateinit var seekBar: SeekBar
    private lateinit var positionLabel: TextView
    private lateinit var durationLabel: TextView
    private lateinit var playButton: ImageButton
    private lateinit var rewButton: ImageButton
    private lateinit var ffButton: ImageButton
    private lateinit var volumeBar: LevelBar
    private lateinit var brightnessBar: LevelBar
    private var showRemaining = false
    private lateinit var previewCard: LinearLayout
    private lateinit var previewImage: ImageView
    private lateinit var previewTime: TextView
    private lateinit var resumeHint: LinearLayout
    private lateinit var sheet: SheetPanel

    private val handler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var locked = false
    private var compact = false
    private var loading = false
    private var wasPlayingBeforeStop = false
    private var opened = false
    private var started = false
    private var lastSaveAt = 0L
    private var scrubbing = false
    private var orientationState = 0 // 0 auto, 1 landscape, 2 portrait
    private var pipReceiverRegistered = false

    // playback facts reported by the engine
    private var state = VlcEngine.State.IDLE
    private var stateSince = SystemClock.uptimeMillis()
    private var positionMs = 0L
    private var durationMs = 0L
    private var seekable = true
    private var videoW = 0
    private var videoH = 0
    private var sarNum = 1
    private var sarDen = 1
    private var prefsApplied = false
    private var subtitleDelayMs = 0L
    private var aspect = VideoLogic.AspectMode.FIT

    // tap-to-skip accumulation
    private val skipAccumulator = VideoLogic.SeekAccumulator()
    private var skipActive = false
    private var skipBase = 0L
    private var skipTotal = 0L
    private var skipSide = 0

    // seek preview frames
    private val thumbExecutor = Executors.newSingleThreadExecutor()
    private val thumbBusy = AtomicBoolean(false)
    @Volatile private var thumbWanted = -1L
    @Volatile private var thumbDisabled = false
    private var retriever: MediaMetadataRetriever? = null
    private var retrieverUri: Uri? = null

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 500)
        }
    }
    private val autoHide = Runnable {
        if (engine.isPlaying() && !locked && !sheet.isShowing && !scrubbing) setControlsVisible(false) else if (!sheet.isShowing) scheduleAutoHide()
    }
    private val hideFeedback = Runnable { feedback.visibility = View.GONE }
    private val hideTapFeedback = Runnable { tapFeedback.visibility = View.GONE }
    private val hideUnlockHint = Runnable { lockHint.visibility = View.GONE }
    private val hideResumeHint = Runnable { resumeHint.visibility = View.GONE }
    private val commitSkip = Runnable { commitSkipNow() }

    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) loadSubtitleFrom(picked, null)
    }
    private val subtitleFolderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) matchSubtitleInFolder(tree)
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra(EXTRA_CONTROL, 0)) {
                CONTROL_REWIND -> skipBy(-SKIP_MS, announce = false)
                CONTROL_FORWARD -> skipBy(SKIP_MS, announce = false)
                CONTROL_PLAY_PAUSE -> togglePlay()
            }
            updatePipParams()
        }
    }

    private val engineCallbacks = object : VlcEngine.Callbacks {
        override fun onState(state: VlcEngine.State) = handleState(state)
        override fun onTime(ms: Long) { positionMs = ms; if (!scrubbing) renderProgress() }
        override fun onLength(ms: Long) { durationMs = ms; renderProgress() }
        override fun onSeekable(seekable: Boolean) { this@VideoViewerActivity.seekable = seekable; seekBar.isEnabled = seekable }
        override fun onBuffering(percent: Float) {
            if (state == VlcEngine.State.BUFFERING && percent < 100f) loadingLabel.text = "Buffering ${percent.toInt()}%"
        }
        override fun onVideoSize(width: Int, height: Int, sarNum: Int, sarDen: Int) {
            videoW = width; videoH = height; this@VideoViewerActivity.sarNum = sarNum; this@VideoViewerActivity.sarDen = sarDen
            applyPlaybackPrefs()
            updatePipParams()
        }
        override fun onTracksChanged() { sheet.refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The picture is on black, so the controls are always light-on-dark here, whatever the app appearance is.
        delegate.localNightMode = androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
        super.onCreate(savedInstanceState)
        val first = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        val (items, index) = ViewerRouter.collectionOf(intent)
        queue = if (items.isEmpty()) listOf(first) else items
        queueIndex = index.coerceIn(0, queue.size - 1)
        uri = queue[queueIndex]
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Video"

        engine = VlcEngine(this, engineCallbacks)
        ViewerUi.edgeToEdge(this)
        allowVideoBehindCutout()
        buildUi()
        setContentView(frame)
        // Full screen before the first frame, not after an auto-hide timer.
        enterPlayerImmersive()
        applyOrientation(ViewerStateStore.videoOrientation(this))
        orientationState = ViewerStateStore.videoOrientation(this)
        BackPolicy.install(this,
            BackLayer("sheet", { sheet.isShowing }, { sheet.pop() }),
            BackLayer("lock", { locked }, { showUnlockHint() }))
        pruneSubtitleCache()
        handler.post(ticker)
    }

    // ---- UI ---------------------------------------------------------------------------------------------

    private fun dp(value: Int) = ViewerUtils.dp(this, value)

    private fun buildUi() {
        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoLayout = VLCVideoLayout(this).apply { setBackgroundColor(Color.BLACK) }
        frame.addView(videoLayout, FrameLayout.LayoutParams(-1, -1))
        frame.addView(GestureLayer(this), FrameLayout.LayoutParams(-1, -1))
        // No full-screen dim: contrast comes only from the top / bottom gradients and the discs behind the transport buttons.
        sheet = SheetPanel(this, frame)

        // Loading: a spinner that always tells the truth, and a way out when it takes long.
        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ViewerUi.glassBackground(this@VideoViewerActivity, 20, raised = true)
            setPadding(dp(22), dp(20), dp(22), dp(20))
            visibility = View.GONE
        }
        loadingBox.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(ViewerUtils.FOREGROUND)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        loadingLabel = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ViewerUtils.SECONDARY)
            setPadding(dp(24), dp(10), dp(24), 0)
        }
        loadingBox.addView(loadingLabel, LinearLayout.LayoutParams(-2, -2))
        loadingAction = ViewerUi.pillButton(this, "Open with another app", primary = false) {
            ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))
        }.apply { visibility = View.GONE }
        loadingBox.addView(loadingAction, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
        frame.addView(loadingBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Top bar: back, title, one settings gear and the shared overflow menu. Everything else lives in the settings sheet.
        toolbar = ViewerUi.toolbar(
            this, fileName, ViewerUtils.isDarkTheme(this),
            subtitle = subtitleLine(),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, playbackDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            actions = queueActions() + ToolbarAction("Playback settings", R.drawable.ic_settings) { openSettings() },
            transparent = true
        )
        topBar = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
            addView(toolbar, FrameLayout.LayoutParams(-1, dp(56)))
        }
        ViewerUi.padForSystemBars(topBar, top = true, bottom = false)
        frame.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Bottom: position, one seek bar, duration. Nothing else.
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(4))
        }
        val times = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        positionLabel = timeLabel()
        durationLabel = timeLabel().apply {
            gravity = Gravity.END
            contentDescription = "Total time. Tap to show the time remaining."
            setOnClickListener { showRemaining = !showRemaining; renderProgress() }
        }
        seekBar = SeekBar(this).apply {
            ViewerUi.styleSeekBar(this)
            contentDescription = "Seek"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        positionLabel.text = VideoLogic.formatTime(progress.toLong())
                        showSeekPreview(progress.toLong())
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {
                    scrubbing = true
                    handler.removeCallbacks(autoHide)
                }
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    scrubbing = false
                    hideSeekPreview()
                    val target = VideoLogic.clampPosition((bar?.progress ?: 0).toLong(), durationMs)
                    positionMs = target
                    engine.seekTo(target)
                    scheduleAutoHide()
                }
            })
        }
        times.addView(positionLabel, LinearLayout.LayoutParams(dp(52), -2))
        times.addView(seekBar, LinearLayout.LayoutParams(0, dp(44), 1f))
        times.addView(durationLabel, LinearLayout.LayoutParams(dp(56), dp(44)))
        column.addView(times, LinearLayout.LayoutParams(-1, -2))

        bottomBar = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xCC000000.toInt(), 0x66000000, 0x00000000))
            addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        }
        ViewerUi.padForSystemBars(bottomBar, top = false, bottom = true)
        frame.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Transport, in the middle of the picture where a thumb rests: back 10 s, play / pause, forward 10 s. Previous / next live in
        // the top bar, and exist only when the video was opened together with others.
        centerRow = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
        rewButton = transportButton(R.drawable.ic_rew10, "Back 10 seconds", 56, 30) { skipBy(-SKIP_MS) }
        playButton = ViewerUi.filledRoundButton(this, R.drawable.ic_pause, "Play or pause", sizeDp = 72, iconDp = 32) { togglePlay() }
        ffButton = transportButton(R.drawable.ic_ff10, "Forward 10 seconds", 56, 30) { skipBy(SKIP_MS) }
        centerRow.addView(rewButton, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) })
        centerRow.addView(playButton, LinearLayout.LayoutParams(dp(72), dp(72)))
        centerRow.addView(ffButton, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginStart = dp(12) })
        frame.addView(centerRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Keep the seek row readable on very wide windows and drop the skip buttons on tiny ones.
        frame.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            val maxCol = dp(640)
            val lp = column.layoutParams as FrameLayout.LayoutParams
            val want = if (w > maxCol + dp(32)) maxCol else ViewGroup.LayoutParams.MATCH_PARENT
            if (lp.width != want) { lp.width = want; column.layoutParams = lp }
            val nowCompact = h < dp(260) || w < dp(300)
            if (nowCompact != compact) { compact = nowCompact; applyChromeVisibility(animate = false) }
        }

        // Volume (right) and brightness (left): slim vertical level bars that appear while dragging.
        volumeBar = LevelBar(this, R.drawable.ic_audio).apply { visibility = View.GONE }
        brightnessBar = LevelBar(this, R.drawable.ic_image).apply { visibility = View.GONE }
        frame.addView(volumeBar, FrameLayout.LayoutParams(dp(44), dp(180), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(20) })
        frame.addView(brightnessBar, FrameLayout.LayoutParams(dp(44), dp(180), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(20) })

        // Seek preview: a frame (when it can be read) and the target time, above the bottom card.
        previewCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 14)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
        }
        previewImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        previewTime = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(ViewerUtils.FOREGROUND)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        previewCard.addView(previewImage, LinearLayout.LayoutParams(dp(160), dp(90)))
        previewCard.addView(previewTime, LinearLayout.LayoutParams(-2, -2))
        frame.addView(previewCard, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(112) })

        // Feedback toasts: the volume / brightness / scrub readout, and the skip readout beside the tapped edge.
        feedback = TextView(this).apply {
            textSize = 20f
            setTextColor(ViewerUtils.FOREGROUND)
            gravity = Gravity.CENTER
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 22)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            visibility = View.GONE
        }
        frame.addView(feedback, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(120) })
        tapFeedback = TextView(this).apply {
            textSize = 18f
            setTextColor(ViewerUtils.FOREGROUND)
            gravity = Gravity.CENTER
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 40)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            visibility = View.GONE
        }
        frame.addView(tapFeedback, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(56) })

        // Resume hint with a way back to the start.
        resumeHint = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 24)
            setPadding(dp(18), dp(4), dp(6), dp(4))
            visibility = View.GONE
        }
        resumeHint.addView(TextView(this).apply { tag = "resumeText"; textSize = 14f; setTextColor(ViewerUtils.FOREGROUND) }, LinearLayout.LayoutParams(-2, -2))
        resumeHint.addView(ViewerUi.chip(this, "Start over") {
            resumeHint.visibility = View.GONE
            engine.seekTo(0)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        frame.addView(resumeHint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(112) })

        // Unlock affordance, shown briefly while the controls are locked.
        lockHint = ViewerUi.iconButton(this, R.drawable.ic_unlock, "Unlock controls", 52, 24) { setLocked(false) }.apply {
            background = ViewerUi.ripple(this@VideoViewerActivity, ViewerUi.pillBackground(this@VideoViewerActivity, false), 26)
            visibility = View.GONE
        }
        frame.addView(lockHint, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(24) })

        // Playback error with a way out.
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ViewerUi.appBackground(this@VideoViewerActivity)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            isClickable = true
        }
        errorText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            setTextColor(ViewerUtils.FOREGROUND)
            setTextIsSelectable(true)
        }
        errorPanel.addView(errorText, LinearLayout.LayoutParams(-1, -2))
        errorPanel.addView(ViewerUi.pillButton(this, "Open with another app", primary = true) {
            ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(24) })
        errorPanel.addView(ViewerUi.pillButton(this, "Try again", primary = false) {
            errorPanel.visibility = View.GONE
            reopenCurrent()
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        errorPanel.addView(ViewerUi.pillButton(this, "Close", primary = false) { BackPolicy.close(this) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        frame.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))

        // Edge-anchored overlays follow the safe area (bars and camera cut-out). The insets are passed on unchanged so the top and
        // bottom bars, which pad themselves, still receive them.
        ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            applySafeInsets(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(frame)

        renderProgress()
    }

    /** Previous / next video: in the top bar, and only when a real collection was opened. At either end they say so instead of doing nothing silently. */
    private fun queueActions(): List<ToolbarAction> {
        if (queue.size < 2) return emptyList()
        return listOf(
            ToolbarAction("Previous video", R.drawable.ic_prev) { if (queueIndex > 0) stepQueue(-1) else showFeedback("This is the first video") },
            ToolbarAction("Next video", R.drawable.ic_next) { if (queueIndex < queue.size - 1) stepQueue(1) else showFeedback("This is the last video") }
        )
    }

    private fun timeLabel() = TextView(this).apply {
        text = "0:00"
        textSize = 13f
        setTextColor(ViewerUtils.FOREGROUND)
        gravity = Gravity.CENTER_VERTICAL
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private fun subtitleLine(): String {
        val base = ViewerUtils.subtitleFor(this, uri, fileName)
        return if (queue.size > 1) "${queueIndex + 1} of ${queue.size} · $base" else base
    }

    /** A round, quiet transport button: a soft dark disc keeps its glyph legible on any picture. */
    private fun transportButton(icon: Int, description: String, sizeDp: Int, iconDp: Int, onClick: () -> Unit): ImageButton =
        ViewerUi.iconButton(this, icon, description, sizeDp, iconDp, Color.WHITE, onClick).apply {
            val disc = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x40FFFFFF), disc,
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            )
        }

    /**
     * Shows or hides the controls as one group. They float over the picture (nothing is re-laid out, so the video never
     * jumps), fade in and out, and the transport row steps aside while the engine is opening or buffering so the spinner
     * is never covered by buttons that cannot act yet.
     */
    private fun applyChromeVisibility(animate: Boolean = true) {
        val show = controlsVisible && !locked && !inPip()
        val fade = animate && !inPip()
        setShown(topBar, show, fade)
        setShown(bottomBar, show, fade)
        setShown(centerRow, show && !loading, fade)
        val side = if (compact) View.GONE else View.VISIBLE
        rewButton.visibility = side
        ffButton.visibility = side
    }

    private fun setShown(view: View, show: Boolean, animate: Boolean) = ViewerUi.fade(view, show, animate, CHROME_FADE_MS)

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        handler.removeCallbacks(autoHide)
        applyChromeVisibility()
        // The player controls and the system bars are separate: showing the controls never restores the status / navigation bars.
        if (visible) scheduleAutoHide()
    }

    /**
     * Hides the system bars and lets a swipe from the screen edge reveal them transiently (they hide again on their own). Called
     * on opening, on every resume, when the window regains focus (a transient bar or a dialog may have changed it) and on leaving
     * picture-in-picture, so the window is never left showing bars it should not.
     */
    private fun enterPlayerImmersive() {
        if (inPip()) return
        ViewerUtils.enterImmersive(window, frame)
    }

    /**
     * Lets the *video* use the display area behind a camera cut-out or punch-hole. Only the picture does: the controls are placed
     * inside the safe area by [applySafeInsets]. Without a cut-out nothing changes. (This does not hide or remove the cut-out.)
     */
    private fun allowVideoBehindCutout() {
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = attrs
    }

    /** Insets (px) of the area controls must stay inside: status / navigation bars and any camera cut-out. */
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    /**
     * Moves every floating overlay that is anchored to an edge inside the safe area. The top and bottom bars pad themselves
     * (ViewerUi.padForSystemBars); this handles the rest: the brightness / volume meters, the skip read-out, the unlock button,
     * the scrub preview, the resume note, the toast and the error panel. Margins are base + inset, so a device without a
     * cut-out is laid out exactly as before.
     */
    private fun applySafeInsets(l: Int, t: Int, r: Int, b: Int) {
        safeLeft = l; safeTop = t; safeRight = r; safeBottom = b
        fun lp(v: View) = v.layoutParams as FrameLayout.LayoutParams
        lp(volumeBar).marginEnd = dp(20) + r
        lp(brightnessBar).marginStart = dp(20) + l
        lp(lockHint).marginEnd = dp(24) + r
        lp(feedback).topMargin = dp(120) + t
        lp(previewCard).bottomMargin = dp(112) + b
        lp(resumeHint).bottomMargin = dp(112) + b
        val tl = lp(tapFeedback)
        if (tl.gravity and Gravity.START == Gravity.START) tl.marginStart = dp(56) + l else tl.marginEnd = dp(56) + r
        errorPanel.setPadding(dp(32) + l, dp(32) + t, dp(32) + r, dp(32) + b)
        for (v in listOf(volumeBar, brightnessBar, lockHint, feedback, previewCard, resumeHint, tapFeedback, errorPanel)) v.requestLayout()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterPlayerImmersive()
    }

    override fun onResume() {
        super.onResume()
        enterPlayerImmersive()
    }

    private fun toggleControls() {
        if (locked) { showUnlockHint(); return }
        setControlsVisible(!controlsVisible)
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHide)
        if (engine.isPlaying() && controlsVisible && !locked) handler.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        lockHint.visibility = View.GONE
        sheet.dismiss()
        if (lock) {
            setControlsVisible(false)
            controlsVisible = false
            Toast.makeText(this, "Controls locked. Tap the screen, then the lock, to unlock.", Toast.LENGTH_SHORT).show()
        } else {
            setControlsVisible(true)
        }
    }

    private fun showUnlockHint() {
        lockHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlockHint)
        handler.postDelayed(hideUnlockHint, 2500)
    }

    private val hideLevels = Runnable { volumeBar.visibility = View.GONE; brightnessBar.visibility = View.GONE }

    private fun showLevel(bar: LevelBar, level: Float) {
        bar.setLevel(level)
        bar.visibility = View.VISIBLE
        handler.removeCallbacks(hideLevels)
        handler.postDelayed(hideLevels, 900)
    }

    private fun showFeedback(text: String) {
        feedback.text = text
        feedback.visibility = View.VISIBLE
        handler.removeCallbacks(hideFeedback)
        handler.postDelayed(hideFeedback, 800)
    }

    // ---- Gestures ---------------------------------------------------------------------------------------

    private inner class GestureLayer(context: Context) : View(context) {
        init {
            // Touch is handled below; this exposes the same "show or hide the controls" action to assistive services.
            isClickable = true
            contentDescription = "Video. Double-tap to show or hide the controls."
        }

        override fun performClick(): Boolean {
            toggleControls()
            return super.performClick()
        }

        private var mode = 0 // 0 none, 1 horizontal scrub, 2 volume, 3 brightness
        private var scrubDeltaMs = 0L
        private var scrubBase = 0L
        private var level = 0f
        private val dragSlopPx = 16f * resources.displayMetrics.density

        private fun sideOf(x: Float): Int = when {
            x < width / 3f -> -1
            x > 2 * width / 3f -> 1
            else -> 0
        }

        private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // A tap right after a double-tap keeps skipping, like a streaming player; otherwise it shows or hides the controls.
                if (skipActive && !locked && sideOf(e.x) != 0) skipTap(sideOf(e.x)) else toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                val side = sideOf(e.x)
                if (side == 0) togglePlay() else skipTap(side)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (locked || e1 == null || width == 0 || height == 0) return false
                if (mode == 0) {
                    // Decide once, from the total travel since the finger landed: a clear sideways drag scrubs, a clear vertical
                    // drag is brightness (left half) or volume (right half). Until then nothing happens, so the two never mix.
                    val axis = VideoLogic.decideAxis(e2.x - e1.x, e2.y - e1.y, dragSlopPx)
                    if (axis == VideoLogic.DragAxis.UNDECIDED) return true
                    mode = when {
                        axis == VideoLogic.DragAxis.HORIZONTAL -> 1
                        e1.x < width / 2f -> 3
                        else -> 2
                    }
                    level = when (mode) {
                        2 -> currentVolumeFraction()
                        3 -> currentBrightness()
                        else -> 0f
                    }
                    if (mode == 1) { scrubBase = positionMs; scrubbing = true; handler.removeCallbacks(autoHide) }
                }
                when (mode) {
                    1 -> {
                        if (!seekable) { showFeedback("Can't seek in this video"); return true }
                        scrubDeltaMs = ((e2.x - e1.x) / width * VideoLogic.scrubSpanMs(durationMs).toFloat()).toLong()
                        val target = VideoLogic.clampPosition(scrubBase + scrubDeltaMs, durationMs)
                        showFeedback((if (scrubDeltaMs >= 0) "+" else "−") + VideoLogic.formatTime(abs(scrubDeltaMs)) + "  →  " + VideoLogic.formatTime(target))
                        showSeekPreview(target)
                    }
                    2 -> {
                        level = (level + distanceY / height * 1.3f).coerceIn(0f, 1f)
                        setVolumeFraction(level)
                        showLevel(volumeBar, level)
                    }
                    3 -> {
                        level = (level + distanceY / height * 1.3f).coerceIn(0.02f, 1f)
                        setBrightness(level)
                        showLevel(brightnessBar, level)
                    }
                }
                return true
            }
        })

        override fun onTouchEvent(event: MotionEvent): Boolean {
            detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (mode == 1) {
                    if (event.actionMasked == MotionEvent.ACTION_UP && scrubDeltaMs != 0L && seekable) {
                        val target = VideoLogic.clampPosition(scrubBase + scrubDeltaMs, durationMs)
                        positionMs = target
                        engine.seekTo(target)
                    }
                    scrubbing = false
                    hideSeekPreview()
                    scheduleAutoHide()
                }
                mode = 0
                scrubDeltaMs = 0
            }
            return true
        }
    }

    private fun currentVolumeFraction(): Float {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun setVolumeFraction(fraction: Float) {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (fraction * max).toInt().coerceIn(0, max), 0)
    }

    private fun currentBrightness(): Float {
        val set = window.attributes.screenBrightness
        if (set >= 0f) return set
        return try {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (_: Exception) {
            0.5f
        }
    }

    private fun setBrightness(level: Float) {
        val attributes = window.attributes
        attributes.screenBrightness = level
        window.attributes = attributes
    }

    // ---- Skipping ---------------------------------------------------------------------------------------

    /** One tap on the left (-1) or right (+1) third. Taps within the window add up; one seek is issued when they stop. */
    private fun skipTap(side: Int) {
        if (!seekable) { showFeedback("Can't seek in this video"); return }
        if (skipActive && side != skipSide) commitSkipNow() // changing direction ends the previous run
        if (!skipActive) { skipBase = positionMs; skipActive = true }
        skipSide = side
        val total = skipAccumulator.tap(side, SystemClock.uptimeMillis(), SKIP_MS)
        skipTotal = total
        tapFeedback.text = (if (total >= 0) "+" else "−") + (abs(total) / 1000) + " s"
        (tapFeedback.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or (if (side < 0) Gravity.START else Gravity.END)
            marginStart = if (side < 0) dp(56) + safeLeft else 0
            marginEnd = if (side > 0) dp(56) + safeRight else 0
        }
        tapFeedback.requestLayout()
        tapFeedback.visibility = View.VISIBLE
        handler.removeCallbacks(hideTapFeedback)
        handler.removeCallbacks(commitSkip)
        handler.postDelayed(commitSkip, 650)
    }

    private fun commitSkipNow() {
        if (!skipActive) return
        val target = VideoLogic.clampPosition(skipBase + skipTotal, durationMs)
        positionMs = target
        engine.seekTo(target)
        renderProgress()
        skipActive = false
        skipTotal = 0
        skipAccumulator.reset()
        handler.postDelayed(hideTapFeedback, 250)
        scheduleAutoHide()
    }

    private fun skipBy(deltaMs: Long, announce: Boolean = true) {
        if (!seekable) return
        val target = VideoLogic.clampPosition(positionMs + deltaMs, durationMs)
        positionMs = target
        engine.seekTo(target)
        renderProgress()
        if (announce) showFeedback((if (deltaMs >= 0) "+" else "−") + (abs(deltaMs) / 1000) + " s")
        scheduleAutoHide()
    }

    // ---- Seek preview ------------------------------------------------------------------------------------

    private fun showSeekPreview(ms: Long) {
        previewCard.visibility = View.VISIBLE
        previewTime.text = VideoLogic.formatTime(ms)
        if (thumbDisabled || videoW <= 0) { previewImage.visibility = View.GONE; return }
        requestThumb(ms)
    }

    private fun hideSeekPreview() {
        previewCard.visibility = View.GONE
        thumbWanted = -1
    }

    /** Best effort: reads a frame near [ms] on a worker thread; where a provider can't be read this way the preview is just the time. */
    private fun requestThumb(ms: Long) {
        thumbWanted = ms
        if (!thumbBusy.compareAndSet(false, true)) return
        val source = uri
        thumbExecutor.execute {
            try {
                while (true) {
                    val want = thumbWanted
                    if (want < 0) break
                    if (retrieverUri != source) {
                        runCatching { retriever?.release() }
                        retriever = MediaMetadataRetriever().also { it.setDataSource(this@VideoViewerActivity, source) }
                        retrieverUri = source
                    }
                    val ratio = if (videoH > 0) (videoW.toFloat() * (if (sarDen > 0 && sarNum > 0) sarNum.toFloat() / sarDen else 1f) / videoH).coerceIn(0.5f, 2.4f) else 1.78f
                    val h = 180
                    val w = (h * ratio).toInt().coerceIn(90, 432)
                    val bmp: Bitmap? = retriever?.getScaledFrameAtTime(want * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
                    handler.post {
                        // A newer position (or the end of the drag) has superseded this frame: do not show a stale picture.
                        if (thumbWanted == want && previewCard.visibility == View.VISIBLE && bmp != null) {
                            previewImage.setImageBitmap(bmp)
                            previewImage.visibility = View.VISIBLE
                            val lp = previewImage.layoutParams
                            lp.width = dp(160); lp.height = (dp(160) / ratio).toInt().coerceIn(dp(60), dp(140))
                            previewImage.layoutParams = lp
                        }
                    }
                    if (thumbWanted == want) break
                }
            } catch (_: Throwable) {
                thumbDisabled = true
                handler.post { previewImage.visibility = View.GONE }
            } finally {
                thumbBusy.set(false)
            }
        }
    }

    // ---- Engine events -----------------------------------------------------------------------------------

    private fun handleState(newState: VlcEngine.State) {
        if (newState != state) { state = newState; stateSince = SystemClock.uptimeMillis() }
        val loading = newState == VlcEngine.State.OPENING || newState == VlcEngine.State.BUFFERING
        loadingBox.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) {
            loadingLabel.text = if (newState == VlcEngine.State.OPENING) "Opening…" else "Buffering…"
            loadingAction.visibility = View.GONE
        }
        if (this.loading != loading) { this.loading = loading; applyChromeVisibility() }
        val playing = newState == VlcEngine.State.PLAYING
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = if (playing) "Pause" else "Play"
        frame.keepScreenOn = playing || loading
        when (newState) {
            VlcEngine.State.PLAYING -> {
                errorPanel.visibility = View.GONE
                applyPlaybackPrefs()
                scheduleAutoHide()
            }
            VlcEngine.State.PAUSED -> if (!inPip() && !locked) { controlsVisible = true; applyChromeVisibility(); handler.removeCallbacks(autoHide) }
            VlcEngine.State.ENDED -> {
                ViewerStateStore.saveMediaPosition(this, uri, 0L)
                if (queueIndex < queue.size - 1) {
                    showFeedback("Next: " + (FileTypeDetector.getFileName(this, queue[queueIndex + 1]) ?: "video"))
                    handler.postDelayed({ if (state == VlcEngine.State.ENDED) stepQueue(1) }, 900)
                } else if (!inPip() && !locked) {
                    controlsVisible = true; applyChromeVisibility(); handler.removeCallbacks(autoHide)
                }
            }
            VlcEngine.State.ERROR -> {
                loadingBox.visibility = View.GONE
                errorText.text = "This video can't be played here.\n\nThe format or codec may be unsupported, the file may be damaged, or the app that provided it may not allow it to be read."
                errorPanel.visibility = View.VISIBLE
                setControlsVisible(true)
            }
            else -> Unit
        }
        updatePipParams()
    }

    /** Speed, subtitle delay and aspect are per-video choices that only take hold once the video outputs exist. */
    private fun applyPlaybackPrefs() {
        if (prefsApplied) return
        if (state != VlcEngine.State.PLAYING && videoW <= 0) return
        prefsApplied = true
        engine.setRate(ViewerStateStore.videoSpeed(this, uri))
        engine.setAspect(aspect)
        if (subtitleDelayMs != 0L) engine.setSubtitleDelayMs(subtitleDelayMs)
    }

    private fun renderProgress() {
        if (!scrubbing) {
            seekBar.max = durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            seekBar.progress = positionMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            positionLabel.text = VideoLogic.formatTime(positionMs)
        }
        durationLabel.text = if (durationMs <= 0) "–:––" else if (showRemaining) "−" + VideoLogic.formatTime((durationMs - positionMs).coerceAtLeast(0)) else VideoLogic.formatTime(durationMs)
    }

    private fun tick() {
        val elapsed = SystemClock.uptimeMillis() - stateSince
        if ((state == VlcEngine.State.OPENING || state == VlcEngine.State.BUFFERING) && elapsed > SLOW_LOAD_MS) {
            loadingLabel.text = if (state == VlcEngine.State.OPENING) "Still opening… this file may be large or slow to read." else "Still buffering…"
            loadingAction.visibility = View.VISIBLE
        }
        persistPosition(force = false)
    }

    private fun persistPosition(force: Boolean) {
        if (!opened) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < 2_000L) return
        val at = engine.time().takeIf { it > 0 } ?: positionMs
        ViewerStateStore.saveMediaPosition(this, uri, VideoLogic.resumePointToStore(at, durationMs, state == VlcEngine.State.ENDED))
        lastSaveAt = now
    }

    // ---- Playback control ---------------------------------------------------------------------------------

    private fun togglePlay() {
        when {
            state == VlcEngine.State.ERROR -> reopenCurrent()
            engine.isPlaying() -> engine.pause()
            else -> engine.play()
        }
        scheduleAutoHide()
    }

    private fun startCurrent(resume: Boolean) {
        positionMs = 0; durationMs = 0; videoW = 0; videoH = 0
        prefsApplied = false
        skipActive = false; skipTotal = 0; skipAccumulator.reset()
        handler.removeCallbacks(commitSkip)
        thumbDisabled = false
        subtitleDelayMs = ViewerStateStore.videoSubtitleDelay(this, uri)
        aspect = VideoLogic.AspectMode.of(ViewerStateStore.videoResizeMode(this, uri))
        errorPanel.visibility = View.GONE
        renderProgress()
        val raw = if (resume) ViewerStateStore.mediaPosition(this, uri) else 0L
        engine.open(uri, raw)
        opened = true
        if (raw >= 5_000) showResumeHint(raw)
    }

    private fun reopenCurrent() {
        val at = engine.time().coerceAtLeast(positionMs)
        startCurrent(resume = false)
        if (at > 0) engine.seekTo(at)
    }

    private fun showResumeHint(ms: Long) {
        (resumeHint.findViewWithTag<TextView>("resumeText")).text = "Resumed at ${VideoLogic.formatTime(ms)}"
        resumeHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideResumeHint)
        handler.postDelayed(hideResumeHint, 5000)
    }

    private fun stepQueue(delta: Int) {
        val target = queueIndex + delta
        if (target !in queue.indices) return
        persistPosition(force = true)
        queueIndex = target
        uri = queue[queueIndex]
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Video"
        toolbar.title = fileName
        toolbar.subtitle = subtitleLine()
        sheet.dismiss()
        startCurrent(resume = true)
    }

    // ---- Settings sheet ------------------------------------------------------------------------------------

    private fun openSheetAt(page: SheetPanel.Page) {
        if (locked) return
        setControlsVisible(true)
        handler.removeCallbacks(autoHide)
        sheet.show(page)
    }

    private fun openSettings() = openSheetAt(rootPage())

    private fun openSubtitles() = openSheetAt(subtitlePage())

    /** The one place for every playback option, so the picture stays free of toolbars. */
    private fun rootPage() = SheetPanel.Page("Playback settings") {
        buildList {
            add(SheetPanel.Item.Action(R.drawable.ic_speed, "Playback speed", VideoLogic.formatSpeed(engine.rate())) { sheet.push(speedPage()) })
            add(SheetPanel.Item.Action(R.drawable.ic_subtitles, "Subtitles", subtitleSummary()) { sheet.push(subtitlePage()) })
            // An audio track row only helps when there is more than one to choose from.
            if (engine.audioTracks().count { it.id != -1 } > 1) add(SheetPanel.Item.Action(R.drawable.ic_audio, "Audio track", audioSummary()) { sheet.push(audioPage()) })
            add(SheetPanel.Item.Action(R.drawable.ic_aspect, "Aspect ratio", aspect.label.substringBefore(" (")) { sheet.push(aspectPage()) })
            add(SheetPanel.Item.Action(R.drawable.ic_rotate, "Screen orientation", orientationLabel(orientationState)) { sheet.push(orientationPage()) })
            if (pipAvailable()) add(SheetPanel.Item.Action(R.drawable.ic_pip, "Picture in picture", "Keep watching in a small window") { enterPip() })
            add(SheetPanel.Item.Action(R.drawable.ic_lock, "Lock controls", "Ignore touches until unlocked") { setLocked(true) })
        }
    }

    private fun speedPage() = SheetPanel.Page("Playback speed") {
        val current = engine.rate()
        VideoLogic.SPEEDS.map { s ->
            SheetPanel.Item.Choice(VideoLogic.formatSpeed(s) + if (s == 1f) "  (normal)" else "", abs(s - current) < 0.01f) {
                engine.setRate(s)
                ViewerStateStore.saveVideoSpeed(this, uri, s)
                sheet.pop()
            }
        }
    }

    private fun audioPage() = SheetPanel.Page("Audio track") {
        val tracks = engine.audioTracks().filter { it.id != -1 }
        if (tracks.isEmpty()) listOf(SheetPanel.Item.Note("This video has no separate audio tracks to choose from."))
        else {
            val current = engine.currentAudioTrack()
            tracks.map { t -> SheetPanel.Item.Choice(t.name, t.id == current) { engine.selectAudioTrack(t.id); sheet.pop() } }
        }
    }

    private fun aspectPage() = SheetPanel.Page("Aspect ratio") {
        // Fit keeps the true proportions; Fill crops the edges to cover the screen. Stretching distorts, so it is not offered.
        VideoLogic.AspectMode.values().map { m ->
            SheetPanel.Item.Choice(m.label, m == aspect) {
                aspect = m
                engine.setAspect(m)
                ViewerStateStore.saveVideoResizeMode(this, uri, m.ordinal)
                sheet.pop()
            }
        }
    }

    private fun orientationLabel(mode: Int) = when (mode) { 1 -> "Landscape"; 2 -> "Portrait"; else -> "Auto-rotate" }

    private fun orientationPage() = SheetPanel.Page("Screen orientation") {
        (0..2).map { m -> SheetPanel.Item.Choice(orientationLabel(m), m == orientationState) { setOrientation(m); sheet.pop() } }
    }

    private fun subtitleSummary(): String {
        val tracks = engine.subtitleTracks().filter { it.id != -1 }
        val current = engine.currentSubtitleTrack()
        return tracks.firstOrNull { it.id == current }?.name ?: if (tracks.isEmpty()) "None" else "Off"
    }

    private fun audioSummary(): String {
        val tracks = engine.audioTracks().filter { it.id != -1 }
        if (tracks.size <= 1) return tracks.firstOrNull()?.name ?: "Default"
        val current = engine.currentAudioTrack()
        return tracks.firstOrNull { it.id == current }?.name ?: "Default"
    }

    private fun subtitlePage() = SheetPanel.Page("Subtitles") {
        val out = ArrayList<SheetPanel.Item>()
        val tracks = engine.subtitleTracks().filter { it.id != -1 }
        val current = engine.currentSubtitleTrack()
        out += SheetPanel.Item.Choice("Off", current == -1 || tracks.none { it.id == current }) { engine.selectSubtitleTrack(-1); sheet.refresh() }
        for (t in tracks) out += SheetPanel.Item.Choice(t.name, t.id == current) { engine.selectSubtitleTrack(t.id); sheet.refresh() }
        if (tracks.isEmpty()) out += SheetPanel.Item.Note("No subtitles are inside this video. You can add a subtitle file below.")
        out += SheetPanel.Item.Heading("Add subtitles")
        out += SheetPanel.Item.Action(R.drawable.ic_subtitles, "Load subtitle file…") { subtitlePicker.launch(arrayOf("*/*")) }
        out += SheetPanel.Item.Action(R.drawable.ic_folder_open, "Find a match in a folder…") { subtitleFolderPicker.launch(null) }
        out += SheetPanel.Item.Note("Android only lets this app see files you pick. To match by name, choose the folder that holds the video and its subtitles.")
        out += SheetPanel.Item.Heading("Timing")
        out += SheetPanel.Item.Stepper(
            "Subtitle delay", { VideoLogic.formatDelay(subtitleDelayMs) },
            { setSubtitleDelay(subtitleDelayMs - 100) }, { setSubtitleDelay(subtitleDelayMs + 100) }, { setSubtitleDelay(0) }
        )
        out
    }

    private fun setSubtitleDelay(ms: Long) {
        subtitleDelayMs = VideoLogic.clampDelay(ms)
        engine.setSubtitleDelayMs(subtitleDelayMs)
        ViewerStateStore.saveVideoSubtitleDelay(this, uri, subtitleDelayMs)
    }

    // ---- Subtitle files ------------------------------------------------------------------------------------

    private fun subtitleCacheDir(): File = File(cacheDir, "subtitles").also { it.mkdirs() }

    private fun pruneSubtitleCache() {
        Thread {
            runCatching {
                val files = subtitleCacheDir().listFiles()?.sortedByDescending { it.lastModified() } ?: return@runCatching
                files.drop(20).forEach { it.delete() }
            }
        }.start()
    }

    /** Copies a picked subtitle into the cache (LibVLC needs a plain local file) and adds it to the playing video. */
    private fun loadSubtitleFrom(source: Uri, displayName: String?) {
        val name = displayName ?: FileTypeDetector.getFileName(this, source) ?: "subtitle.srt"
        val ext = FileTypeDetector.extensionOf(name).lowercase().takeIf { it in VideoLogic.SUBTITLE_EXTENSIONS } ?: "srt"
        Thread {
            val target = File(subtitleCacheDir(), "s${System.nanoTime()}.$ext")
            val ok = try {
                contentResolver.openInputStream(source)?.use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_SUBTITLE_BYTES) throw java.io.IOException("subtitle file too large")
                            out.write(buf, 0, n)
                        }
                    }
                    true
                } ?: false
            } catch (_: Exception) { target.delete(); false }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ok) {
                    engine.addSubtitle(Uri.fromFile(target))
                    if (subtitleDelayMs != 0L) engine.setSubtitleDelayMs(subtitleDelayMs)
                    Toast.makeText(this, "Subtitles added: $name", Toast.LENGTH_SHORT).show()
                    sheet.refresh()
                } else {
                    Toast.makeText(this, "Couldn't read that subtitle file", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Lists the picked folder and loads the subtitle whose name best matches the video (see [VideoLogic.matchSubtitles]). */
    private fun matchSubtitleInFolder(tree: Uri) {
        val video = fileName
        Thread {
            val entries = ArrayList<Pair<String, Uri>>()
            try {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                    while (c.moveToNext() && entries.size < 5000) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        entries.add(name to DocumentsContract.buildDocumentUriUsingTree(tree, id))
                    }
                }
            } catch (_: Exception) {}
            val matches = VideoLogic.matchSubtitles(video, entries.map { it.first })
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                when {
                    matches.isEmpty() -> Toast.makeText(this, "No subtitle named like “$video” in that folder", Toast.LENGTH_LONG).show()
                    matches.size == 1 || matches[0].score >= 100 -> {
                        val best = matches[0]
                        entries.firstOrNull { it.first == best.name }?.let { loadSubtitleFrom(it.second, best.name) }
                    }
                    else -> sheet.push(SheetPanel.Page("Choose subtitles") {
                        matches.map { m ->
                            SheetPanel.Item.Action(R.drawable.ic_subtitles, m.name, m.label) {
                                sheet.pop()
                                entries.firstOrNull { it.first == m.name }?.let { loadSubtitleFrom(it.second, m.name) }
                            }
                        }
                    })
                }
            }
        }.start()
    }

    // ---- Details ---------------------------------------------------------------------------------------------

    private fun playbackDetails(): String {
        val lines = mutableListOf<String>()
        if (durationMs > 0) lines += "Duration\n${VideoLogic.formatTime(durationMs)}"
        engine.videoSize()?.let { (w, h, fps) ->
            if (w > 0) lines += "Video\n$w × $h" + if (fps > 0f) " · ${"%.2f".format(java.util.Locale.ROOT, fps)} fps" else ""
        }
        val audio = engine.audioTracks().count { it.id != -1 }
        val subs = engine.subtitleTracks().count { it.id != -1 }
        lines += "Tracks\n$audio audio, $subs subtitle"
        lines += "Engine\nLibVLC (video) · Media3 (music)"
        return lines.joinToString("\n\n")
    }

    // ---- Orientation -----------------------------------------------------------------------------------------

    private fun applyOrientation(mode: Int) {
        requestedOrientation = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun setOrientation(mode: Int) {
        orientationState = mode
        applyOrientation(mode)
        ViewerStateStore.saveVideoOrientation(this, mode)
        showFeedback(orientationLabel(mode))
    }

    // ---- Keyboard / media keys -------------------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (sheet.isShowing || locked) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { engine.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { engine.pause(); return true }
            KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { skipBy(-SKIP_MS); return true }
            KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { skipBy(SKIP_MS); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_N -> { stepQueue(1); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_P -> { stepQueue(-1); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- Picture in picture ----------------------------------------------------------------------------------

    private fun pipAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun inPip(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode

    private fun enterPip() {
        if (!pipAvailable()) {
            Toast.makeText(this, "Picture-in-picture isn't available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            sheet.dismiss()
            setControlsVisible(false)
            enterPictureInPictureMode(buildPipParams())
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't enter picture-in-picture", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        VideoLogic.pipRatio(videoW, videoH, sarNum, sarDen)?.let { (n, d) -> builder.setAspectRatio(Rational(n, d)) }
        // Tells the system where the picture sits on screen, so the window shrinks into the corner from the picture itself.
        pipSourceRect()?.let { builder.setSourceRectHint(it) }
        builder.setActions(pipActions())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(engine.isPlaying() && !locked)
            builder.setSeamlessResizeEnabled(false)
        }
        return builder.build()
    }

    /** The part of the screen the picture occupies: the video view, narrowed to the picture itself while it is letterboxed. */
    private fun pipSourceRect(): android.graphics.Rect? {
        if (!::videoLayout.isInitialized) return null
        val box = android.graphics.Rect()
        if (!videoLayout.getGlobalVisibleRect(box) || box.isEmpty) return null
        val ratio = VideoLogic.pipRatio(videoW, videoH, sarNum, sarDen)
        if (ratio == null || aspect != VideoLogic.AspectMode.FIT) return box
        val target = ratio.first.toFloat() / ratio.second
        val boxRatio = box.width().toFloat() / box.height()
        val w = if (target > boxRatio) box.width() else (box.height() * target).toInt()
        val h = if (target > boxRatio) (box.width() / target).toInt() else box.height()
        if (w <= 0 || h <= 0) return box
        val left = box.centerX() - w / 2
        val top = box.centerY() - h / 2
        return android.graphics.Rect(left, top, left + w, top + h)
    }

    private fun updatePipParams() {
        if (!::engine.isInitialized || !pipAvailable()) return
        runCatching { setPictureInPictureParams(buildPipParams()) }
    }

    private fun pipActions(): List<RemoteAction> {
        val playing = engine.isPlaying()
        fun action(icon: Int, title: String, control: Int): RemoteAction {
            val intent = Intent(ACTION_PIP_CONTROL).setPackage(packageName).putExtra(EXTRA_CONTROL, control)
            val pending = PendingIntent.getBroadcast(this, control, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return RemoteAction(Icon.createWithResource(this, icon), title, title, pending)
        }
        return listOf(
            action(R.drawable.ic_rew10, "Back 10 seconds", CONTROL_REWIND),
            action(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", CONTROL_PLAY_PAUSE),
            action(R.drawable.ic_ff10, "Forward 10 seconds", CONTROL_FORWARD)
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ enters PiP by itself (auto-enter). Earlier versions need this hint.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && engine.isPlaying() && pipAvailable() && !locked) enterPip()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            sheet.dismiss()
            for (chrome in listOf(topBar, bottomBar, centerRow)) setShown(chrome, false, false)
            feedback.visibility = View.GONE
            tapFeedback.visibility = View.GONE
            previewCard.visibility = View.GONE
            resumeHint.visibility = View.GONE
            lockHint.visibility = View.GONE
            if (!pipReceiverRegistered) {
                ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP_CONTROL), ContextCompat.RECEIVER_NOT_EXPORTED)
                pipReceiverRegistered = true
            }
        } else {
            unregisterPipReceiver()
            // Back from the small window: full screen again, and the controls in a predictable state (shown, then they fade).
            enterPlayerImmersive()
            setControlsVisible(true)
        }
    }

    private fun unregisterPipReceiver() {
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipReceiver) }
            pipReceiverRegistered = false
        }
    }

    // ---- Lifecycle -------------------------------------------------------------------------------------------

    override fun onStart() {
        super.onStart()
        started = true
        engine.attach(videoLayout)
        if (!opened) startCurrent(resume = true)
        else if (wasPlayingBeforeStop && !inPip()) engine.play()
        wasPlayingBeforeStop = false
    }

    override fun onStop() {
        persistPosition(force = true)
        val closedFromPip = inPip()
        wasPlayingBeforeStop = engine.isPlaying() && !closedFromPip
        engine.pause()
        engine.detach()
        started = false
        super.onStop()
        // The PiP window's close button stops the activity while it is still in PiP mode.
        if (closedFromPip) finishAndRemoveTask()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterPipReceiver()
        if (::engine.isInitialized) {
            persistPosition(force = true)
            // Releasing LibVLC can take a moment; do it off the main thread so closing the window is instant.
            val e = engine
            Thread({ e.release() }, "vlc-release").start()
        }
        thumbExecutor.execute { runCatching { retriever?.release() }; retriever = null }
        thumbExecutor.shutdown()
        super.onDestroy()
    }
}

/** A slim vertical level meter (volume / brightness): rounded track, accent fill rising from the bottom, icon underneath. */
private class LevelBar(context: Context, iconRes: Int) : View(context) {
    private var level = 0f
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC1C1C1E.toInt() }
    private val rail = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = UvPalette.from(context).accent }
    private val icon = ViewerUi.icon(context, iconRes, 0xFFFFFFFF.toInt())

    fun setLevel(value: Float) { level = value.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, w / 2f, w / 2f, bg)
        val left = w * 0.36f; val right = w * 0.64f
        val railTop = w * 0.34f; val railBottom = h - w * 0.95f
        val radius = (right - left) / 2f
        canvas.drawRoundRect(left, railTop, right, railBottom, radius, radius, rail)
        val top = railBottom - (railBottom - railTop) * level
        canvas.drawRoundRect(left, top, right, railBottom, radius, radius, fill)
        icon?.let {
            val size = (w * 0.5f).toInt()
            val x = ((w - size) / 2).toInt(); val y = (h - w * 0.78f).toInt()
            it.setBounds(x, y, x + size, y + size)
            it.draw(canvas)
        }
    }
}
