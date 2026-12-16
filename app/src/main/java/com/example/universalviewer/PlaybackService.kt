package com.example.universalviewer

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.example.universalviewer.util.SleepTimer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@UnstableApi
class PlaybackService : MediaSessionService() {

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private val stateHandler = Handler(Looper.getMainLooper())

    // The sleep timer lives here, not in the music screen, so it still fires after the screen is closed.
    private val sleep = SleepTimer()
    private val sleepTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val now = SystemClock.elapsedRealtime()
            if (sleep.mode != SleepTimer.Mode.TIMED) return
            if (sleep.due(now)) { fireSleep(); return }
            p.volume = sleep.fadeVolume(now)
            val left = sleep.remainingMs(now)
            stateHandler.postDelayed(this, if (left <= SleepTimer.FADE_MS) 250L else minOf(left - SleepTimer.FADE_MS, 1_000L).coerceAtLeast(250L))
        }
    }
    private val stateSaver = object : Runnable {
        override fun run() {
            saveCurrentPosition()
            stateHandler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()

        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 250, 1_000)
            .build()

        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            // Without this the player never requests audio focus: calls, other apps and videos would play over it.
            .setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .build()
            .apply {
                setHandleAudioBecomingNoisy(true)
                addListener(object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        // "End of this track": ExoPlayer pauses at the end of the item, which is the moment the timer is spent.
                        if (sleep.mode == SleepTimer.Mode.END_OF_TRACK &&
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) clearSleep()
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) = saveCurrentPosition()
                    override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = saveCurrentPosition()
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) saveCurrentPosition()
                    }
                })
            }

        player = exoPlayer

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId("universal_viewer_playback")
                .setChannelName(R.string.playback_notification_channel)
                .build()
        )

        mediaSession = MediaSession.Builder(this, exoPlayer).setCallback(SessionCallback()).build()
        stateHandler.post(stateSaver)
    }

    private inner class SessionCallback : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(SleepTimer.ACTION_SET, Bundle.EMPTY))
                .add(SessionCommand(SleepTimer.ACTION_QUERY, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands).build()
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                                     customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                SleepTimer.ACTION_SET -> setSleep(args.getInt(SleepTimer.KEY_MINUTES, 0))
                SleepTimer.ACTION_QUERY -> {}
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, sleepState()))
        }
    }

    private fun sleepState(): Bundle = Bundle().apply {
        val now = SystemClock.elapsedRealtime()
        putString(SleepTimer.KEY_MODE, sleep.mode.name)
        putLong(SleepTimer.KEY_REMAINING, sleep.remainingMs(now))
    }

    /** minutes > 0: pause after that long; -1: pause at the end of the current track; 0: cancel. */
    private fun setSleep(minutes: Int) {
        clearSleep()
        val p = player ?: return
        when {
            minutes > 0 -> {
                sleep.startTimed(minutes, SystemClock.elapsedRealtime())
                stateHandler.post(sleepTick)
            }
            minutes < 0 -> {
                sleep.startEndOfTrack()
                p.pauseAtEndOfMediaItems = true
            }
        }
    }

    private fun clearSleep() {
        sleep.cancel()
        stateHandler.removeCallbacks(sleepTick)
        player?.let { it.volume = 1f; it.pauseAtEndOfMediaItems = false }
    }

    private fun fireSleep() {
        player?.pause()
        clearSleep()
        saveCurrentPosition()
    }

    private fun saveCurrentPosition() {
        val currentPlayer = player ?: return
        val uri: Uri = currentPlayer.currentMediaItem?.localConfiguration?.uri ?: return
        ViewerStateStore.saveMediaPosition(this, uri, currentPlayer.currentPosition.coerceAtLeast(0L))
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        saveCurrentPosition()
        if (player?.playWhenReady != true) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        saveCurrentPosition()
        stateHandler.removeCallbacks(stateSaver)
        stateHandler.removeCallbacks(sleepTick)
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
