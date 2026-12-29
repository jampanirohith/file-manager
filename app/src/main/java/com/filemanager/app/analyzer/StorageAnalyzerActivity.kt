package com.filemanager.app.analyzer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.filemanager.app.BackLayer
import com.filemanager.app.BackPolicy
import com.filemanager.app.R
import com.filemanager.app.UvFont
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerOpenCoordinator
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.fm.AccessFlow
import com.filemanager.app.fm.AccessProbe
import com.filemanager.app.fm.AppServices
import com.filemanager.app.fm.FmDialogs
import com.filemanager.app.fm.SafeThreads
import com.filemanager.app.fm.TrashActivity
import com.filemanager.app.fm.VolumeCatalog
import com.filemanager.app.fm.VolumeInfo
import com.filemanager.app.fm.WidthCap
import com.filemanager.app.storage.AccessMode
import com.filemanager.app.storage.Category
import com.filemanager.app.storage.PathUtil
import com.filemanager.app.storage.StorageInfo
import java.io.File
import java.util.concurrent.Executors

/**
 * Storage analyzer: what takes the space, and ways to free it. It is laid out like Android's own storage screen: the storage's name, a thin
 * bar, "used" and "in total", then one flat row per kind (a colour dot, the name, the size, a chevron). Tapping a row goes into it.
 *  - Storage (the first page): the kinds of file, apps, the other storages, Folders, Largest files and the cleaning shortcuts.
 *  - A kind (Images, Videos ...): its largest files, with options to open or delete each.
 *  - Folders: the storage as a treemap and a list; tap a folder to go into it.
 *  - Apps: every installed app with its size; a tap opens Android's own page for the app (Storage has Clear cache). "Clear all cache" at the
 *    top starts Android's own dialog where there is one and then goes through the apps with the biggest caches, page by page.
 * Android does not let one app clear another app's cache or data directly, so this screen never pretends to: it opens the system's own
 * screens (and, on Android 11 and newer with all-files access, Android's own "clear all cached data" dialog).
 */
class StorageAnalyzerActivity : AppCompatActivity() {

    private enum class Page { OVERVIEW, MAP, APPS, FILES }

    private lateinit var services: AppServices
    private lateinit var p: UvPalette
    private val io = Executors.newFixedThreadPool(2, SafeThreads.factory("uv-analyzer"))
    private var scanToken = 0
    @Volatile private var cancelScan = false

    private var volumes: List<VolumeInfo> = emptyList()
    private var volume: VolumeInfo? = null
    private var capacity: StorageInfo? = null
    private val capacities = HashMap<String, StorageInfo>()
    private var scan: ScanResult? = null
    private var scanning = false
    private var scanNote = ""
    private var scanNoteView: TextView? = null
    private var apps: List<AppEntry>? = null
    private var appsLoading = false
    private var usageAccess = false

    private var page = Page.OVERVIEW
    private var filesKind: Category? = null
    private var mapPath = ArrayList<ScanNode>()
    private var showSystem = false
    private var appQuery = ""
    private var appSort = AppSort.SIZE
    /** Set when Android's own page for an app was opened: the sizes are read again when the person comes back. */
    private var reloadAppsOnResume = false
    private var clearAllSize: TextView? = null

    // "Clear all cache": Android's own dialog first (it must be started for a result), then Android's page of each app with a big cache, one after
    // another, for as long as the person keeps clearing.
    private enum class CacheStep { NONE, DIALOG, APP_PAGE }
    private var cacheStep = CacheStep.NONE
    /** The cache of every app when the button was tapped: what is left is compared with it to say how much was cleared. */
    private var cacheAtStart = 0L
    private var dialogShown = false
    private var dialogDeclined = false
    private val cacheQueue = ArrayDeque<String>()
    /** The app whose page is open now, and how big its cache was before. */
    private var cacheWatching: Pair<String, Long>? = null
    private var afterApps: (() -> Unit)? = null
    private var reloadAgain = false
    private val systemCacheDialog = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        dialogDeclined = result.resultCode == Activity.RESULT_CANCELED
        loadApps(force = true) { afterSystemDialog() }
    }

    private lateinit var overview: LinearLayout
    private lateinit var overviewScroll: ScrollView
    private lateinit var mapBox: LinearLayout
    private lateinit var mapScroll: ScrollView
    private lateinit var filesBox: LinearLayout
    private lateinit var filesScroll: ScrollView
    private lateinit var appsBox: LinearLayout
    private lateinit var appList: RecyclerView
    private lateinit var appAdapter: AppAdapter
    private lateinit var appsNote: TextView
    private lateinit var title: TextView
    private lateinit var refresh: View
    private val icons = object : LruCache<String, android.graphics.drawable.Drawable>(96) {}


    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        p = UvPalette.from(this)

        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        refresh = ViewerUi.iconButton(this, R.drawable.ic_reload, "Analyse again") { startScan(force = true); loadApps(force = true) }
        title = TextView(this).apply { text = "Storage"; textSize = 18f; setTextColor(p.foreground); typeface = UvFont.medium; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            addView(refresh)
        }

        overview = column(); overviewScroll = scrollOf(overview)
        mapBox = column(); mapScroll = scrollOf(mapBox)
        filesBox = column(); filesScroll = scrollOf(filesBox)
        appAdapter = AppAdapter()
        appList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@StorageAnalyzerActivity); adapter = appAdapter
            clipToPadding = false; setPadding(0, 0, 0, dp(16)); overScrollMode = View.OVER_SCROLL_NEVER
        }
        appsNote = TextView(this).apply { textSize = 13f; setTextColor(p.secondary); setPadding(dp(24), dp(6), dp(24), dp(8)) }
        appsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appsControls(), LinearLayout.LayoutParams(-1, -2))
            addView(appsNote, LinearLayout.LayoutParams(-1, -2))
            addView(appList, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        val content = FrameLayout(this).apply {
            addView(overviewScroll, FrameLayout.LayoutParams(-1, -1))
            addView(mapScroll, FrameLayout.LayoutParams(-1, -1))
            addView(filesScroll, FrameLayout.LayoutParams(-1, -1))
            addView(appsBox, FrameLayout.LayoutParams(-1, -1))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        WidthCap.install(root, content)
        ViewerUi.padForSystemBars(root)
        // Back goes up a folder on the Folders page, then to the first page, then leaves.
        BackPolicy.install(
            this,
            BackLayer("map-folder", { page == Page.MAP && mapPath.size > 1 }) { mapPath.removeAt(mapPath.size - 1); renderMap() },
            BackLayer("page", { page != Page.OVERVIEW }) { showPage(Page.OVERVIEW) }
        )
        showPage(Page.OVERVIEW)
        volumes = VolumeCatalog.detect(this)
        volume = volumes.firstOrNull()
        loadCapacities()
        startScan(force = false)
        loadApps(force = false)
    }

    override fun onResume() {
        super.onResume()
        // Back from the Usage access page or from the all-files page: ask again what is allowed.
        val now = AppStorage.hasUsageAccess(this)
        if (now != usageAccess) { usageAccess = now; apps = null; loadApps(force = true) }
        else if (reloadAppsOnResume) {
            reloadAppsOnResume = false
            // Back from an app's page: its new size says whether the cache was cleared, and "Clear all cache" goes on to the next app if so.
            if (apps != null) loadApps(force = true) { afterAppPage() }
        }
        if (page == Page.OVERVIEW) rebuildOverview()
    }

    override fun onDestroy() { cancelScan = true; scanToken++; io.shutdownNow(); super.onDestroy() }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }

    private fun scrollOf(column: LinearLayout) =
        ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(column, FrameLayout.LayoutParams(-1, -2)) }

    // ---- Pages -----------------------------------------------------------------------------------------

    private fun showPage(next: Page) {
        page = next
        overviewScroll.visibility = if (next == Page.OVERVIEW) View.VISIBLE else View.GONE
        mapScroll.visibility = if (next == Page.MAP) View.VISIBLE else View.GONE
        filesScroll.visibility = if (next == Page.FILES) View.VISIBLE else View.GONE
        appsBox.visibility = if (next == Page.APPS) View.VISIBLE else View.GONE
        refresh.visibility = if (next == Page.FILES) View.GONE else View.VISIBLE
        title.text = when (next) {
            Page.OVERVIEW -> "Storage"
            Page.MAP -> "Folders"
            Page.APPS -> "Apps"
            Page.FILES -> filesKind?.label ?: "Largest files"
        }
        when (next) {
            Page.OVERVIEW -> rebuildOverview()
            Page.MAP -> renderMap()
            Page.FILES -> renderFiles()
            Page.APPS -> if (apps == null) loadApps(force = false) else updateApps()
        }
    }

    private fun showFiles(kind: Category?) { filesKind = kind; showPage(Page.FILES) }

    // ---- Loading ----------------------------------------------------------------------------------------

    /** The size of every mounted storage, for the first page's heading and for the rows that switch to another storage. */
    private fun loadCapacities() {
        val list = volumes.ifEmpty { return }
        io.execute {
            val found = HashMap<String, StorageInfo>()
            for (v in list) VolumeCatalog.capacity(this, v)?.let { found[v.id] = it }
            services.main.post {
                if (isFinishing) return@post
                capacities.putAll(found)
                capacity = volume?.let { capacities[it.id] }
                if (page == Page.OVERVIEW) rebuildOverview()
            }
        }
    }

    private fun startScan(force: Boolean) {
        val v = volume ?: return
        val cached = AnalyzerCache.get(v.id)
        if (!force && cached != null && System.currentTimeMillis() - cached.at < AnalyzerCache.FRESH_MS) { showScan(cached.result); return }
        if (AccessProbe.mode(this) == AccessMode.NONE) { scan = null; scanning = false; refreshPage(); return }
        val mine = ++scanToken
        cancelScan = false
        scanning = true; scanNote = "Looking through your files…"
        refreshPage()
        io.execute {
            val android = File(v.dir, "Android").path
            val result = StorageScan().run(
                v.dir, downloadsDir = File(v.dir, "Download"),
                skip = { it.path == File(android, "data").path || it.path == File(android, "obb").path },
                cancelled = { cancelScan || mine != scanToken },
                progress = { files, bytes ->
                    services.main.post {
                        if (mine == scanToken && !isFinishing) { scanNote = "Looking through your files… %,d files, %s".format(files, PathUtil.formatSize(bytes)); scanNoteView?.text = scanNote }
                    }
                }
            )
            if (mine != scanToken) return@execute
            if (!result.partial) AnalyzerCache.put(v.id, result)
            services.main.post { if (mine == scanToken && !isFinishing) showScan(result) }
        }
    }

    private fun showScan(result: ScanResult) {
        scan = result; scanning = false
        mapPath = arrayListOf(result.root)
        refreshPage()
    }

    private fun refreshPage() {
        when (page) {
            Page.OVERVIEW -> rebuildOverview()
            Page.MAP -> renderMap()
            Page.FILES -> renderFiles()
            Page.APPS -> {}
        }
    }

    private fun switchVolume(v: VolumeInfo) {
        if (v === volume) return
        volume = v; capacity = capacities[v.id]; scan = null; mapPath.clear()
        startScan(force = false)
        if (capacity == null) loadCapacities()
        rebuildOverview()
        overviewScroll.scrollTo(0, 0)
    }

    /** Reads the installed apps and their sizes; [then] runs once the list on screen is the new one. */
    private fun loadApps(force: Boolean, then: (() -> Unit)? = null) {
        if (then != null) afterApps = then
        if (appsLoading) { if (force) reloadAgain = true; return }       // a read is under way: one more follows it, so the sizes are never older than the request
        if (!force && apps != null) { updateApps(); runAfterApps(); return }
        appsLoading = true
        usageAccess = AppStorage.hasUsageAccess(this)
        updateApps()
        io.execute {
            val list = try { AppStorage.loadAll(this, usageAccess) } catch (e: Exception) { emptyList() }
            services.main.post {
                if (isFinishing) return@post
                apps = list; appsLoading = false; updateApps(); if (page == Page.OVERVIEW) rebuildOverview()
                if (reloadAgain) { reloadAgain = false; loadApps(force = true) } else runAfterApps()
            }
        }
    }

    private fun runAfterApps() { val next = afterApps; afterApps = null; next?.invoke() }

    // ---- Storage (first page) --------------------------------------------------------------------------

    private fun volumeTitle(v: VolumeInfo?): String = if (v == null || v.primary) "Phone storage" else v.label

    private fun rebuildOverview() {
        if (!::overview.isInitialized) return
        overview.removeAllViews()
        scanNoteView = null
        val info = capacity
        val result = scan
        val showApps = volume?.primary != false

        overview.addView(heading(volumeTitle(volume)), LinearLayout.LayoutParams(-1, -2))

        // The bar, then "used" and "in total".
        val used = info?.used ?: -1L
        val slices = if (result != null) Breakdown.inDisplayOrder(Breakdown.build(used, result.byCategory, if (showApps) appsTotal() else -1L)) else emptyList()
        if (info != null && info.total > 0) {
            val parts = slices.map { StackedBar.Part(it.bytes.toFloat() / info.total, colorOf(it)) }
            overview.addView(StackedBar(this, p.surfaceRaised).apply { set(parts) }, LinearLayout.LayoutParams(-1, dp(4)).apply { marginStart = dp(24); marginEnd = dp(24) })
            val labels = LinearLayout(this).apply { setPadding(dp(24), dp(10), dp(24), dp(4)) }
            labels.addView(TextView(this).apply { text = "${PathUtil.formatCapacity(used.coerceAtLeast(0))} used"; textSize = 13f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, -2, 1f))
            labels.addView(TextView(this).apply { text = "${PathUtil.formatCapacity(info.total)} in total"; textSize = 13f; setTextColor(p.foreground) })
            overview.addView(labels, LinearLayout.LayoutParams(-1, -2))
        } else {
            overview.addView(note("Reading the size…"), LinearLayout.LayoutParams(-1, -2))
        }
        if (scanning) { scanNoteView = note(scanNote); overview.addView(scanNoteView, LinearLayout.LayoutParams(-1, -2)) }
        if (result?.partial == true) overview.addView(note("Some folders are not counted."), LinearLayout.LayoutParams(-1, -2))

        // What is missing before the numbers can be complete.
        when (AccessProbe.mode(this)) {
            AccessMode.NONE -> overview.addView(row(null, "Allow access to files", "Needed to count your files", true) { AccessFlow.openAllFilesPage(this) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            AccessMode.LIMITED_MEDIA -> overview.addView(row(null, "Only photos, videos and audio are counted", "Allow all files access", true) { AccessFlow.openAllFilesPage(this) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            else -> {}
        }

        // One row per kind, always in the same order.
        val byId = slices.associateBy { it.id }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (id in Breakdown.DISPLAY_ORDER) {
            val s = byId[id]
            val kind = Category.fromId(id)
            when {
                id == Breakdown.APPS -> if (showApps) {
                    val detail = when {
                        s != null -> PathUtil.formatSize(s.bytes)
                        apps == null -> "Reading the list…"
                        else -> "Allow usage access to see sizes"
                    }
                    box.addView(row(AnalyzerColors.APPS, "Apps", detail, true) { showPage(Page.APPS) })
                }
                id == Breakdown.SYSTEM -> if (s != null) box.addView(row(AnalyzerColors.SYSTEM, s.label, PathUtil.formatSize(s.bytes), false))
                result == null -> if (kind != null && kind != Category.ARCHIVES) box.addView(row(AnalyzerColors.of(kind), if (kind == Category.OTHER) "Other" else kind.label, if (scanning) "Calculating…" else null, false))
                s != null && kind != null -> box.addView(row(AnalyzerColors.of(kind), s.label, PathUtil.formatSize(s.bytes), true) { showFiles(kind) })
            }
        }
        overview.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        // The other storages, like the SD card row of Android's storage screen.
        val others = volumes.filter { it !== volume }
        if (others.isNotEmpty()) {
            overview.addView(hairline())
            for (o in others) {
                val free = capacities[o.id]?.takeIf { it.free >= 0 }?.let { "${PathUtil.formatCapacity(it.free)} available" }
                overview.addView(row(null, volumeTitle(o), free, true) { switchVolume(o) })
            }
        }

        overview.addView(hairline())
        overview.addView(row(null, "Folders", null, true) { showPage(Page.MAP) })
        overview.addView(row(null, "Largest files", null, true) { showFiles(null) })
        val trashCount = runCatching { services.allTrash().sumOf { (_, store) -> runCatching { store.count() }.getOrDefault(0) } }.getOrDefault(0)
        overview.addView(row(null, "Recently deleted", if (trashCount == 0) "Empty" else "$trashCount items", true) { startActivity(Intent(this, TrashActivity::class.java)) })
        val own = ownCacheBytes()
        overview.addView(row(null, "Clear cache", if (own >= 0) PathUtil.formatSize(own) else null, false) { clearOwnCache() })
    }

    private fun appsTotal(): Long = apps?.let { AppFilter.total(it) { e -> e.totalBytes } }?.takeIf { usageAccess } ?: -1L

    private fun colorOf(s: Slice): Int = when (s.id) {
        Breakdown.APPS -> AnalyzerColors.APPS
        Breakdown.SYSTEM -> AnalyzerColors.SYSTEM
        else -> AnalyzerColors.of(s.category)
    }

    // ---- A kind, and the largest files -----------------------------------------------------------------

    private fun renderFiles() {
        filesBox.removeAllViews()
        val result = scan
        if (result == null) {
            filesBox.addView(note(if (scanning) scanNote else "Allow access to files to see them."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            return
        }
        val kind = filesKind
        val total = if (kind == null) result.totalBytes else result.byCategory[kind] ?: 0L
        filesBox.addView(heading(PathUtil.formatSize(total)), LinearLayout.LayoutParams(-1, -2))
        val list = result.largest[kind].orEmpty()
        if (list.isEmpty()) { filesBox.addView(note("Nothing here"), LinearLayout.LayoutParams(-1, -2)); return }
        for (node in list) filesBox.addView(fileRow(node), LinearLayout.LayoutParams(-1, dp(64)))
        if (result.partial) filesBox.addView(note("Some folders are not counted."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        filesScroll.scrollTo(0, 0)
    }

    private fun fileRow(node: ScanNode): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(8), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
            isClickable = true; isFocusable = true
            setOnClickListener { openNode(node) }
            setOnLongClickListener { nodeOptions(node); true }
        }
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, AnalyzerColors.icon(node.category), AnalyzerColors.of(node.category))) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(20) })
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = node.name; textSize = 16f; setTextColor(p.foreground); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        text.addView(TextView(this).apply {
            this.text = PathUtil.formatSize(node.size) + "  ·  " + shortPath(File(node.path).parent.orEmpty())
            textSize = 13f; setTextColor(p.secondary); maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ViewerUi.iconButton(this, R.drawable.ic_more, "Options for ${node.name}", sizeDp = 40, iconDp = 20, tint = p.secondary) { nodeOptions(node) })
        return row
    }

    private fun shortPath(path: String): String {
        val root = volume?.dir?.path ?: return path
        return if (path.startsWith(root)) volumeTitle(volume) + path.removePrefix(root) else path
    }

    // ---- Cleaning -----------------------------------------------------------------------------------------

    /** The same figure Settings shows for "Clear temporary files": opened copies, shared copies and thumbnails. */
    private fun ownCacheBytes(): Long = try {
        com.filemanager.app.fm.OpenCache.size(applicationContext) + sizeOf(com.filemanager.app.ShareCache.root(applicationContext)) + runCatching { services.thumbs.diskSize() }.getOrDefault(0L)
    } catch (_: Exception) { -1L }

    private fun sizeOf(f: File): Long = if (f.isDirectory) (f.listFiles()?.sumOf { sizeOf(it) } ?: 0L) else f.length()

    private fun clearOwnCache() {
        FmDialogs.confirm(this, "Clear File Manager's cache?", "Previews, thumbnails and temporary copies are removed. Your files are not touched.", "Clear") {
            io.execute {
                val freed = ownCacheBytes()
                com.filemanager.app.fm.OpenCache.clear(applicationContext)
                runCatching { com.filemanager.app.TempFileManager.cleanup(applicationContext) }
                runCatching { com.filemanager.app.ShareCache.root(applicationContext).deleteRecursively() }
                runCatching { services.thumbs.clearDisk() }
                services.main.post {
                    if (isFinishing) return@post
                    Toast.makeText(this, if (freed > 0) "Cleared ${PathUtil.formatSize(freed)}" else "Nothing to clear", Toast.LENGTH_SHORT).show()
                    rebuildOverview()
                }
            }
        }
    }

    private fun openUsageAccess() {
        try { startActivity(AppStorage.usageAccessIntent(this)) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) { Toast.makeText(this, "Couldn't open the Usage access page", Toast.LENGTH_LONG).show() } }
    }

    // ---- Files ----------------------------------------------------------------------------------------------

    private fun openNode(node: ScanNode) {
        if (node.isSummary) return
        if (node.isDir) { if (!node.children.isNullOrEmpty()) { mapPath.add(node); showPage(Page.MAP) }; return }
        val file = File(node.path)
        if (!file.isFile) { Toast.makeText(this, "That file is no longer there", Toast.LENGTH_SHORT).show(); return }
        ViewerOpenCoordinator.openLocal(this, listOf(file), 0, { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }, services.settings.openWithSystemChoice)
    }

    private fun nodeOptions(node: ScanNode) {
        if (node.isSummary) return
        val rows = ArrayList<ViewerUi.OptionRow>()
        rows += ViewerUi.OptionRow(if (node.isDir) "Look inside" else "Open", PathUtil.formatSize(node.size), if (node.isDir) R.drawable.ic_folder_open else R.drawable.ic_open) { openNode(node) }
        rows += ViewerUi.OptionRow("Delete", "Moves it to Recently deleted", R.drawable.ic_delete) {
            FmDialogs.confirm(this, "Delete \"${node.name}\"?", "It moves to Recently deleted and is removed for good after 30 days.", "Delete") { deleteNode(node) }
        }
        ViewerUi.showOptionsDialog(this, node.name, rows)
    }

    private fun deleteNode(node: ScanNode) {
        io.execute {
            val error = try {
                val bin = services.trashFor(node.path) ?: throw IllegalStateException("It is not on a known storage")
                bin.trash(File(node.path)); null
            } catch (e: Exception) { e.message ?: "Something went wrong" }
            services.main.post {
                if (isFinishing) return@post
                if (error != null) Toast.makeText(this, "Couldn't delete: $error", Toast.LENGTH_LONG).show()
                else { Toast.makeText(this, "Moved to Recently deleted", Toast.LENGTH_SHORT).show(); AnalyzerCache.clear(); startScan(force = true) }
            }
        }
    }

    // ---- Folders ------------------------------------------------------------------------------------------------

    private fun renderMap() {
        mapBox.removeAllViews()
        val result = scan
        if (result == null) {
            mapBox.addView(note(if (scanning) scanNote else "The folders appear once your files have been analysed."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            return
        }
        if (mapPath.isEmpty()) mapPath = arrayListOf(result.root)
        val here = mapPath.last()
        val crumbs = mapPath.mapIndexed { i, n -> if (i == 0) volumeTitle(volume) else n.name }.joinToString("  ›  ")
        mapBox.addView(TextView(this).apply { text = crumbs; textSize = 13f; setTextColor(p.secondary); setPadding(dp(24), dp(4), dp(24), dp(10)); maxLines = 2; ellipsize = TextUtils.TruncateAt.START })
        val children = here.children.orEmpty().filter { it.size > 0 }
        if (children.isEmpty()) {
            mapBox.addView(note("Nothing here takes any space."), LinearLayout.LayoutParams(-1, -2))
            return
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (n in children) list.addView(mapRow(n, here.size), LinearLayout.LayoutParams(-1, dp(60)))
        mapBox.addView(list, LinearLayout.LayoutParams(-1, -2))
        mapScroll.scrollTo(0, 0)
    }

    private fun mapRow(node: ScanNode, total: Long): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(16), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
            isClickable = !node.isSummary; isFocusable = isClickable
            setOnClickListener { openNode(node) }
            setOnLongClickListener { nodeOptions(node); !node.isSummary }
        }
        val icon = when { node.isDir -> R.drawable.ic_folder; node.isSummary -> R.drawable.ic_cat_other; else -> AnalyzerColors.icon(node.category) }
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, icon, if (node.isDir) p.accent else AnalyzerColors.of(node.category))) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(20) })
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = node.name; textSize = 16f; setTextColor(p.foreground); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
        val pct = if (total > 0) (node.size * 100.0 / total).let { if (it < 1) "<1%" else "%.0f%%".format(it) } else ""
        text.addView(TextView(this).apply { this.text = pct; textSize = 13f; setTextColor(p.secondary) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply { this.text = PathUtil.formatSize(node.size); textSize = 14f; setTextColor(p.secondary) })
        if (node.isDir && !node.children.isNullOrEmpty()) row.addView(chevron(), LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        else row.addView(View(this), LinearLayout.LayoutParams(dp(28), dp(20)))
        return row
    }

    // ---- Apps ---------------------------------------------------------------------------------------------------

    private fun appsControls(): View {
        val search = EditText(this).apply {
            hint = "Search apps"; setHintTextColor(p.tertiary); setTextColor(p.foreground); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            background = GradientDrawable().apply { setColor(p.surfaceRaised); cornerRadius = dp(12).toFloat() }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { appQuery = s?.toString().orEmpty(); updateApps() }
            })
        }
        val sortValue = TextView(this).apply { textSize = 15f; setTextColor(p.accent); typeface = UvFont.medium; text = appSort.label }
        val sortRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
            isClickable = true; isFocusable = true
            addView(TextView(this@StorageAnalyzerActivity).apply { text = "Sort by"; textSize = 15f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(sortValue)
            setOnClickListener {
                val sorts = AppSort.values()
                ViewerUi.showChoiceDialog(this@StorageAnalyzerActivity, "Sort by", sorts.map { ViewerUi.ChoiceOption(it.label) }, sorts.indexOf(appSort)) { i ->
                    appSort = sorts[i]; sortValue.text = appSort.label; updateApps()
                }
            }
        }
        val systemSwitch = SwitchCompat(this).apply {
            isChecked = showSystem
            setOnCheckedChangeListener { _, on -> showSystem = on; updateApps() }
        }
        val systemRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
            isClickable = true; isFocusable = true
            addView(TextView(this@StorageAnalyzerActivity).apply { text = "Show system apps"; textSize = 15f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(systemSwitch)
            setOnClickListener { systemSwitch.toggle() }
        }
        // One button above the list: clear the cache of every app, as far as Android allows (see clearAllCache).
        val clearSize = TextView(this).apply { textSize = 14f; setTextColor(p.onAccent); alpha = 0.85f; maxLines = 1 }
        clearAllSize = clearSize
        val clearAll = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, GradientDrawable().apply { setColor(p.accent); cornerRadius = dp(26).toFloat() }, 26, p.ripple)
            isClickable = true; isFocusable = true
            setPadding(dp(20), 0, dp(20), 0)
            contentDescription = "Clear all cache"
            setOnClickListener { clearAllCache() }
            addView(ImageView(this@StorageAnalyzerActivity).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, R.drawable.ic_delete, p.onAccent)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(this@StorageAnalyzerActivity).apply { text = "Clear all cache"; textSize = 16f; setTextColor(p.onAccent); typeface = UvFont.medium; maxLines = 1 },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            addView(clearSize)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(clearAll, LinearLayout.LayoutParams(-1, dp(52)).apply { marginStart = dp(16); marginEnd = dp(16); topMargin = dp(8); bottomMargin = dp(8) })
            addView(search, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(16); marginEnd = dp(16); topMargin = dp(4); bottomMargin = dp(4) })
            addView(sortRow, LinearLayout.LayoutParams(-1, dp(48)))
            addView(systemRow, LinearLayout.LayoutParams(-1, dp(48)))
        }
    }

    private fun updateApps() {
        val all = apps
        val list = if (all == null) emptyList() else AppFilter.apply(all, showSystem, appQuery, appSort)
        appAdapter.submit(list)
        val cacheTotal = if (all != null && usageAccess) AppFilter.total(all) { it.cacheBytes } else -1L
        clearAllSize?.text = if (cacheTotal > 0) PathUtil.formatSize(cacheTotal) else ""
        appsNote.text = when {
            appsLoading -> "Reading the installed apps…"
            all == null -> ""
            !usageAccess -> "Allow usage access to see data and cache sizes."
            else -> "${list.size} apps · ${PathUtil.formatSize(AppFilter.total(list) { it.totalBytes }.coerceAtLeast(0))} together"
        }
        if (all != null && !usageAccess) {
            appsNote.setOnClickListener { openUsageAccess() }
            appsNote.setTextColor(p.accent)
        } else { appsNote.setOnClickListener(null); appsNote.setTextColor(p.secondary) }
    }

    /** Android's own page for [app]: its Storage has Clear cache and Clear data, and the page itself has Open and Uninstall. False when it would not open. */
    private fun openAppInfo(app: AppEntry, hint: String? = null): Boolean {
        return try {
            reloadAppsOnResume = true
            startActivity(AppStorage.appInfoIntent(app.packageName))
            if (hint != null) Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
            true
        } catch (_: Exception) {
            reloadAppsOnResume = false
            Toast.makeText(this, "Couldn't open the app's page", Toast.LENGTH_SHORT).show()
            false
        }
    }

    // ---- Clear all cache ----------------------------------------------------------------------------------------
    // Android does not let one app empty another app's cache: only Android's own screens do. So this does what an app is allowed to do and
    // makes it as short as it can be:
    //  1. Android 11 and newer, with all-files access: Android's own "clear cached data" dialog, which clears what apps keep in shared storage.
    //     It has to be started for a result (the system shows who is asking), which is what the first version of this button did not do.
    //  2. Android's own page for the app with the biggest cache, then the next one, and so on: each is Storage, then Clear cache. It goes on
    //     by itself while the person keeps clearing and stops as soon as one page is left without clearing.

    private fun cacheTotal(list: List<AppEntry>) = AppFilter.total(list) { it.cacheBytes }.coerceAtLeast(0)

    private fun clearAllCache() {
        val list = apps
        if (!usageAccess || list == null) {
            // Without Usage access Android does not say how big any cache is, so there is nothing to go by.
            Toast.makeText(this, "Allow usage access, then tap Clear all cache again", Toast.LENGTH_LONG).show()
            openUsageAccess()
            return
        }
        cacheAtStart = cacheTotal(list)
        cacheQueue.clear(); cacheWatching = null
        val system = AppStorage.clearAllExternalCachesIntent()
        // Android's dialog is offered once while this screen is open: where it has nothing to clear it would only come back again and again.
        if (!dialogShown && system != null && AccessProbe.mode(this) == AccessMode.FULL && system.resolveActivity(packageManager) != null) {
            try {
                dialogShown = true; cacheStep = CacheStep.DIALOG
                systemCacheDialog.launch(system)
                return
            } catch (_: Exception) { cacheStep = CacheStep.NONE }
        }
        beginAppPages()
    }

    /** Back from Android's dialog: say what it cleared, then go on to the apps that still hold a cache (unless the dialog was declined). */
    private fun afterSystemDialog() {
        if (cacheStep != CacheStep.DIALOG) return
        val list = apps
        val freed = if (list != null) (cacheAtStart - cacheTotal(list)).coerceAtLeast(0) else 0L
        if (freed > 0) Toast.makeText(this, "Cleared ${PathUtil.formatSize(freed)}", Toast.LENGTH_SHORT).show()
        if (dialogDeclined && freed <= 0) { cacheStep = CacheStep.NONE; return }
        beginAppPages()
    }

    private fun beginAppPages() {
        val list = apps?.let { AppFilter.withCache(it) }.orEmpty()
        if (list.isEmpty()) {
            cacheStep = CacheStep.NONE
            Toast.makeText(this, "No cache left to clear", Toast.LENGTH_SHORT).show()
            return
        }
        cacheQueue.clear(); cacheQueue.addAll(list.map { it.packageName })
        cacheStep = CacheStep.APP_PAGE
        openNextAppPage()
    }

    private fun openNextAppPage() {
        val all = apps
        while (all != null) {
            val pkg = cacheQueue.removeFirstOrNull() ?: break
            val app = all.firstOrNull { it.packageName == pkg } ?: continue
            cacheWatching = app.packageName to app.cacheBytes
            val left = cacheQueue.size
            if (openAppInfo(app, "${app.label}: Storage, then Clear cache" + if (left > 0) " · $left more" else "")) return
            break
        }
        endCacheRun()
    }

    /** Back from an app's page during "Clear all cache": the next app if this one's cache is smaller now, otherwise the person is done. */
    private fun afterAppPage() {
        val (pkg, before) = cacheWatching ?: return
        cacheWatching = null
        if (cacheStep != CacheStep.APP_PAGE) return
        val now = apps?.firstOrNull { it.packageName == pkg }?.cacheBytes ?: 0L
        if (now < before) openNextAppPage() else endCacheRun()
    }

    private fun endCacheRun() {
        val list = apps
        val freed = if (list != null) (cacheAtStart - cacheTotal(list)).coerceAtLeast(0) else 0L
        cacheStep = CacheStep.NONE; cacheQueue.clear(); cacheWatching = null
        if (freed > 0) Toast.makeText(this, "Cleared ${PathUtil.formatSize(freed)}", Toast.LENGTH_SHORT).show()
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppAdapter.Holder>() {
        private var list: List<AppEntry> = emptyList()
        fun submit(next: List<AppEntry>) { list = next; notifyDataSetChanged() }
        inner class Holder(val row: LinearLayout, val icon: ImageView, val name: TextView, val sub: TextView, val size: TextView) : RecyclerView.ViewHolder(row) { var token: String? = null }

        override fun getItemCount() = list.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(this@StorageAnalyzerActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), 0, dp(24), 0)
                layoutParams = RecyclerView.LayoutParams(-1, dp(64))
                background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
                isClickable = true; isFocusable = true
            }
            val icon = ImageView(this@StorageAnalyzerActivity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val name = TextView(this@StorageAnalyzerActivity).apply { textSize = 16f; setTextColor(p.foreground); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val sub = TextView(this@StorageAnalyzerActivity).apply { textSize = 13f; setTextColor(p.secondary); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val size = TextView(this@StorageAnalyzerActivity).apply { textSize = 14f; setTextColor(p.secondary) }
            val text = LinearLayout(this@StorageAnalyzerActivity).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(sub) }
            row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(16) })
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(size, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            return Holder(row, icon, name, sub, size)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val app = list[position]
            h.name.text = app.label
            h.size.text = if (app.totalBytes >= 0) PathUtil.formatSize(app.totalBytes) else "–"
            h.sub.text = when {
                usageAccess && app.cacheBytes > 0 -> "Cache ${PathUtil.formatSize(app.cacheBytes)}" + if (app.isSystem) " · system" else ""
                app.isSystem -> "System app"
                else -> app.packageName
            }
            h.token = app.packageName
            h.icon.setImageDrawable(icons.get(app.packageName))
            if (icons.get(app.packageName) == null) {
                val pkg = app.packageName
                io.execute {
                    val d = try { packageManager.getApplicationIcon(pkg) } catch (_: Exception) { null } ?: return@execute
                    icons.put(pkg, d)
                    services.main.post { if (h.token == pkg) h.icon.setImageDrawable(d) }
                }
            }
            h.row.setOnClickListener { openAppInfo(app) }
        }
    }

    // ---- Small views ----------------------------------------------------------------------------------------------

    /** The storage's name, or a size, at the top of a page: the same weight as the page title. */
    private fun heading(text: String) = TextView(this).apply {
        this.text = text; textSize = 18f; setTextColor(p.foreground); typeface = UvFont.medium
        setPadding(dp(24), dp(12), dp(24), dp(14))
    }

    private fun note(text: String) = TextView(this).apply { this.text = text; textSize = 13f; setTextColor(p.secondary); setPadding(dp(24), dp(8), dp(24), 0) }

    private fun hairline() = View(this).apply { setBackgroundColor(p.hairline) }.also { it.layoutParams = LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(24); marginEnd = dp(24); topMargin = dp(8); bottomMargin = dp(8) } }

    private fun chevron() = ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** One flat row: an optional colour dot, a name, a value under it, and a chevron when it leads somewhere. */
    private fun row(dot: Int?, name: String, detail: String?, chevron: Boolean, onClick: (() -> Unit)? = null): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(24), dp(8), dp(20), dp(8))
            if (onClick != null) {
                background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
                isClickable = true; isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        if (dot != null) {
            val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dot) }
            row.addView(View(this).apply { background = circle }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(20) })
        }
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = name; textSize = 16f; setTextColor(p.foreground) })
        if (!detail.isNullOrEmpty()) text.addView(TextView(this).apply { this.text = detail; textSize = 13f; setTextColor(p.secondary) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        if (chevron) row.addView(chevron(), LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        return row
    }

}

/** The last analysis of each storage, kept in memory for a few minutes so that coming back to the screen is instant. */
object AnalyzerCache {
    const val FRESH_MS = 5 * 60_000L
    class Entry(val result: ScanResult, val at: Long)
    private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    fun get(id: String): Entry? = map[id]
    fun put(id: String, result: ScanResult) { map[id] = Entry(result, System.currentTimeMillis()) }
    fun clear() = map.clear()
}
