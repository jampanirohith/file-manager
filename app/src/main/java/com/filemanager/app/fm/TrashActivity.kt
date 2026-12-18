package com.filemanager.app.fm

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.filemanager.app.BackPolicy
import com.filemanager.app.MenuAction
import com.filemanager.app.MenuGroup
import com.filemanager.app.R
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.storage.PathUtil
import com.filemanager.app.storage.TrashEntry
import com.filemanager.app.storage.TrashStore
import java.util.concurrent.Executors

/** "Recently deleted": what Delete moved aside, with days left. Restore puts it back where it was; Delete forever cannot be undone. */
class TrashActivity : AppCompatActivity() {

    private class Row(val store: TrashStore, val entry: TrashEntry)

    private lateinit var services: AppServices
    private lateinit var adapter: Adapter
    private lateinit var empty: StateView
    private lateinit var moreButton: View
    private var rows: List<Row> = emptyList()
    private val io = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-trash"))
    private var token = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        val p = UvPalette.from(this)
        fun dp(v: Int) = ViewerUtils.dp(this, v)

        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        moreButton = ViewerUi.iconButton(this, R.drawable.ic_more, "More options") { showMenu() }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(TextView(this@TrashActivity).apply {
                text = "Recently deleted"; textSize = 22f; setTextColor(p.foreground); typeface = com.filemanager.app.UvFont.medium
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            addView(moreButton)
        }
        val note = TextView(this).apply {
            text = "Deleted items stay here for 30 days, then they are removed for good."
            textSize = 13.5f; setTextColor(p.secondary); setPadding(dp(20), dp(2), dp(20), dp(10))
        }
        adapter = Adapter()
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@TrashActivity); adapter = this@TrashActivity.adapter
            clipToPadding = false; setPadding(0, 0, 0, dp(16)); overScrollMode = View.OVER_SCROLL_NEVER
        }
        empty = StateView(this)
        val content = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(note, LinearLayout.LayoutParams(-1, -2))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        // The list is centred at a readable width of the window it is actually in (floating, split or landscape), not of the screen.
        WidthCap.install(root, list)
        ViewerUi.padForSystemBars(root)
        BackPolicy.install(this)
    }

    override fun onResume() { super.onResume(); reload() }

    override fun onDestroy() { token++; io.shutdownNow(); super.onDestroy() }

    private fun reload() {
        val mine = ++token
        empty.loading()
        io.execute {
            val all = services.allTrash().flatMap { (_, store) -> runCatching { store.list() }.getOrDefault(emptyList()).map { Row(store, it) } }
                .sortedByDescending { it.entry.deletedAt }
            services.main.post {
                if (mine != token || isFinishing) return@post
                rows = all
                adapter.notifyDataSetChanged()
                if (all.isEmpty()) empty.message(R.drawable.ic_delete, "Nothing here", "Items you delete will wait here for 30 days.") else empty.hide()
                moreButton.visibility = if (all.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
        }
    }

    private fun showMenu() {
        ViewerUi.showMenu(this, moreButton, listOf(
            MenuAction("empty", "Delete everything", R.drawable.ic_delete, MenuGroup.FILE, destructive = true) {
                FmDialogs.confirm(this, "Delete everything?", "All ${rows.size} items are removed for good. This can't be undone.", "Delete") { run("Couldn't delete everything") { rows.forEach { it.store.purge(it.entry) } } }
            }
        ))
    }

    private fun itemMenu(anchor: View, row: Row) {
        ViewerUi.showMenu(this, anchor, listOf(
            MenuAction("restore", "Restore", R.drawable.ic_reload, MenuGroup.FILE) {
                run("Couldn't restore") { val f = row.store.restore(row.entry); services.main.post { toast("Restored to ${f.parentFile?.name ?: "its folder"}") } }
            },
            MenuAction("purge", "Delete forever", R.drawable.ic_delete, MenuGroup.FILE, destructive = true) {
                FmDialogs.confirm(this, "Delete forever?", "\"${row.entry.name}\" is removed for good. This can't be undone.", "Delete") { run("Couldn't delete") { row.store.purge(row.entry) } }
            }
        ))
    }

    private fun run(failure: String, work: () -> Unit) {
        io.execute {
            val error = try { work(); null } catch (e: Exception) { e.message ?: failure }
            services.main.post { if (!isFinishing) { if (error != null) toast(error); reload() } }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        inner class Holder(val box: LinearLayout, val icon: ImageView, val name: TextView, val sub: TextView, val menu: ImageView) : RecyclerView.ViewHolder(box)

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val p = UvPalette.from(this@TrashActivity)
            fun dp(v: Int) = ViewerUtils.dp(this@TrashActivity, v)
            val icon = ImageView(this@TrashActivity)
            val name = TextView(this@TrashActivity).apply { textSize = 16f; setTextColor(p.foreground); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            val sub = TextView(this@TrashActivity).apply { textSize = 13f; setTextColor(p.secondary); maxLines = 1 }
            val menu = ImageView(this@TrashActivity).apply {
                setImageDrawable(ViewerUi.icon(this@TrashActivity, R.drawable.ic_more, p.tertiary)); setPadding(dp(8), dp(8), dp(8), dp(8))
                contentDescription = "Options"
            }
            val text = LinearLayout(this@TrashActivity).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(sub) }
            val box = LinearLayout(this@TrashActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(6), dp(8), dp(6))
                background = ViewerUi.ripple(this@TrashActivity, null, 0)
                addView(icon, LinearLayout.LayoutParams(dp(40), dp(36)))
                addView(text, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14); marginEnd = dp(8) })
                addView(menu, LinearLayout.LayoutParams(dp(40), dp(40)))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            return Holder(box, icon, name, sub, menu)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val row = rows[position]
            val e = row.entry
            h.icon.setImageDrawable(if (e.isDirectory) FileIcons.folder(this@TrashActivity, e.name) else FileIcons.page(this@TrashActivity, e.name))
            h.name.text = e.name
            val days = e.daysLeft(System.currentTimeMillis(), row.store.retentionDays)
            h.sub.text = listOf(if (e.isDirectory) "Folder" else PathUtil.formatSize(e.size), if (days == 1) "1 day left" else "$days days left").joinToString(" | ")
            h.box.setOnClickListener { itemMenu(h.menu, row) }
            h.menu.setOnClickListener { itemMenu(h.menu, row) }
        }
    }
}
