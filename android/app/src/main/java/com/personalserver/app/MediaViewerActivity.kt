package com.personalserver.app

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.personalserver.app.fm.AppServices
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.abs

/**
 * Music player. Playback runs in [PlaybackService] (Media3 MediaSessionService) so it continues in the
 * background with a notification and lock-screen / headset controls.
 *
 * There is one active session and one audio-focus owner: opening another song in another window
 * replaces what is playing. Each song still keeps its own saved position. Video lives in
 * [VideoViewerActivity] with its own player.
 */
@UnstableApi
class MediaViewerActivity : AppCompatActivity() {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private lateinit var content: FrameLayout
    private lateinit var uri: Uri
    private lateinit var fileName: String
    /** The songs of a playlist or a shared group, in order, and where in them this window started (one song when there is no group). */
    private var queueUris: List<Uri> = emptyList()
    private var queueStart = 0
    private var playlistName: String? = null
    private var seekBar: SeekBar? = null
    private var positionLabel: TextView? = null
    private var durationLabel: TextView? = null
    private var playButton: ImageButton? = null
    private var shuffleButton: ImageButton? = null
    private var repeatButton: ImageButton? = null
    private var artIsPlaceholder = true
    private var titleView: TextView? = null
    private var artistView: TextView? = null
    private var artView: ImageView? = null
    private var audioUiShown = true
    private var lastPositionSaveAt = 0L
    private var userSeeking = false
    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    private val queuePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked ->
        if (picked.isNotEmpty()) controller?.addMediaItems(picked.map { MediaItem.fromUri(it) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.installFinishOnBack(this)
        uri = ViewerUtils.incomingUri(intent) ?: run { finish(); return }
        fileName = FileTypeDetector.getFileName(this, uri) ?: "Audio"
        ViewerRouter.collectionOf(intent).let { (group, at) -> if (group.size > 1) { queueUris = group; queueStart = at; uri = group[at] } }
        playlistName = intent.getStringExtra(com.personalserver.app.playlist.PlaylistPlayer.EXTRA_PLAYLIST_NAME)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9001)
        }

        ViewerUi.edgeToEdge(this)
        val root = ViewerUi.root(this, true)
        ViewerUi.padForSystemBars(root)
        val toolbar = ViewerUi.toolbar(
            this, fileName, true,
            subtitle = ViewerUtils.subtitleFor(this, uri, fileName),
            onBack = { BackPolicy.up(this) },
            onShare = { ViewerUtils.share(this, nowUri(), nowName()) },
            onInfo = { ViewerUtils.showFileInfo(this, nowUri(), trackDetails()) },
            onOpenWith = { ViewerUtils.openWithAnotherApp(this, nowUri(), FileTypeDetector.mimeForName(nowName())) },
            onSaveToDownloads = { ViewerUtils.saveToDownloads(this, nowUri(), nowName()) },
            // Evaluated each time the menu opens, so the speed row always shows the speed in effect.
            menuProvider = {
                listOf(
                    MenuAction("speed", "Playback speed", R.drawable.ic_speed, subtitle = formatSpeed(controller?.playbackParameters?.speed ?: 1f)) { showSpeedDialog() },
                    MenuAction("sleep", "Sleep timer", R.drawable.ic_timer) { showSleepDialog() },
                    MenuAction("more", "More…", R.drawable.ic_more) { showMore() },
                    // Stopping also empties the queue (the music bar of the Music screen goes away with the music) and closes this screen: there is nothing left to control.
                    MenuAction("stop", "Stop playback", R.drawable.ic_pause, destructive = true) { controller?.let { it.stop(); it.clearMediaItems() }; finish() }
                )
            }
        )
        root.addView(toolbar, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this, 56)))
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        buildAudioUi()
        connectToService()
        handler.post(progressRunnable)
    }

    private fun dp(value: Int): Int = ViewerUtils.dp(this, value)

    /** Large artwork, left-aligned title, one white play disc. */
    private fun buildAudioUi() {
        // Sized from this window (floating, split or rotated), not the screen. In a wide, short window the artwork sits beside the
        // controls instead of above them, so nothing has to scroll.
        val cfg = resources.configuration
        val wDp = cfg.screenWidthDp.coerceAtLeast(240)
        val hDp = cfg.screenHeightDp.coerceAtLeast(240)
        val landscape = wDp >= 480 && wDp > hDp * 1.1f
        val artDp = if (landscape) minOf(hDp - 96, (wDp * 0.38f).toInt(), 340).coerceAtLeast(140)
        else minOf(wDp - 48, (hDp * 0.42f).toInt(), 340).coerceAtLeast(160)
        val column = dp(artDp)
        val panelWidth = if (landscape) dp(minOf(wDp - artDp - 96, 440).coerceAtLeast(240)) else column
        val outer = LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(24))
        }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        artView = ImageView(this).apply {
            background = ViewerUi.glassBackground(this@MediaViewerActivity, 28, raised = true)
            clipToOutline = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(column / 3, column / 3, column / 3, column / 3)
            setImageDrawable(ViewerUi.icon(this@MediaViewerActivity, R.drawable.ic_music, ViewerUtils.TERTIARY))
        }
        artIsPlaceholder = true
        outer.addView(artView, LinearLayout.LayoutParams(column, column))

        titleView = TextView(this).apply {
            text = fileName
            textSize = 22f
            typeface = com.personalserver.app.UvFont.medium
            setTextColor(ViewerUtils.FOREGROUND)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        panel.addView(titleView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (landscape) 0 else dp(24) })
        artistView = TextView(this).apply {
            textSize = 15f
            setTextColor(ViewerUtils.SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        panel.addView(artistView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        seekBar = SeekBar(this).apply { ViewerUi.styleSeekBar(this); contentDescription = "Seek" }
        panel.addView(seekBar, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(16) })
        val info = LinearLayout(this).apply { setPadding(dp(16), 0, dp(16), 0) }
        positionLabel = label("0:00")
        durationLabel = label("0:00").apply { gravity = Gravity.END }
        info.addView(positionLabel, LinearLayout.LayoutParams(0, -2, 1f))
        info.addView(durationLabel, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(info, LinearLayout.LayoutParams(-1, -2))

        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        shuffleButton = ViewerUi.iconButton(this, R.drawable.ic_shuffle, "Shuffle", 48, 24, ViewerUtils.SECONDARY) {
            controller?.shuffleModeEnabled = !(controller?.shuffleModeEnabled ?: false)
        }
        controls.addView(shuffleButton)
        addFlexibleSpacer(controls)
        controls.addView(ViewerUi.iconButton(this, R.drawable.ic_prev, "Previous") { controller?.seekToPrevious() })
        addFlexibleSpacer(controls)
        val play = ViewerUi.filledRoundButton(this, R.drawable.ic_play, "Play or pause", sizeDp = 68, iconDp = 30) { togglePlay() }
        playButton = play
        controls.addView(play)
        addFlexibleSpacer(controls)
        controls.addView(ViewerUi.iconButton(this, R.drawable.ic_next, "Next") { controller?.seekToNext() })
        addFlexibleSpacer(controls)
        repeatButton = ViewerUi.iconButton(this, R.drawable.ic_repeat, "Repeat", 48, 24, ViewerUtils.SECONDARY) { cycleRepeatMode() }
        controls.addView(repeatButton)
        panel.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        outer.addView(panel, LinearLayout.LayoutParams(panelWidth, -2).apply { if (landscape) marginStart = dp(32) })

        seekBar?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) positionLabel?.text = formatTime(progress.toLong())
            }
            override fun onStartTrackingTouch(bar: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(bar: SeekBar?) {
                userSeeking = false
                controller?.seekTo((bar?.progress ?: 0).toLong())
            }
        })
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(outer, ViewGroup.LayoutParams(-1, -2))
        }
        content.addView(scroll, ViewGroup.LayoutParams(-1, -1))
    }

    private fun cycleRepeatMode() {
        val c = controller ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        updateModeButtons()
    }

    private fun updateModeButtons() {
        val c = controller ?: return
        shuffleButton?.apply {
            imageTintList = ColorStateList.valueOf(if (c.shuffleModeEnabled) ViewerUtils.ACCENT else ViewerUtils.SECONDARY)
            contentDescription = if (c.shuffleModeEnabled) "Shuffle on" else "Shuffle off"
        }
        repeatButton?.apply {
            contentDescription = when (c.repeatMode) {
                Player.REPEAT_MODE_ONE -> "Repeat one"
                Player.REPEAT_MODE_ALL -> "Repeat all"
                else -> "Repeat off"
            }
            setImageResource(if (c.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
            imageTintList = ColorStateList.valueOf(if (c.repeatMode == Player.REPEAT_MODE_OFF) ViewerUtils.SECONDARY else ViewerUtils.ACCENT)
        }
    }

    private fun connectToService() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            try {
                val connected = controllerFuture?.get() ?: return@addListener
                controller = connected
                connected.addListener(playerListener)
                val existing = connected.currentMediaItem?.localConfiguration?.uri
                if (queueUris.size > 1) {
                    // A playlist: this window hands the whole list to the player, starting at the chosen song. Coming back to a window whose
                    // list is already playing leaves it alone.
                    if (!sameQueue(connected)) {
                        val resumeAt = ViewerStateStore.mediaPosition(this, queueUris[queueStart])
                        connected.setMediaItems(queueUris.map { MediaItem.fromUri(it) }, queueStart, resumeAt)
                        connected.prepare()
                        connected.play()
                    }
                } else if (existing != uri) {
                    // Another song may be playing from another window; this one takes over the session.
                    val resumeAt = ViewerStateStore.mediaPosition(this, uri)
                    connected.setMediaItem(MediaItem.fromUri(uri), resumeAt)
                    connected.prepare()
                    connected.play()
                }
                updateMetadata()
                updateModeButtons()
                updatePlayButton()
            } catch (e: Exception) {
                audioUiShown = false
                content.removeAllViews()
                content.addView(
                    ViewerUi.errorScreen(this, "Couldn't start the music player. Close this screen and open the file again.") {
                        ViewerUtils.openWithAnotherApp(this, uri, FileTypeDetector.mimeForName(fileName))
                    },
                    ViewGroup.LayoutParams(-1, -1)
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun sameQueue(c: MediaController): Boolean {
        if (c.mediaItemCount != queueUris.size) return false
        for (i in queueUris.indices) if (c.getMediaItemAt(i).localConfiguration?.uri != queueUris[i]) return false
        return true
    }

    /** The song that is playing now (or the one this window was opened with, before the player answers). */
    private fun nowUri(): Uri = controller?.currentMediaItem?.localConfiguration?.uri ?: uri
    private fun nowName(): String = FileTypeDetector.getFileName(this, nowUri()) ?: fileName

    /** More: the queue (jump to a song) and playlists (save the queue, open the Playlists screen). */
    private fun showMore() {
        val c = controller
        val count = c?.mediaItemCount ?: 0
        ViewerUi.showOptionsDialog(
            this, "More",
            listOf(
                ViewerUi.OptionRow("Queue", if (count > 1) "$count songs" else null, R.drawable.ic_list) { showQueue() },
                ViewerUi.OptionRow("Add files to queue", null, R.drawable.ic_queue_add) { queuePicker.launch(arrayOf("audio/*")) },
                ViewerUi.OptionRow("Save the queue as a playlist", if (count > 0) "$count songs" else null, R.drawable.ic_queue_add) { saveQueue() },
                ViewerUi.OptionRow("Playlists", null, R.drawable.ic_music) { startActivity(Intent(this, com.personalserver.app.playlist.PlaylistsActivity::class.java)) }
            )
        )
    }

    private fun queueItems(): List<Pair<Uri, String>> {
        val c = controller ?: return emptyList()
        return (0 until c.mediaItemCount).mapNotNull { i ->
            val item = c.getMediaItemAt(i)
            val u = item.localConfiguration?.uri ?: return@mapNotNull null
            u to ((item.mediaMetadata.title?.toString()) ?: FileTypeDetector.getFileName(this, u) ?: "Song ${i + 1}")
        }
    }

    private fun showQueue() {
        val c = controller ?: return
        val items = queueItems()
        if (items.isEmpty()) return
        ViewerUi.showChoiceDialog(this, "Queue", items.map { ViewerUi.ChoiceOption(it.second, R.drawable.ic_music) }, c.currentMediaItemIndex) { i ->
            c.seekToDefaultPosition(i); c.play()
        }
    }

    private fun saveQueue() {
        val items = queueItems()
        if (items.isEmpty()) { Toast.makeText(this, "Nothing is playing", Toast.LENGTH_SHORT).show(); return }
        com.personalserver.app.playlist.PlaylistDialogs.askName(this, playlistName ?: "My music") { name ->
            val entries = items.map { (u, title) -> com.personalserver.app.playlist.PlaylistEntry(u.toString(), title) }
            AppServices.get(this).playlists.put(com.personalserver.app.playlist.Playlist(java.util.UUID.randomUUID().toString(), name, com.personalserver.app.playlist.MediaKind.AUDIO, entries))
            Toast.makeText(this, "Saved the playlist \"$name\"", Toast.LENGTH_SHORT).show()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updatePlayButton()
        override fun onPlaybackStateChanged(playbackState: Int) {
            updateProgress()
            updateMetadata()
            updatePlayButton()
        }
        override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) = updateMetadata()
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = updateMetadata()
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = updateModeButtons()
        override fun onRepeatModeChanged(repeatMode: Int) = updateModeButtons()
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            Toast.makeText(this@MediaViewerActivity, "Can't play this audio: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateProgress() {
        val c = controller ?: return
        val duration = if (c.duration == C.TIME_UNSET) 0L else c.duration.coerceAtLeast(0)
        val position = c.currentPosition.coerceAtLeast(0)
        persistPlaybackPosition(force = false)
        if (!userSeeking) {
            seekBar?.max = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            seekBar?.progress = position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            positionLabel?.text = formatTime(position)
        }
        durationLabel?.text = formatTime(duration)
    }

    private fun persistPlaybackPosition(force: Boolean) {
        val c = controller ?: return
        val mediaUri = c.currentMediaItem?.localConfiguration?.uri ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPositionSaveAt < 2_000L) return
        ViewerStateStore.saveMediaPosition(this, mediaUri, c.currentPosition.coerceAtLeast(0L))
        lastPositionSaveAt = now
    }

    private fun updatePlayButton() {
        val playing = controller?.isPlaying == true
        playButton?.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton?.contentDescription = if (playing) "Pause" else "Play"
    }

    private fun updateMetadata() {
        val metadata = controller?.mediaMetadata ?: return
        titleView?.text = metadata.title ?: fileName
        artistView?.text = listOfNotNull(metadata.artist, metadata.albumTitle).joinToString(" • ").ifEmpty { playlistName.orEmpty() }
        val art = metadata.artworkData
        val bitmap = if (art != null) BitmapFactory.decodeByteArray(art, 0, art.size) else null
        val view = artView ?: return
        if (bitmap != null) {
            view.setPadding(0, 0, 0, 0)
            view.scaleType = ImageView.ScaleType.CENTER_CROP
            view.setImageBitmap(bitmap)
            artIsPlaceholder = false
        } else if (!artIsPlaceholder) {
            val inset = view.width / 3
            view.setPadding(inset, inset, inset, inset)
            view.scaleType = ImageView.ScaleType.FIT_CENTER
            view.setImageDrawable(ViewerUi.icon(this, R.drawable.ic_music, ViewerUtils.TERTIARY))
            artIsPlaceholder = true
        }
    }

    private fun trackDetails(): String {
        val c = controller ?: return ""
        val m = c.mediaMetadata
        val lines = mutableListOf<String>()
        m.title?.let { lines += "Title\n$it" }
        m.artist?.let { lines += "Artist\n$it" }
        m.albumTitle?.let { lines += "Album\n$it" }
        m.albumArtist?.let { lines += "Album artist\n$it" }
        m.genre?.let { lines += "Genre\n$it" }
        (m.recordingYear ?: m.releaseYear)?.let { lines += "Year\n$it" }
        m.trackNumber?.let { lines += "Track\n$it" + (m.totalTrackCount?.let { total -> " of $total" } ?: "") }
        m.discNumber?.let { lines += "Disc\n$it" }
        val duration = c.duration
        if (duration != C.TIME_UNSET) lines += "Duration\n${formatTime(duration)}"
        c.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }?.getTrackFormat(0)?.let { f ->
            lines += "Format\n${f.sampleMimeType ?: f.codecs ?: ""}" +
                (if (f.bitrate > 0) " · ${f.bitrate / 1000} kbps" else "") +
                (if (f.sampleRate > 0) " · ${f.sampleRate} Hz" else "")
        }
        return lines.joinToString("\n\n")
    }

    private fun togglePlay() {
        controller?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val current = controller?.playbackParameters?.speed ?: 1f
        AlertDialog.Builder(this)
            .setTitle("Playback speed")
            .setSingleChoiceItems(speeds.map { formatSpeed(it) }.toTypedArray(), speeds.indexOfFirst { abs(it - current) < 0.01f }) { dialog, which ->
                controller?.setPlaybackSpeed(speeds[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun formatSpeed(speed: Float): String = if (speed == speed.toInt().toFloat()) "${speed.toInt()}×" else "${speed}×"

    private fun sleepCommand(minutes: Int): com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult>? {
        val c = controller ?: return null
        val args = Bundle().apply { putInt(com.personalserver.app.util.SleepTimer.KEY_MINUTES, minutes) }
        return c.sendCustomCommand(androidx.media3.session.SessionCommand(com.personalserver.app.util.SleepTimer.ACTION_SET, Bundle.EMPTY), args)
    }

    private fun sleepSummary(result: androidx.media3.session.SessionResult): String {
        val mode = result.extras.getString(com.personalserver.app.util.SleepTimer.KEY_MODE) ?: "OFF"
        val left = result.extras.getLong(com.personalserver.app.util.SleepTimer.KEY_REMAINING, -1L)
        return when {
            mode == "END_OF_TRACK" -> "Pausing at the end of this track"
            mode == "TIMED" && left >= 0 -> {
                val s = (left + 999) / 1000
                if (s >= 90) "Pausing in about ${(s + 30) / 60} min" else "Pausing in $s s"
            }
            else -> "Sleep timer is off"
        }
    }

    private fun showSleepDialog() {
        val c = controller ?: return
        val query = c.sendCustomCommand(
            androidx.media3.session.SessionCommand(com.personalserver.app.util.SleepTimer.ACTION_QUERY, Bundle.EMPTY), Bundle.EMPTY)
        query.addListener({
            val current = try { sleepSummary(query.get()) } catch (_: Exception) { "Sleep timer" }
            val labels = arrayOf("15 minutes", "30 minutes", "45 minutes", "60 minutes", "At the end of this track", "Turn off")
            val minutes = intArrayOf(15, 30, 45, 60, -1, 0)
            AlertDialog.Builder(this).setTitle(current).setItems(labels) { _, which ->
                val future = sleepCommand(minutes[which]) ?: return@setItems
                future.addListener({
                    val message = try { sleepSummary(future.get()) } catch (_: Exception) { "Couldn't set the sleep timer" }
                    Toast.makeText(this, if (minutes[which] > 0 || minutes[which] < 0) "$message, even if you close this screen" else message, Toast.LENGTH_SHORT).show()
                }, ContextCompat.getMainExecutor(this))
            }.setNegativeButton("Cancel", null).show()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(ViewerUtils.SECONDARY)
        setPadding(4, 2, 4, 2)
    }

    private fun addFlexibleSpacer(row: LinearLayout) {
        row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val s = total % 60
        val m = (total / 60) % 60
        val h = total / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    override fun onStop() {
        persistPlaybackPosition(force = true)
        super.onStop()
    }

    /** The window changed shape (rotation, floating or split window): lay the player out again for the new size. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::content.isInitialized || !audioUiShown) return
        content.removeAllViews()
        buildAudioUi()
        updateMetadata()
        updateProgress()
        updatePlayButton()
        updateModeButtons()
    }

    override fun onDestroy() {
        persistPlaybackPosition(force = true)
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacksAndMessages(null)
        controller?.removeListener(playerListener)
        // Background playback stays under the service's control until stopped.
        controller?.release()
        controller = null
        controllerFuture = null
        super.onDestroy()
    }
}
