package com.personalserver.app.fm

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.personalserver.app.FileType
import com.personalserver.app.PlaybackService
import com.personalserver.app.R
import com.personalserver.app.Redact
import com.personalserver.app.UvFont
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.ViewerRouter
import com.personalserver.app.ViewerStateStore
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils
import com.personalserver.app.playlist.PlaylistPlayer
import com.personalserver.app.storage.SongText
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.concurrent.Executors

/**
 * The bottom of the Music screen, built like the bottom of a music player.
 *
 * Tapping a song plays it from here: the folder's songs after it are queued, so the next one starts by itself, and a strip with the cover,
 * the title, previous / play / next and a thin line for the progress stays under the list while the music plays (tapping the strip opens the
 * full player on the same queue). Play and Shuffle are the two buttons above that strip (Shuffle all above the list of folders), where the
 * thumb is, and not at the top of the list.
 *
 * The music itself runs in [PlaybackService], so it goes on when the screen is closed. The strip is a controller of that service: it only
 * connects while Music is on the screen, and only when the service already exists or a song is started (opening Music never starts it).
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MusicDock(
    private val activity: Activity,
    private val services: AppServices,
    private val onPlay: () -> Unit,
    private val onShuffle: () -> Unit,
    private val onMessage: (String) -> Unit,
    /** The song that plays changed: the rows showing [old] and [new] (paths of files, null for none) are painted again. */
    private val onSongChanged: (old: String?, new: String?) -> Unit,
    /** The dock appeared or went away: the list under it needs room for the gesture bar when it is not there. */
    private val onShownChanged: () -> Unit
) {
    /** What the row of buttons above the strip offers. */
    enum class Pills { NONE, SHUFFLE_ALL, PLAY_AND_SHUFFLE }

    private val p = UvPalette.from(activity)
    private val main = services.main
    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    // ---- Play and Shuffle ------------------------------------------------------------------------------

    private class Pill(val box: LinearLayout, val label: TextView)

    /** A rounded button with a symbol and a word: Play (plain) and Shuffle (filled). */
    private fun pill(icon: Int, label: String, filled: Boolean, onClick: () -> Unit): Pill {
        val ink = if (filled) p.onAccent else p.foreground
        val text = TextView(activity).apply { this.text = label; textSize = 15f; setTextColor(ink); maxLines = 1; typeface = UvFont.medium }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = ViewerUi.ripple(activity, GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(if (filled) p.accent else p.surfaceRaised) }, 24, p.ripple)
            isClickable = true; isFocusable = true
            contentDescription = label
            setOnClickListener { onClick() }
            addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, icon, ink)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(text, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        return Pill(box, text)
    }

    private val playPill = pill(R.drawable.ic_play, "Play", false) { onPlay() }
    private val shufflePill = pill(R.drawable.ic_shuffle, "Shuffle", true) { onShuffle() }
    private val pillRow = LinearLayout(activity).apply {
        setPadding(dp(16), dp(6), dp(16), dp(6)); visibility = View.GONE
        addView(playPill.box, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })
        addView(shufflePill.box, LinearLayout.LayoutParams(0, dp(42), 1f))
    }

    // ---- The strip: cover, title, controls, progress -------------------------------------------------

    private val art = ImageView(activity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val artFrame = FrameLayout(activity).apply {
        background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(p.surfaceRaised) }
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
        addView(art, FrameLayout.LayoutParams(-1, -1))
    }
    private val title = TextView(activity).apply {
        textSize = 15f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = UvFont.medium
    }
    private val subtitle = TextView(activity).apply {
        textSize = 12.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val texts = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(title, LinearLayout.LayoutParams(-1, -2))
        addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
    }
    private val prev = ViewerUi.iconButton(activity, R.drawable.ic_prev, "Previous", 44, 24) { controller?.seekToPrevious() }
    private val playButton = ViewerUi.filledRoundButton(activity, R.drawable.ic_play, "Play", sizeDp = 42, iconDp = 22) { togglePlay() }
    private val next = ViewerUi.iconButton(activity, R.drawable.ic_next, "Next", 44, 24) { controller?.seekToNext() }
    private val row = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), 0, dp(6), 0)
        background = ViewerUi.ripple(activity, null, 0, p.ripple)
        isClickable = true; isFocusable = true
        setOnClickListener { openPlayer() }
        addView(artFrame, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
        addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        addView(prev)
        addView(playButton, LinearLayout.LayoutParams(dp(42), dp(42)).apply { setMargins(dp(4), 0, dp(4), 0) })
        addView(next)
    }
    private val progressFill = View(activity).apply { setBackgroundColor(p.accent); pivotX = 0f; scaleX = 0f }
    private val progress = FrameLayout(activity).apply {
        setBackgroundColor(ColorUtils.setAlphaComponent(p.foreground, 0x22))
        addView(progressFill, FrameLayout.LayoutParams(-1, -1))
    }
    private val mini = FrameLayout(activity).apply {
        visibility = View.GONE
        addView(row, FrameLayout.LayoutParams(-1, -1))
        addView(progress, FrameLayout.LayoutParams(-1, dp(2), Gravity.TOP))
    }

    /** The whole dock; add it at the bottom of a vertical layout. A hairline along its top edge separates it from the list. */
    val view: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = LayerDrawable(arrayOf<Drawable>(ColorDrawable(activity.getColor(R.color.uv_nav_bar)), ColorDrawable(activity.getColor(R.color.uv_divider)))).apply {
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            setLayerHeight(1, 1)
        }
        visibility = View.GONE
        addView(pillRow, LinearLayout.LayoutParams(-1, -2))
        addView(mini, LinearLayout.LayoutParams(-1, dp(64)))
    }

    /** Room under the buttons for the system gesture bar. */
    fun setBottomInset(px: Int) { view.setPadding(view.paddingLeft, 0, view.paddingRight, px) }

    val visible: Boolean get() = view.visibility == View.VISIBLE

    // ---- What the screen tells the dock ---------------------------------------------------------------

    private var screen = false
    private var pills = Pills.NONE
    private var started = false

    /** Music is [onMusicScreen] (the dock is only drawn there, and only connected to the player there); [pills] says which buttons it offers. */
    fun configure(onMusicScreen: Boolean, pills: Pills) {
        screen = onMusicScreen
        this.pills = pills
        playPill.box.visibility = if (pills == Pills.PLAY_AND_SHUFFLE) View.VISIBLE else View.GONE
        val label = if (pills == Pills.SHUFFLE_ALL) "Shuffle all" else "Shuffle"
        if (shufflePill.label.text.toString() != label) { shufflePill.label.text = label; shufflePill.box.contentDescription = label }
        syncConnection()
        applyVisibility()
    }

    fun onStart() { started = true; syncConnection(); applyVisibility() }
    fun onStop() { started = false; syncConnection() }

    fun release() {
        main.removeCallbacks(tick)
        pendingStart = null
        disconnect()
        startPool.shutdownNow()
        artPool.shutdownNow()
    }

    /** True for the song that is queued at the moment (the path of its file): its row is drawn as the one that plays. */
    fun isNowPlaying(path: String): Boolean = shownPath != null && shownPath == path

    private fun applyVisibility() {
        val wantMini = screen && hasCurrent
        val wantPills = screen && pills != Pills.NONE
        pillRow.visibility = if (wantPills) View.VISIBLE else View.GONE
        mini.visibility = if (wantMini) View.VISIBLE else View.GONE
        val want = wantMini || wantPills
        if (want != visible) { view.visibility = if (want) View.VISIBLE else View.GONE; onShownChanged() }
        if (wantMini) scheduleTick()
    }

    // ---- Connection to the player ---------------------------------------------------------------------

    private var controller: MediaController? = null
    private var future: ListenableFuture<MediaController>? = null
    private var pendingStart: PendingStart? = null
    private var queueName: String? = null
    private var hasCurrent = false
    /** The song the list was last told about (the path of its file), so the row of the one that stopped is painted plain again. */
    private var shownPath: String? = null

    private class PendingStart(val items: List<MediaItem>, val at: Int, val positionMs: Long, val fallback: MusicQueue.Start, val name: String?)

    /** Connects while Music is on the screen and the app is in front; lets go of the player otherwise. */
    private fun syncConnection() {
        when {
            !screen || !started -> if (pendingStart == null) disconnect()
            controller != null || future != null -> Unit
            PlaybackService.alive -> connect()
            // The service is gone (stopped from the notification, or the app was closed) while the list was away: nothing plays any more.
            else -> forgetSong()
        }
    }

    private val disconnected = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            main.post {
                if (this@MusicDock.controller !== controller) return@post
                this@MusicDock.controller = null
                future = null
                main.removeCallbacks(tick)
                forgetSong()
            }
        }
    }

    private fun connect() {
        if (controller != null || future != null) return
        val token = SessionToken(activity, ComponentName(activity, PlaybackService::class.java))
        val f = MediaController.Builder(activity, token).setListener(disconnected).buildAsync()
        future = f
        f.addListener({
            if (future !== f) { MediaController.releaseFuture(f); return@addListener }
            try {
                val c = f.get()
                controller = c
                c.addListener(playerListener)
                pendingStart?.let { pendingStart = null; begin(c, it) }
                refresh()
                if (!screen || !started) disconnect()
            } catch (e: Exception) {
                future = null
                android.util.Log.w("PersonalServerMusic", "The music bar couldn't reach the player: ${Redact.error(e)}")
                // The full player does the same job when the bar cannot.
                pendingStart?.let { pendingStart = null; MusicQueue.open(activity, it.fallback, it.name, onMessage) }
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun disconnect() {
        main.removeCallbacks(tick)
        val f = future ?: return
        controller?.removeListener(playerListener)
        controller = null
        future = null
        MediaController.releaseFuture(f)
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = refresh()
    }

    // ---- Starting songs ---------------------------------------------------------------------------------

    private val startPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-music-start"))

    /**
     * Plays [start] from the bar: the songs go to the player as one queue, so each one is followed by the next. [name] (the folder) is what the bar
     * shows under a song that has no artist. [tappedDurationMs] is the length of the song that was tapped: a long recording picks up where it was left.
     */
    fun start(start: MusicQueue.Start, name: String?, tappedDurationMs: Long = 0L) {
        if (start.files.isEmpty()) { onMessage("There are no songs here"); return }
        askForNotifications()
        queueName = name
        startPool.execute {
            try {
                val first = start.files.getOrNull(start.index)
                val present = start.files.filter { it.isFile }
                if (present.isEmpty()) { main.post { onMessage("Those songs can't be found any more") }; return@execute }
                val at = first?.let { present.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                val uris = present.map { ViewerOpenCoordinator.uriFor(activity, it) }
                val items = present.mapIndexed { i, f ->
                    MediaItem.Builder()
                        .setUri(uris[i])
                        .setMediaId(f.path)
                        // Only the display title: the tags of the file still supply the real title, artist and album once it is read.
                        .setMediaMetadata(MediaMetadata.Builder().setDisplayTitle(SongText.title(f.name)).build())
                        .build()
                }
                val resume = if (first != null && present.getOrNull(at) == first) MusicQueue.resumeAt(ViewerStateStore.mediaPosition(activity, uris[at]), tappedDurationMs) else 0L
                main.post { if (!activity.isFinishing && !activity.isDestroyed) hand(PendingStart(items, at, resume, start, name)) }
            } catch (e: Exception) {
                android.util.Log.e("PersonalServerMusic", "Music failed: ${Redact.error(e)}")
                main.post { onMessage("Couldn't start the music") }
            }
        }
    }

    private fun hand(start: PendingStart) {
        val c = controller
        if (c != null) { begin(c, start); return }
        pendingStart = start
        connect()
    }

    private fun begin(c: MediaController, s: PendingStart) {
        c.shuffleModeEnabled = false
        c.setMediaItems(s.items, s.at, s.positionMs)
        c.prepare()
        c.play()
    }

    private var askedForNotifications = false

    /** The notification with the controls needs this permission on newer Android; asked once, when the first song starts. */
    private fun askForNotifications() {
        if (askedForNotifications || Build.VERSION.SDK_INT < 33) return
        askedForNotifications = true
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    // ---- What the strip shows ------------------------------------------------------------------------

    private var shownTitle = ""
    private var shownSubtitle = ""
    private var shownPlaying: Boolean? = null
    private var shownNextAlpha = -1f

    /** The strip as the player is now. Called for every change the player reports; cheap when nothing visible changed. */
    private fun refresh() {
        val c = controller
        val item = c?.currentMediaItem
        val has = item != null
        if (has != hasCurrent) { hasCurrent = has; applyVisibility() }
        if (c == null || item == null) { forgetSong(); return }
        val path = item.mediaId.takeIf { it.isNotEmpty() }
        val meta = c.mediaMetadata
        val addressName = item.localConfiguration?.uri?.lastPathSegment
        val t = DockText.title(meta.title, meta.displayTitle ?: item.mediaMetadata.displayTitle, path, addressName)
        val s = DockText.subtitle(meta.artist, meta.albumTitle, queueName, path)
        if (t != shownTitle) { shownTitle = t; title.text = t }
        if (s != shownSubtitle) { shownSubtitle = s; subtitle.text = s }
        if (path != shownPath) {
            val old = shownPath
            shownPath = path
            showArt(path)
            prefetchNextArt(c)
            onSongChanged(old, path)
        }
        val active = c.playWhenReady && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED
        if (shownPlaying != active) {
            shownPlaying = active
            playButton.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
            playButton.contentDescription = if (active) "Pause" else "Play"
        }
        val nextAlpha = if (c.hasNextMediaItem()) 1f else 0.38f
        if (nextAlpha != shownNextAlpha) { shownNextAlpha = nextAlpha; next.alpha = nextAlpha }
        scheduleTick()
    }

    /** Nothing is queued any more (or the player is gone): the bar goes away and the row that was drawn as playing is painted plain again. */
    private fun forgetSong() {
        if (hasCurrent) { hasCurrent = false; applyVisibility() }
        val old = shownPath
        shownPath = null
        shownTitle = ""; shownSubtitle = ""; shownPlaying = null
        if (old != null) onSongChanged(old, null)
    }

    private fun togglePlay() {
        val c = controller ?: return
        when {
            c.playWhenReady && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED -> c.pause()
            c.playbackState == Player.STATE_ENDED -> { c.seekToDefaultPosition(0); c.play() }
            c.playbackState == Player.STATE_IDLE -> { c.prepare(); c.play() }
            else -> c.play()
        }
    }

    /** The strip was tapped: the full player comes up on the queue that is playing (it leaves a queue that is already playing alone). */
    private fun openPlayer() {
        val uri = controller?.currentMediaItem?.localConfiguration?.uri ?: return
        try {
            val intent = ViewerRouter.forwardCollectionIntent(activity, listOf(uri), 0, FileType.AUDIO)
            queueName?.let { intent.putExtra(PlaylistPlayer.EXTRA_PLAYLIST_NAME, it) }
            activity.startActivity(intent)
        } catch (e: Exception) {
            android.util.Log.e("PersonalServerMusic", "Couldn't open the player: ${Redact.error(e)}")
            onMessage("Couldn't open the player")
        }
    }

    // ---- The progress line --------------------------------------------------------------------------------

    private val tick = object : Runnable {
        override fun run() {
            val c = controller ?: return
            if (!visible || mini.visibility != View.VISIBLE) return
            val duration = c.duration
            progressFill.scaleX = if (duration > 0) (c.currentPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f
            if (c.isPlaying) main.postDelayed(this, TICK_MS)
        }
    }

    private fun scheduleTick() { main.removeCallbacks(tick); main.post(tick) }

    // ---- The cover -------------------------------------------------------------------------------------------

    private val artPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-music-art", Thread.NORM_PRIORITY - 1))
    // The same size the rows of Music ask for, so a cover that was read for the list is found on disk and is not read from the song again.
    private val artPx = dp(88)
    private val covers = LruCache<String, Bitmap>(6)
    private var artWanted: String? = null

    private fun showArt(path: String?) {
        artWanted = path
        val cached = path?.let { covers.get(it) }
        if (cached != null) { setCover(cached); return }
        setNote()
        if (path == null) return
        artPool.execute {
            val bitmap = try { services.thumbs.songCover(File(path), artPx) } catch (e: Throwable) { null }
            if (bitmap != null) {
                covers.put(path, bitmap)
                main.post { if (artWanted == path) setCover(bitmap) }
            }
        }
    }

    /** The next song's cover is read while this one plays, so it is there the moment the song changes. */
    private fun prefetchNextArt(c: MediaController) {
        val index = c.nextMediaItemIndex
        if (index < 0 || index >= c.mediaItemCount) return
        val path = c.getMediaItemAt(index).mediaId.takeIf { it.isNotEmpty() } ?: return
        if (covers.get(path) != null) return
        artPool.execute {
            val bitmap = try { services.thumbs.songCover(File(path), artPx) } catch (e: Throwable) { null }
            if (bitmap != null) covers.put(path, bitmap)
        }
    }

    private fun setCover(bitmap: Bitmap) {
        art.setPadding(0, 0, 0, 0)
        art.scaleType = ImageView.ScaleType.CENTER_CROP
        art.setImageBitmap(bitmap)
    }

    private val note: Drawable? by lazy { ViewerUi.icon(activity, R.drawable.ic_music, p.secondary) }

    private fun setNote() {
        art.setPadding(dp(11), dp(11), dp(11), dp(11))
        art.scaleType = ImageView.ScaleType.FIT_CENTER
        art.setImageDrawable(note)
    }

    companion object {
        private const val TICK_MS = 500L
        private const val REQUEST_NOTIFICATIONS = 9001
    }
}
