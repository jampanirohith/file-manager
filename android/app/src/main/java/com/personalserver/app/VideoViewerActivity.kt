package com.personalserver.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.content.Intent
import android.content.IntentFilter
import com.personalserver.app.fm.AppServices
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
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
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
import com.personalserver.app.hub.Diag
import com.personalserver.app.video.VideoLogic
import com.personalserver.app.video.VlcEngine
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
        private const val ACTION_PIP_CONTROL = "com.personalserver.app.PIP_CONTROL"
        private const val EXTRA_CONTROL = "control"
        private const val CONTROL_REWIND = 1
        private const val CONTROL_PLAY_PAUSE = 2
        private const val CONTROL_FORWARD = 3
        /** Controls fade out this long after the last touch while playing; paused playback keeps them up. */
        private const val AUTO_HIDE_MS = 2400L
        private const val CHROME_FADE_MS = 160L
        private const val SKIP_MS = 10_000L
        private const val SLOW_LOAD_MS = 8_000L
        /** A video that has not produced a single picture or sound after this long is reported as a problem, never left spinning. */
        private const val GIVE_UP_MS = 30_000L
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
    private lateinit var chrome: VideoChrome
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
    /** When the current video was asked to open, and whether it has played at all yet: the open watchdog's clock. */
    private var openRequestedAt = SystemClock.uptimeMillis()
    private var everPlayed = false
    private var gaveUp = false
    private var arrangedW = -1
    private var arrangedH = -1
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
    /** Repeat: off, all videos of the queue, or this one. Remembered for videos in general. */
    private var loopMode = VideoLogic.LoopMode.OFF

    /** A-B repeat: marked from the "More" part of the settings sheet or the small pill that appears once A is marked. */
    private val abLoop = VideoLogic.AbLoop()
    private lateinit var abPill: TextView

    /** The speed to go back to when a finger held on the picture (2× speed) lifts; null when not holding. */
    private var holdRestoreRate: Float? = null

    /** The player's own volume in percent: 100 is normal, up to 200 when the volume was swiped past the phone's maximum. */
    private var boostPercent = 100

    /** Set when the videos came from a saved playlist; shown beside the position in the queue. */
    private var playlistName: String? = null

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
            handler.postDelayed(this, if (abLoop.state == VideoLogic.AbLoop.State.ACTIVE) 100L else 500L)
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
        override fun onTracksChanged() { sheet.refreshSoon() }
    }

    /**
     * The picture is on black, so the controls are light-on-dark here whatever the app's appearance is (as in VLC). The mode is set before
     * the base context is attached: setting it later (in onCreate) makes AppCompat recreate the screen, and on the light appearance it
     * would do so again and again.
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        delegate.localNightMode = androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val first = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        val (items, index) = ViewerRouter.collectionOf(intent)
        queue = if (items.isEmpty()) listOf(first) else items
        queueIndex = index.coerceIn(0, queue.size - 1)
        playlistName = intent.getStringExtra(com.personalserver.app.playlist.PlaylistPlayer.EXTRA_PLAYLIST_NAME)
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
        chrome.setOrientation(orientationState)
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
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 26)
            setPadding(dp(24), dp(22), dp(24), dp(22))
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

        // Controls, laid out like VLC: a fade from black at the top (back, name, menu) and at the bottom (seek bar, then one
        // row of flat icons: lock, previous / back / play / forward / next, settings). Nothing boxes the picture in.
        toolbar = ViewerUi.toolbar(
            this, fileName, ViewerUtils.isDarkTheme(this),
            subtitle = subtitleLine(),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, uri, fileName) },
            onInfo = { ViewerUtils.showFileInfo(this, uri, playbackDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName)) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, uri, fileName) },
            transparent = true
        )
        chrome = VideoChrome(this, toolbar, queue.size, VideoChrome.Callbacks(
            onPlayPause = { togglePlay() },
            onSkip = { skipBy(it) },
            onPrevious = { if (queueIndex > 0) stepQueue(-1) else showFeedback("This is the first video") },
            onNext = { if (queueIndex < queue.size - 1) stepQueue(1) else showFeedback("This is the last video") },
            onLock = { setLocked(true) },
            onOrientation = { setOrientation(VideoLogic.nextOrientation(orientationState)) },
            onLoop = { setLoopMode(VideoLogic.LoopMode.next(loopMode, queue.size)) },
            onAspect = { setAspect(VideoLogic.nextAspect(aspect)) },
            onSettings = { openSettings() },
            onToggleRemaining = { showRemaining = !showRemaining; renderProgress() },
            onScrubStart = { scrubbing = true; handler.removeCallbacks(autoHide) },
            onScrub = { ms -> positionLabel.text = VideoLogic.formatTime(ms); showSeekPreview(ms) },
            onScrubEnd = { ms ->
                scrubbing = false
                hideSeekPreview()
                val target = VideoLogic.clampPosition(ms, durationMs)
                positionMs = target
                engine.seekTo(target)
                scheduleAutoHide()
            }
        ))
        topBar = chrome.topBar
        bottomBar = chrome.bottomBar
        seekBar = chrome.seekBar
        positionLabel = chrome.positionLabel
        durationLabel = chrome.durationLabel
        playButton = chrome.playButton
        rewButton = chrome.rewButton
        ffButton = chrome.ffButton
        chrome.setQueuePosition(queueIndex, queue.size)
        loopMode = VideoLogic.LoopMode.effective(VideoLogic.LoopMode.of(ViewerStateStore.videoLoop(this)), queue.size)
        chrome.setLoop(loopMode)
        chrome.setAspect(aspect)
        chrome.setOrientation(orientationState)
        frame.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        frame.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // The transport row follows the window: previous / next only for a collection, back / forward 10 s where there is room.
        // Arranged after the layout pass, and only when the size changed: changing a button's visibility inside the pass is what logged
        // "requestLayout() improperly called".
        frame.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l; val h = b - t
            if (w != arrangedW || h != arrangedH) { arrangedW = w; arrangedH = h; frame.post { chrome.arrange(w, h) } }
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
        frame.addView(previewCard, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(150) })

        // Feedback toasts: the volume / brightness / scrub readout, and the skip readout beside the tapped edge.
        feedback = TextView(this).apply {
            textSize = 20f
            setTextColor(ViewerUtils.FOREGROUND)
            gravity = Gravity.CENTER
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 22)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            visibility = View.GONE
        }
        frame.addView(feedback, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(88) })
        tapFeedback = TextView(this).apply {
            textSize = 18f
            setTextColor(ViewerUtils.FOREGROUND)
            gravity = Gravity.CENTER
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 40)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            visibility = View.GONE
        }
        frame.addView(tapFeedback, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(56) })

        // A-B repeat: a small pill that shows the loop and finishes it with one tap (mark B, or turn the loop off).
        abPill = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ViewerUtils.FOREGROUND)
            background = ViewerUi.overlayBackground(this@VideoViewerActivity, 20)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            setOnClickListener { abPillTapped() }
        }
        frame.addView(abPill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(88); marginEnd = dp(16) })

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
        frame.addView(resumeHint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(140) })

        // Unlock affordance, shown briefly while the controls are locked.
        lockHint = ViewerUi.iconButton(this, R.drawable.ic_unlock, "Unlock controls", 52, 24) { setLocked(false) }.apply {
            background = ViewerUi.ripple(this@VideoViewerActivity, ViewerUi.glassDisc(this@VideoViewerActivity), 26)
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

    private fun subtitleLine(): String {
        val base = ViewerUtils.subtitleFor(this, uri, fileName)
        val list = playlistName?.let { "$it · " }.orEmpty()
        return if (queue.size > 1) "$list${queueIndex + 1} of ${queue.size} · $base" else base
    }

    /**
     * Shows or hides the controls as one group. They float over the picture (nothing is re-laid out, so the video never
     * jumps) and fade in and out together.
     */
    private fun applyChromeVisibility(animate: Boolean = true) {
        val show = controlsVisible && !locked && !inPip()
        val fade = animate && !inPip()
        setShown(topBar, show, fade, -dp(10).toFloat())
        setShown(bottomBar, show, fade, dp(10).toFloat())
    }

    /** Fades [view] and, when [driftPx] is set, lets it glide a few dp towards its edge while it hides and back as it returns. */
    private fun setShown(view: View, show: Boolean, animate: Boolean, driftPx: Float = 0f) {
        val wasShown = view.visibility == View.VISIBLE
        ViewerUi.fade(view, show, animate, CHROME_FADE_MS)
        if (driftPx == 0f) return
        if (!animate) { view.translationY = 0f; return }
        if (!show && !wasShown) return
        if (show && !wasShown) view.translationY = driftPx
        view.animate().translationY(if (show) 0f else driftPx)
    }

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
        lp(feedback).topMargin = dp(88) + t
        lp(abPill).topMargin = dp(88) + t
        lp(abPill).marginEnd = dp(16) + r
        lp(previewCard).bottomMargin = dp(150) + b
        lp(resumeHint).bottomMargin = dp(150) + b
        val tl = lp(tapFeedback)
        if (tl.gravity and Gravity.START == Gravity.START) tl.marginStart = dp(56) + l else tl.marginEnd = dp(56) + r
        errorPanel.setPadding(dp(32) + l, dp(32) + t, dp(32) + r, dp(32) + b)
        for (v in listOf(volumeBar, brightnessBar, lockHint, feedback, abPill, previewCard, resumeHint, tapFeedback, errorPanel)) v.requestLayout()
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

            override fun onLongPress(e: MotionEvent) {
                // Press and hold: play at twice the speed for as long as the finger stays down (the touch-up below restores it).
                if (locked || mode != 0 || !engine.isPlaying()) return
                beginHoldSpeed()
            }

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
                        2 -> VideoLogic.VolumeBoost.level(currentVolumeFraction(), boostPercent)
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
                        level = VideoLogic.VolumeBoost.drag(level, distanceY / height)
                        setVolumeLevel(level)
                        showLevel(volumeBar, level)
                        showFeedback("Volume " + VideoLogic.VolumeBoost.percent(level) + "%")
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
                endHoldSpeed()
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

    /** Sets volume for a level from 0 to 2: the phone's own volume up to 1, then the player amplifies up to 200%. */
    private fun setVolumeLevel(level: Float) {
        val split = VideoLogic.VolumeBoost.split(level)
        setVolumeFraction(split.system)
        if (split.percent != boostPercent) {
            boostPercent = split.percent
            engine.setVolumePercent(boostPercent)
        }
        volumeBar.setBoosted(boostPercent > 100)
    }

    /** The phone's volume buttons take the boost back down first, so pressing "volume down" always makes it quieter. */
    private fun lowerBoostWithKey(): Boolean {
        if (boostPercent <= 100) return false
        val next = (boostPercent - 10).coerceAtLeast(100)
        val level = VideoLogic.VolumeBoost.level(1f, next)
        setVolumeLevel(level)
        showLevel(volumeBar, level)
        showFeedback("Volume $next%")
        return true
    }

    private fun beginHoldSpeed() {
        if (holdRestoreRate != null) return
        val before = engine.rate()
        holdRestoreRate = before
        engine.setRate(VideoLogic.holdSpeed(before))
        feedback.text = VideoLogic.formatSpeed(VideoLogic.holdSpeed(before)) + " speed"
        feedback.visibility = View.VISIBLE
        handler.removeCallbacks(hideFeedback)
        handler.removeCallbacks(autoHide)
        feedback.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun endHoldSpeed() {
        val back = holdRestoreRate ?: return
        holdRestoreRate = null
        engine.setRate(back)
        feedback.visibility = View.GONE
        scheduleAutoHide()
    }

    // ---- A-B repeat -----------------------------------------------------------------------------------------

    private fun currentPosition(): Long = engine.time().takeIf { it >= 0 } ?: positionMs

    /** What the "A–B repeat" row does: mark A, then B, then switch the loop off. */
    private fun abStep() {
        when (abLoop.state) {
            VideoLogic.AbLoop.State.OFF -> {
                abLoop.setA(currentPosition())
                showFeedback("A marked at " + VideoLogic.formatTime(abLoop.a) + ". Play to where it should end.")
            }
            VideoLogic.AbLoop.State.A_SET -> markB()
            VideoLogic.AbLoop.State.ACTIVE -> { abLoop.clear(); showFeedback("A–B repeat off") }
        }
        updateAbPill()
    }

    private fun markB() {
        val at = minOf(currentPosition(), abLoop.latestB(durationMs))
        if (abLoop.setB(at)) showFeedback("Repeating " + abLoop.summary())
        else showFeedback("B must be a little after A")
    }

    private fun abPillTapped() {
        when (abLoop.state) {
            VideoLogic.AbLoop.State.A_SET -> markB()
            VideoLogic.AbLoop.State.ACTIVE -> { abLoop.clear(); showFeedback("A–B repeat off") }
            VideoLogic.AbLoop.State.OFF -> Unit
        }
        updateAbPill()
    }

    private fun updateAbPill() {
        if (!::abPill.isInitialized) return
        abPill.text = when (abLoop.state) {
            VideoLogic.AbLoop.State.OFF -> ""
            VideoLogic.AbLoop.State.A_SET -> "A " + VideoLogic.formatTime(abLoop.a) + "  ·  tap to mark B"
            VideoLogic.AbLoop.State.ACTIVE -> "A–B " + VideoLogic.formatTime(abLoop.a) + " to " + VideoLogic.formatTime(abLoop.b) + "  ·  tap to stop"
        }
        abPill.visibility = if (abLoop.state == VideoLogic.AbLoop.State.OFF) View.GONE else View.VISIBLE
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
        chrome.setPlaying(playing)
        frame.keepScreenOn = playing || loading
        when (newState) {
            VlcEngine.State.PLAYING -> {
                everPlayed = true; gaveUp = false
                errorPanel.visibility = View.GONE
                applyPlaybackPrefs()
                scheduleAutoHide()
            }
            VlcEngine.State.PAUSED -> if (!inPip() && !locked) { controlsVisible = true; applyChromeVisibility(); handler.removeCallbacks(autoHide) }
            VlcEngine.State.ENDED -> {
                ViewerStateStore.saveMediaPosition(this, uri, 0L)
                when (VideoLogic.afterEnd(loopMode, queueIndex, queue.size)) {
                    VideoLogic.AfterEnd.RESTART -> {
                        // Repeat this video: open it again from the start (what VLC does too), without waiting for a tap.
                        handler.post { if (state == VlcEngine.State.ENDED && !isFinishing) startCurrent(resume = false) }
                    }
                    VideoLogic.AfterEnd.NEXT -> {
                        showFeedback("Next: " + (FileTypeDetector.getFileName(this, queue[queueIndex + 1]) ?: "video"))
                        handler.postDelayed({ if (state == VlcEngine.State.ENDED) stepQueue(1) }, 900)
                    }
                    VideoLogic.AfterEnd.FIRST -> {
                        showFeedback("Repeating from the first video")
                        handler.postDelayed({ if (state == VlcEngine.State.ENDED) stepQueue(-queueIndex) }, 900)
                    }
                    VideoLogic.AfterEnd.STOP -> if (!inPip() && !locked) {
                        controlsVisible = true; applyChromeVisibility(); handler.removeCallbacks(autoHide)
                    }
                }
            }
            VlcEngine.State.ERROR -> {
                loadingBox.visibility = View.GONE
                errorText.text = errorMessage()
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
        if (boostPercent != 100) engine.setVolumePercent(boostPercent)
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

    /** What to tell the person when playback failed: a video from another device needs a different hint than a local file. */
    private fun errorMessage(): String {
        val fromAnotherDevice = uri.scheme == "http" && uri.host == "127.0.0.1"
        return when {
            fromAnotherDevice && gaveUp -> "This video comes from another device and didn't start.\n\nMake sure both devices are on the same Wi-Fi and Personal Server is open on the other one, then tap play to try again."
            fromAnotherDevice -> "This video couldn't be read from the other device.\n\nMake sure both devices are on the same Wi-Fi and Personal Server is open on the other one, then tap play to try again."
            gaveUp -> "This video didn't start within ${GIVE_UP_MS / 1000} seconds.\n\nThe file may be damaged, very slow to read, or provided by an app that doesn't let it be read. You can open it with another app."
            else -> "This video can't be played here.\n\nThe format or codec may be unsupported, the file may be damaged, or the app that provided it may not allow it to be read."
        }
    }

    private fun tick() {
        val elapsed = SystemClock.uptimeMillis() - stateSince
        if (!everPlayed && !gaveUp && (state == VlcEngine.State.OPENING || state == VlcEngine.State.BUFFERING) &&
            SystemClock.uptimeMillis() - openRequestedAt > GIVE_UP_MS) {
            gaveUp = true
            Diag.log("video", "gave up after ${GIVE_UP_MS / 1000} s without a picture: ${uri.scheme}")
            engine.fail()
            return
        }
        if ((state == VlcEngine.State.OPENING || state == VlcEngine.State.BUFFERING) && elapsed > SLOW_LOAD_MS) {
            loadingLabel.text = if (state == VlcEngine.State.OPENING) "Still opening… this file may be large or slow to read." else "Still buffering…"
            loadingAction.visibility = View.VISIBLE
        }
        checkAbLoop()
        persistPosition(force = false)
    }

    /** Jumps back to A once playback reaches B. Checked ten times a second while a loop is running, so it lands close to B. */
    private fun checkAbLoop() {
        if (abLoop.state != VideoLogic.AbLoop.State.ACTIVE || !seekable || state != VlcEngine.State.PLAYING) return
        val target = abLoop.jumpTarget(engine.time(), SystemClock.uptimeMillis())
        if (target >= 0) engine.seekTo(target)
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
        endHoldSpeed()
        abLoop.clear(); updateAbPill()
        skipActive = false; skipTotal = 0; skipAccumulator.reset()
        handler.removeCallbacks(commitSkip)
        thumbDisabled = false
        subtitleDelayMs = ViewerStateStore.videoSubtitleDelay(this, uri)
        aspect = VideoLogic.AspectMode.of(ViewerStateStore.videoResizeMode(this, uri))
        chrome.setAspect(aspect)
        errorPanel.visibility = View.GONE
        openRequestedAt = SystemClock.uptimeMillis(); everPlayed = false; gaveUp = false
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
        chrome.setQueuePosition(queueIndex, queue.size)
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


    /** The one place for every playback option, so the picture stays free of toolbars. */
    private fun rootPage() = SheetPanel.Page("Playback settings") {
        buildList {
            add(SheetPanel.Item.Heading("Playback"))
            add(SheetPanel.Item.Action(R.drawable.ic_speed, "Playback speed", VideoLogic.formatSpeed(engine.rate()), chevron = true) { sheet.push(speedPage()) })
            add(SheetPanel.Item.Action(if (loopMode == VideoLogic.LoopMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat, "Repeat", loopMode.label, chevron = true) { sheet.push(repeatPage()) })
            add(SheetPanel.Item.Action(R.drawable.ic_repeat, "A–B repeat", abLoop.summary(), detail = abDetail()) { abStep(); sheet.dismiss() })
            add(SheetPanel.Item.Heading("Picture"))
            add(SheetPanel.Item.Action(R.drawable.ic_aspect, "Fit or fill", aspect.label.substringBefore(" ("), chevron = true) { sheet.push(aspectPage()) })
            if (orientationLockWorks()) add(SheetPanel.Item.Action(R.drawable.ic_rotate, "Screen orientation", orientationLabel(orientationState), chevron = true) { sheet.push(orientationPage()) })
            if (pipAvailable()) add(SheetPanel.Item.Action(R.drawable.ic_pip, "Picture in picture", detail = null) { enterPip() })
            add(SheetPanel.Item.Heading("Subtitles and sound"))
            add(SheetPanel.Item.Action(R.drawable.ic_subtitles, "Subtitles", subtitleSummary(), chevron = true) { sheet.push(subtitlePage()) })
            // An audio track row only helps when there is more than one to choose from.
            if (engine.audioTracks().count { it.id != -1 } > 1) add(SheetPanel.Item.Action(R.drawable.ic_audio, "Audio track", audioSummary(), chevron = true) { sheet.push(audioPage()) })
            add(SheetPanel.Item.Heading("More"))
            add(SheetPanel.Item.Action(R.drawable.ic_lock, "Lock controls") { setLocked(true) })
            add(SheetPanel.Item.Action(R.drawable.ic_list, "Queue", if (queue.size > 1) "${queueIndex + 1} of ${queue.size}" else "Only this video", chevron = true, enabled = queue.size > 1) { sheet.push(queuePage()) })
            add(SheetPanel.Item.Action(R.drawable.ic_queue_add, "Save the queue as a playlist", detail = if (queue.size > 1) "${queue.size} videos" else "This video") { saveQueueAsPlaylist() })
            add(SheetPanel.Item.Action(R.drawable.ic_video, "Playlists", detail = null) { sheet.dismiss(); startActivity(Intent(this@VideoViewerActivity, com.personalserver.app.playlist.PlaylistsActivity::class.java)) })
        }
    }

    private fun abDetail(): String = when (abLoop.state) {
        VideoLogic.AbLoop.State.OFF -> "Mark A, then B"
        VideoLogic.AbLoop.State.A_SET -> "Mark B"
        VideoLogic.AbLoop.State.ACTIVE -> "Tap to stop"
    }

    /** A short name for a queue entry without asking its provider (a long queue would make the sheet slow to open). */
    private fun queueName(index: Int): String {
        if (index == queueIndex) return fileName
        val last = queue[index].lastPathSegment.orEmpty()
        return last.substringAfterLast('/').substringAfterLast(':').ifBlank { "Video ${index + 1}" }
    }

    private fun queuePage() = SheetPanel.Page("Queue") {
        queue.indices.map { i ->
            SheetPanel.Item.Choice(queueName(i), i == queueIndex) {
                if (i != queueIndex) stepQueue(i - queueIndex) else sheet.pop()
            }
        }
    }

    private fun saveQueueAsPlaylist() {
        com.personalserver.app.playlist.PlaylistDialogs.askName(this, playlistName ?: "My videos") { name ->
            val entries = queue.indices.map { i -> com.personalserver.app.playlist.PlaylistEntry(queue[i].toString(), queueName(i)) }
            AppServices.get(this).playlists.put(
                com.personalserver.app.playlist.Playlist(java.util.UUID.randomUUID().toString(), name, com.personalserver.app.playlist.MediaKind.VIDEO, entries)
            )
            Toast.makeText(this, "Saved the playlist \"$name\"", Toast.LENGTH_SHORT).show()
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
        if (tracks.isEmpty()) listOf(SheetPanel.Item.Note("No other audio tracks."))
        else {
            val current = engine.currentAudioTrack()
            tracks.map { t -> SheetPanel.Item.Choice(t.name, t.id == current) { engine.selectAudioTrack(t.id); sheet.pop() } }
        }
    }

    private fun aspectPage() = SheetPanel.Page("Fit or fill") {
        // Fit keeps the true proportions; Fill crops the edges to cover the screen. Stretching distorts, so it is not offered.
        VideoLogic.AspectMode.values().map { m ->
            SheetPanel.Item.Choice(m.label, m == aspect) {
                setAspect(m)
                sheet.pop()
            }
        }
    }

    private fun setAspect(m: VideoLogic.AspectMode) {
        aspect = m
        engine.setAspect(m)
        ViewerStateStore.saveVideoResizeMode(this, uri, m.ordinal)
        chrome.setAspect(m)
        showFeedback(if (m == VideoLogic.AspectMode.FIT) "Fit to screen" else "Fill the screen")
    }

    private fun setLoopMode(m: VideoLogic.LoopMode) {
        loopMode = m
        ViewerStateStore.saveVideoLoop(this, m.ordinal)
        chrome.setLoop(m)
        showFeedback("Repeat: " + m.label)
    }

    private fun repeatPage() = SheetPanel.Page("Repeat") {
        val modes = if (queue.size > 1) VideoLogic.LoopMode.values().toList() else listOf(VideoLogic.LoopMode.OFF, VideoLogic.LoopMode.ONE)
        modes.map { m -> SheetPanel.Item.Choice(m.label, m == loopMode) { setLoopMode(m); sheet.pop() } }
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
        if (tracks.isEmpty()) out += SheetPanel.Item.Note("No subtitles in this video.")
        out += SheetPanel.Item.Heading("Add subtitles")
        out += SheetPanel.Item.Action(R.drawable.ic_subtitles, "Load subtitle file…") { subtitlePicker.launch(arrayOf("*/*")) }
        out += SheetPanel.Item.Action(R.drawable.ic_folder_open, "Find a match in a folder…") { subtitleFolderPicker.launch(null) }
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
                            SheetPanel.Item.Action(R.drawable.ic_subtitles, m.name, detail = m.label) {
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

    /** False on a tablet running Android 16 or later, where the system ignores orientation requests (see [VideoLogic.orientationLockWorks]). */
    private fun orientationLockWorks() = VideoLogic.orientationLockWorks(resources.configuration.smallestScreenWidthDp, Build.VERSION.SDK_INT)

    private fun applyOrientation(mode: Int) {
        if (!orientationLockWorks()) return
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
        chrome.setOrientation(mode)
        showFeedback(orientationLabel(mode))
    }

    // ---- Keyboard / media keys -------------------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && lowerBoostWithKey()) return true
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
            for (bar in listOf(topBar, bottomBar)) setShown(bar, false, false)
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
        endHoldSpeed()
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
    private val palette = UvPalette.from(context)
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.glassFloat }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.glassStrokeRaised
        strokeWidth = ViewerUtils.dp(context, 1).coerceAtLeast(1).toFloat()
    }
    private val rail = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = UvPalette.from(context).accent }
    private val boostColor = 0xFFFFB74D.toInt() // amber: the sound is past 100%
    private val normalColor = UvPalette.from(context).accent
    private val icon = ViewerUi.icon(context, iconRes, 0xFFFFFFFF.toInt())

    /** [value] runs from 0 to 2: past 1 the bar stays full and changes colour, because the sound is being amplified. */
    fun setLevel(value: Float) {
        val v = value.coerceIn(0f, 2f)
        level = v.coerceAtMost(1f)
        setBoosted(v > 1f)
    }

    fun setBoosted(on: Boolean) {
        val color = if (on) boostColor else normalColor
        if (fill.color != color) { fill.color = color; invalidate() } else invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, w / 2f, w / 2f, bg)
        val half = edge.strokeWidth / 2f
        canvas.drawRoundRect(half, half, w - half, h - half, w / 2f, w / 2f, edge)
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
