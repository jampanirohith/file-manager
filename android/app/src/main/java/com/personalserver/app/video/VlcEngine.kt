package com.personalserver.app.video

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The only class that touches LibVLC. It owns one LibVLC instance and one MediaPlayer per video window, opens the video
 * through the content resolver's file descriptor (nothing is ever loaded into memory, and non-file providers work),
 * handles audio focus and headphone unplugging, and reports everything to the UI as plain callbacks on the main thread.
 *
 * LibVLC is the real video engine; Media3 stays the music engine. Controls are driven from here, never from Media3 UI.
 */
class VlcEngine(private val context: Context, private val callbacks: Callbacks) {

    enum class State { IDLE, OPENING, BUFFERING, PLAYING, PAUSED, ENDED, ERROR }

    class Track(val id: Int, val name: String)

    interface Callbacks {
        fun onState(state: State)
        fun onTime(ms: Long)
        fun onLength(ms: Long)
        fun onSeekable(seekable: Boolean)
        fun onBuffering(percent: Float)
        fun onVideoSize(width: Int, height: Int, sarNum: Int, sarDen: Int)
        fun onTracksChanged()
    }

    private val main = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var layout: VLCVideoLayout? = null
    private var descriptor: AssetFileDescriptor? = null
    @Volatile private var released = false
    @Volatile private var openGeneration = 0
    private val sourceOpenExecutor = Executors.newCachedThreadPool { r -> Thread(r, "uv-video-source-open").apply { isDaemon = true } }

    var state: State = State.IDLE
        private set

    // audio focus ---------------------------------------------------------------------------------------------------
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var resumeAfterFocusLoss = false
    private var noisyRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { pause() }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.setVolume(100)
                if (resumeAfterFocusLoss) { resumeAfterFocusLoss = false; player?.play() }
            }
            AudioManager.AUDIOFOCUS_LOSS -> { resumeAfterFocusLoss = false; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { if (isPlaying()) { resumeAfterFocusLoss = true; pause() } }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.setVolume(35)
        }
    }

    // lifecycle -------------------------------------------------------------------------------------------------------

    /** Creates the engine and attaches it to [videoLayout]. Safe to call again after [detach] with a new layout. */
    fun attach(videoLayout: VLCVideoLayout) {
        if (released) return
        if (libVlc == null) {
            val options = ArrayList<String>()
            options.add("--audio-time-stretch")   // keep pitch when the speed changes
            options.add("--no-sub-autodetect-file") // sibling subtitle files are only used through an explicit choice
            val vlc = LibVLC(context.applicationContext, options)
            libVlc = vlc
            val mp = MediaPlayer(vlc)
            mp.setEventListener(MediaPlayer.EventListener { event -> handle(event) })
            player = mp
        }
        layout = videoLayout
        player?.attachViews(videoLayout, null, true, false)
    }

    /** Releases the rendering surface but keeps playing audio-less state intact (used when the window is torn down). */
    fun detach() {
        player?.detachViews()
        layout = null
    }

    fun open(uri: Uri, startMs: Long) {
        if (released) return
        val mp = player ?: return
        val vlc = libVlc ?: return
        val generation = ++openGeneration
        closeDescriptor()
        setState(State.OPENING)

        // Opening a SAF/cloud provider descriptor can block for a noticeable time. Never do that on the UI thread.
        // LibVLC itself streams the media; we deliberately do not copy a large video into memory or cache first.
        try {
            sourceOpenExecutor.execute {
                var afd: AssetFileDescriptor? = null
                try {
                    afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
                } catch (_: Exception) {
                    // Fall back to VLC's URI handler below if this provider has no descriptor API.
                }
                main.post {
                    if (released || generation != openGeneration) {
                        runCatching { afd?.close() }
                        return@post
                    }
                    val media = try {
                        if (afd != null) {
                            descriptor = afd
                            Media(vlc, afd!!)
                        } else {
                            // Some providers cannot expose an AssetFileDescriptor; let VLC resolve the URI directly.
                            Media(vlc, uri)
                        }
                    } catch (_: Exception) {
                        runCatching { afd?.close() }
                        descriptor = null
                        setState(State.ERROR)
                        return@post
                    }
                    try {
                        if (startMs > 0) media.addOption(":start-time=" + String.format(Locale.ROOT, "%.3f", startMs / 1000.0))
                        mp.setMedia(media)
                        media.release() // the player holds its own reference
                        play()
                    } catch (_: Exception) {
                        runCatching { media.release() }
                        closeDescriptor()
                        setState(State.ERROR)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            if (!released && generation == openGeneration) setState(State.ERROR)
        }
    }

    /**
     * Gives up on what is being opened: a pending open is cancelled and the engine reports [State.ERROR]. The player is stopped on a
     * worker thread, because stopping it can wait for a source that never answers and the screen must stay responsive.
     */
    fun fail() {
        if (released) return
        openGeneration++
        val mp = player
        try { sourceOpenExecutor.execute { try { mp?.stop() } catch (_: Exception) { } } } catch (_: java.util.concurrent.RejectedExecutionException) { }
        closeDescriptor()
        setState(State.ERROR)
    }

    fun play() {
        val mp = player ?: return
        if (state == State.ENDED) { mp.stop() }
        if (requestFocus()) mp.play() else mp.play() // a refused focus request still plays (muted-call situations); the user is in control
        registerNoisy()
    }

    fun pause() {
        player?.pause()
    }

    fun isPlaying(): Boolean = player?.isPlaying() == true

    fun seekTo(ms: Long) {
        player?.setTime(ms.coerceAtLeast(0))
    }

    fun time(): Long = player?.getTime() ?: 0L
    fun length(): Long = player?.getLength() ?: 0L
    fun isSeekable(): Boolean = player?.isSeekable() == true

    fun setRate(rate: Float) { player?.setRate(rate) }
    /** The player's own volume: 100 is normal, up to 200 amplifies (the phone's media volume is separate). */
    fun setVolumePercent(percent: Int) { player?.setVolume(percent.coerceIn(0, 200)) }
    fun rate(): Float = player?.getRate() ?: 1f

    fun audioTracks(): List<Track> = (player?.getAudioTracks() ?: emptyArray()).map { Track(it.id, it.name ?: "Track ${it.id}") }
    fun currentAudioTrack(): Int = player?.getAudioTrack() ?: -1
    fun selectAudioTrack(id: Int) { player?.setAudioTrack(id) }

    fun subtitleTracks(): List<Track> = (player?.getSpuTracks() ?: emptyArray()).map { Track(it.id, it.name ?: "Subtitle ${it.id}") }
    fun currentSubtitleTrack(): Int = player?.getSpuTrack() ?: -1
    fun selectSubtitleTrack(id: Int) { player?.setSpuTrack(id) }

    /** [file] must be a local file (the viewer copies picked subtitles into its cache first). */
    fun addSubtitle(file: Uri) { player?.addSlave(IMedia.Slave.Type.Subtitle, file, true) }

    /** LibVLC takes microseconds; positive delays show subtitles later. */
    fun setSubtitleDelayMs(ms: Long) { player?.setSpuDelay(ms * 1000L) }

    fun setAspect(mode: VideoLogic.AspectMode) {
        val type = when (mode) {
            VideoLogic.AspectMode.FIT -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
            VideoLogic.AspectMode.FILL_CROP -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
        }
        player?.setVideoScale(type)
    }

    /** Codec-level facts for the "More details" sheet. */
    fun videoSize(): Triple<Int, Int, Float>? {
        val v = player?.getCurrentVideoTrack() ?: return null
        val fps = if (v.frameRateDen > 0) v.frameRateNum.toFloat() / v.frameRateDen else 0f
        return Triple(v.width, v.height, fps)
    }

    fun release() {
        if (released) return
        released = true
        openGeneration++
        sourceOpenExecutor.shutdownNow()
        // Do not clear the main queue: a queued source-open callback owns an AssetFileDescriptor and must
        // run once so it can notice released=true and close that descriptor. Other posted callbacks self-guard.
        unregisterNoisy()
        abandonFocus()
        val mp = player
        val vlc = libVlc
        player = null
        libVlc = null
        try { mp?.setEventListener(null) } catch (_: Exception) {}
        try { mp?.stop() } catch (_: Exception) {}
        try { mp?.detachViews() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
        try { vlc?.release() } catch (_: Exception) {}
        closeDescriptor()
    }

    // internals -----------------------------------------------------------------------------------------------------

    private fun closeDescriptor() {
        try { descriptor?.close() } catch (_: Exception) {}
        descriptor = null
    }

    private fun setState(s: State) {
        if (state == s) return
        state = s
        callbacks.onState(s)
    }

    private fun handle(event: MediaPlayer.Event) {
        if (released) return
        val run = Runnable {
            if (!released) when (event.type) {
                MediaPlayer.Event.Opening -> setState(State.OPENING)
                MediaPlayer.Event.Buffering -> {
                    val pct = event.getBuffering()
                    callbacks.onBuffering(pct)
                    if (pct < 100f && state != State.PAUSED && state != State.ENDED) setState(State.BUFFERING)
                    else if (pct >= 100f && state == State.BUFFERING) setState(if (isPlaying()) State.PLAYING else State.PAUSED)
                }
                MediaPlayer.Event.Playing -> setState(State.PLAYING)
                MediaPlayer.Event.Paused -> setState(State.PAUSED)
                MediaPlayer.Event.Stopped -> if (state != State.ENDED && state != State.ERROR) setState(State.PAUSED)
                MediaPlayer.Event.EndReached -> setState(State.ENDED)
                MediaPlayer.Event.EncounteredError -> setState(State.ERROR)
                MediaPlayer.Event.TimeChanged -> callbacks.onTime(event.getTimeChanged())
                MediaPlayer.Event.LengthChanged -> callbacks.onLength(event.getLengthChanged())
                MediaPlayer.Event.SeekableChanged -> callbacks.onSeekable(event.getSeekable())
                MediaPlayer.Event.Vout -> reportVideo()
                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> {
                    reportVideo()
                    callbacks.onTracksChanged()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }

    private fun reportVideo() {
        val v = player?.getCurrentVideoTrack() ?: return
        if (v.width > 0 && v.height > 0) callbacks.onVideoSize(v.width, v.height, v.sarNum, v.sarDen)
    }

    private fun requestFocus(): Boolean {
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(focusListener, main)
            .build().also { focusRequest = it }
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        try { context.unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        noisyRegistered = false
    }
}
