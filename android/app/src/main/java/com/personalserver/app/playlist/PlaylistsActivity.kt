package com.personalserver.app.playlist

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.personalserver.app.BackLayer
import com.personalserver.app.BackPolicy
import com.personalserver.app.FileTypeDetector
import com.personalserver.app.MenuAction
import com.personalserver.app.MenuGroup
import com.personalserver.app.R
import com.personalserver.app.UvFont
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils
import com.personalserver.app.fm.AppServices
import com.personalserver.app.fm.FmDialogs
import com.personalserver.app.fm.StateView
import com.personalserver.app.fm.WidthCap
import java.util.UUID

/**
 * Playlists: the saved lists of music and video. The list shows each playlist; opening one shows its items, which can be played from any
 * point, reordered or removed, and (for a list of files) added to. A playlist that follows a folder shows what is in the folder now.
 */
class PlaylistsActivity : AppCompatActivity() {

    private sealed class Row {
        class Header(val playlist: Playlist, val count: Int) : Row()
        class Item(val index: Int, val entry: PlaylistEntry) : Row()
        class Whole(val playlist: Playlist) : Row()
    }

    private lateinit var services: AppServices
    private lateinit var p: UvPalette
    private lateinit var titleView: TextView
    private lateinit var addButton: View
    private lateinit var moreButton: View
    private lateinit var empty: StateView
    private lateinit var adapter: Adapter
    private var rows: List<Row> = emptyList()
    private var openId: String? = null
    private var pendingKind = MediaKind.AUDIO
    private var shown: List<PlaylistEntry> = emptyList()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) filesPicked(uris) }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        p = UvPalette.from(this)
        openId = savedInstanceState?.getString("open")

        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        addButton = ViewerUi.iconButton(this, R.drawable.ic_add, "New playlist") { newPlaylist() }
        moreButton = ViewerUi.iconButton(this, R.drawable.ic_more, "More options") { playlistMenu(moreButton) }
        titleView = TextView(this).apply { textSize = 22f; setTextColor(p.foreground); typeface = UvFont.medium; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(titleView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            addView(addButton); addView(moreButton)
        }
        adapter = Adapter()
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlaylistsActivity); adapter = this@PlaylistsActivity.adapter
            clipToPadding = false; setPadding(0, 0, 0, dp(16)); overScrollMode = View.OVER_SCROLL_NEVER
        }
        empty = StateView(this)
        val content = android.widget.FrameLayout(this).apply {
            addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
            addView(empty, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        WidthCap.install(root, list)
        ViewerUi.padForSystemBars(root)
        BackPolicy.install(this, BackLayer("playlist", { openId != null }) { openId = null; render() })
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putString("open", openId) }

    private fun current(): Playlist? = openId?.let { services.playlists.get(it) }

    // ---- Showing --------------------------------------------------------------------------------------------

    private fun render() {
        val open = current()
        if (openId != null && open == null) openId = null
        if (open == null) renderList() else renderOpen(open)
    }

    private fun renderList() {
        titleView.text = "Playlists"
        addButton.visibility = View.VISIBLE; moreButton.visibility = View.GONE
        val all = services.playlists.all()
        rows = all.map { Row.Whole(it) }
        adapter.notifyDataSetChanged()
        if (all.isEmpty()) empty.message(R.drawable.ic_music, "No playlists yet", "Make one from a folder or from files you choose.", "New playlist" to { newPlaylist() })
        else empty.hide()
    }

    private fun renderOpen(playlist: Playlist) {
        titleView.text = playlist.name
        addButton.visibility = if (playlist.followsFolder) View.GONE else View.VISIBLE
        moreButton.visibility = View.VISIBLE
        // A playlist that follows a folder is read from the folder; this can take a moment on a big folder, so it is not done on the main thread.
        shown = if (playlist.followsFolder) emptyList() else playlist.entries
        rows = listOf<Row>(Row.Header(playlist, shown.size)) + shown.mapIndexed { i, e -> Row.Item(i, e) }
        adapter.notifyDataSetChanged()
        empty.hide()
        if (playlist.followsFolder) {
            val id = playlist.id
            Thread({
                val entries = PlaylistLogic.resolve(playlist)
                runOnUiThread {
                    if (isFinishing || openId != id) return@runOnUiThread
                    shown = entries
                    rows = listOf<Row>(Row.Header(playlist, entries.size)) + entries.mapIndexed { i, e -> Row.Item(i, e) }
                    adapter.notifyDataSetChanged()
                }
            }, "uv-playlist-scan").start()
        } else if (shown.isEmpty()) empty.message(R.drawable.ic_add, "Nothing in this playlist", "Add files with the + button.", "Add files" to { addFiles(playlist.kind) })
    }

    // ---- Making and changing ------------------------------------------------------------------------------

    private fun newPlaylist() {
        val open = current()
        if (open != null) { addFiles(open.kind); return }
        ViewerUi.showChoiceDialog(
            this, "New playlist",
            listOf(
                ViewerUi.ChoiceOption("Music from a folder", R.drawable.ic_folder, "Follows the folder: new songs are included"),
                ViewerUi.ChoiceOption("Videos from a folder", R.drawable.ic_folder, "Follows the folder: new videos are included"),
                ViewerUi.ChoiceOption("Music from files", R.drawable.ic_music, "Choose the songs yourself"),
                ViewerUi.ChoiceOption("Videos from files", R.drawable.ic_video, "Choose the videos yourself")
            ), -1
        ) { i ->
            val kind = if (i == 0 || i == 2) MediaKind.AUDIO else MediaKind.VIDEO
            if (i < 2) PlaylistDialogs.pickFolder(this) { folder ->
                if (PlaylistLogic.scanFolder(folder, kind, true, 1).isEmpty()) toast("There is no ${kind.label.lowercase()} in that folder")
                else PlaylistDialogs.followFolder(this, folder, kind) { message -> toast(message); render() }
            } else {
                pendingKind = kind
                PlaylistDialogs.askName(this, if (kind == MediaKind.AUDIO) "My music" else "My videos") { name ->
                    val playlist = Playlist(UUID.randomUUID().toString(), name, kind)
                    services.playlists.put(playlist); openId = playlist.id; render(); addFiles(kind)
                }
            }
        }
    }

    private fun addFiles(kind: MediaKind) {
        pendingKind = kind
        try { picker.launch(arrayOf(if (kind == MediaKind.AUDIO) "audio/*" else "video/*")) } catch (_: Exception) { toast("No file picker is available") }
    }

    private fun filesPicked(uris: List<Uri>) {
        val playlist = current() ?: return
        val entries = uris.map { uri ->
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            PlaylistEntry(uri.toString(), FileTypeDetector.getFileName(this, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "File")
        }
        val next = playlist.copy(entries = PlaylistLogic.withAdded(playlist.entries, entries))
        services.playlists.put(next)
        toast("${next.entries.size - playlist.entries.size} added")
        render()
    }

    private fun playlistMenu(anchor: View) {
        val playlist = current() ?: return
        ViewerUi.showMenu(this, anchor, listOf(
            MenuAction("rename", "Rename", R.drawable.ic_rename, MenuGroup.FILE) { rename(playlist) },
            MenuAction("delete", "Delete playlist", R.drawable.ic_delete, MenuGroup.FILE, destructive = true) { delete(playlist) }
        ))
    }

    private fun rename(playlist: Playlist) {
        val others = services.playlists.names().filter { it != playlist.name }
        FmDialogs.prompt(this, "Rename the playlist", playlist.name, "Playlist name", "Rename", selectBaseName = false,
            validate = { when { it.isBlank() -> "Give it a name"; others.any { n -> n.equals(it.trim(), ignoreCase = true) } -> "A playlist has that name already"; else -> null } }) { name ->
            services.playlists.put(playlist.copy(name = name.trim())); render()
        }
    }

    private fun delete(playlist: Playlist) {
        FmDialogs.confirm(this, "Delete \"${playlist.name}\"?", "The files in it are not touched.", "Delete") {
            services.playlists.remove(playlist.id)
            if (openId == playlist.id) openId = null
            render()
        }
    }

    private fun play(playlist: Playlist, start: Int, shuffle: Boolean) = PlaylistPlayer.play(this, playlist, start, shuffle) { toast(it) }

    private fun entryMenu(anchor: View, playlist: Playlist, item: Row.Item) {
        val rows = ArrayList<MenuAction>()
        rows += MenuAction("play", "Play from here", R.drawable.ic_play, MenuGroup.FILE) { play(playlist, item.index, false) }
        if (!playlist.followsFolder) {
            if (item.index > 0) rows += MenuAction("up", "Move up", R.drawable.ic_sort_arrows, MenuGroup.FILE) { change(playlist) { PlaylistLogic.moved(it, item.index, item.index - 1) } }
            if (item.index < shown.size - 1) rows += MenuAction("down", "Move down", R.drawable.ic_sort_arrows, MenuGroup.FILE) { change(playlist) { PlaylistLogic.moved(it, item.index, item.index + 1) } }
            rows += MenuAction("remove", "Remove from playlist", R.drawable.ic_delete, MenuGroup.FILE, destructive = true) { change(playlist) { PlaylistLogic.removed(it, item.index) } }
        }
        ViewerUi.showMenu(this, anchor, rows)
    }

    private fun change(playlist: Playlist, edit: (List<PlaylistEntry>) -> List<PlaylistEntry>) {
        services.playlists.put(playlist.copy(entries = edit(playlist.entries))); render()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ---- Adapter ----------------------------------------------------------------------------------------------

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(val box: LinearLayout, val icon: ImageView, val name: TextView, val sub: TextView, val menu: ImageView) : RecyclerView.ViewHolder(box)

        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when (rows[position]) { is Row.Header -> 1; else -> 0 }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val icon = ImageView(this@PlaylistsActivity)
            val name = TextView(this@PlaylistsActivity).apply { textSize = if (viewType == 1) 15f else 16f; setTextColor(p.foreground); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            val sub = TextView(this@PlaylistsActivity).apply { textSize = 13f; setTextColor(p.secondary); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            val menu = ImageView(this@PlaylistsActivity).apply {
                setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, R.drawable.ic_more, p.tertiary)); setPadding(dp(8), dp(8), dp(8), dp(8)); contentDescription = "Options"
            }
            val text = LinearLayout(this@PlaylistsActivity).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(sub) }
            val box = LinearLayout(this@PlaylistsActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(6), dp(8), dp(6))
                background = ViewerUi.ripple(this@PlaylistsActivity, null, 0)
                addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)))
                addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16); marginEnd = dp(8) })
                addView(menu, LinearLayout.LayoutParams(dp(40), dp(40)))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            return Holder(box, icon, name, sub, menu)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val row = rows[position]) {
                is Row.Whole -> {
                    val pl = row.playlist
                    h.icon.setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, if (pl.kind == MediaKind.AUDIO) R.drawable.ic_music else R.drawable.ic_video, p.accent))
                    h.name.text = pl.name
                    h.sub.text = (if (pl.followsFolder) "${pl.kind.label} · follows ${java.io.File(pl.folder.orEmpty()).name}" else "${pl.kind.label} · ${pl.entries.size} ${if (pl.entries.size == 1) "item" else "items"}")
                    h.menu.visibility = View.VISIBLE
                    h.box.setOnClickListener { openId = pl.id; render() }
                    h.menu.setOnClickListener {
                        ViewerUi.showMenu(this@PlaylistsActivity, h.menu, listOf(
                            MenuAction("play", "Play", R.drawable.ic_play, MenuGroup.FILE) { play(pl, 0, false) },
                            MenuAction("shuffle", "Shuffle", R.drawable.ic_shuffle, MenuGroup.FILE) { play(pl, 0, true) },
                            MenuAction("rename", "Rename", R.drawable.ic_rename, MenuGroup.FILE) { rename(pl) },
                            MenuAction("delete", "Delete playlist", R.drawable.ic_delete, MenuGroup.FILE, destructive = true) { delete(pl) }
                        ))
                    }
                }
                is Row.Header -> {
                    val pl = row.playlist
                    h.icon.setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, R.drawable.ic_play, p.accent))
                    h.name.text = if (row.count == 0) "Nothing to play" else "Play all ${row.count}"
                    h.sub.text = if (pl.followsFolder) "Follows ${java.io.File(pl.folder.orEmpty()).name}" else ""
                    h.menu.visibility = View.VISIBLE
                    h.menu.setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, R.drawable.ic_shuffle, p.secondary)); h.menu.contentDescription = "Shuffle"
                    h.box.setOnClickListener { play(pl, 0, false) }
                    h.menu.setOnClickListener { play(pl, 0, true) }
                }
                is Row.Item -> {
                    val pl = current() ?: return
                    h.icon.setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, if (pl.kind == MediaKind.AUDIO) R.drawable.ic_music else R.drawable.ic_video, p.secondary))
                    h.name.text = row.entry.name
                    h.sub.text = if (row.entry.isLocalPath) java.io.File(row.entry.uri).parent.orEmpty() else "Picked file"
                    h.menu.visibility = View.VISIBLE
                    h.menu.setImageDrawable(ViewerUi.icon(this@PlaylistsActivity, R.drawable.ic_more, p.tertiary)); h.menu.contentDescription = "Options"
                    h.box.setOnClickListener { play(pl, row.index, false) }
                    h.menu.setOnClickListener { entryMenu(h.menu, pl, row) }
                }
            }
        }
    }
}
