package com.filemanager.app.analyzer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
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
import com.filemanager.app.fm.UsageBar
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
 * Storage analyzer: what takes the space, and ways to free it.
 *  - Overview: used and free space, divided into apps, pictures, videos, audio, documents and so on, the largest files, and cleaning shortcuts.
 *  - Map: the folders of the storage as a treemap; tap a tile to go into a folder.
 *  - Apps: every installed app with its size, with a switch for system apps; opens Android's own page for an app, where its cache is cleared.
 * Android does not let one app clear another app's cache or data directly, so this screen never pretends to: it opens the system's own
 * screens (and, on Android 11 and newer with all-files access, Android's own "clear all cached data" dialog).
 */
class StorageAnalyzerActivity : AppCompatActivity() {

    private lateinit var services: AppServices
    private lateinit var p: UvPalette
    private val io = Executors.newFixedThreadPool(2, SafeThreads.factory("uv-analyzer"))
    private var scanToken = 0
    @Volatile private var cancelScan = false

    private var volumes: List<VolumeInfo> = emptyList()
    private var volume: VolumeInfo? = null
    private var capacity: StorageInfo? = null
    private var scan: ScanResult? = null
    private var scanning = false
    private var scanNote = ""
    private var apps: List<AppEntry>? = null
    private var appsLoading = false
    private var usageAccess = false

    private var tab = 0
    private var mapPath = ArrayList<ScanNode>()
    private var categoryFilter: String? = null
    private var showSystem = false
    private var appQuery = ""
    private var appSort = AppSort.SIZE

    private lateinit var tabViews: List<TextView>
    private lateinit var overview: LinearLayout
    private lateinit var overviewScroll: ScrollView
    private lateinit var mapBox: LinearLayout
    private lateinit var mapScroll: ScrollView
    private lateinit var appsBox: LinearLayout
    private lateinit var appList: RecyclerView
    private lateinit var appAdapter: AppAdapter
    private lateinit var appsNote: TextView
    private lateinit var title: TextView
    private val icons = object : LruCache<String, android.graphics.drawable.Drawable>(96) {}

    private val clearCache = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        when (result.resultCode) {
            Activity.RESULT_OK -> { Toast.makeText(this, "Cache cleared", Toast.LENGTH_SHORT).show(); loadCapacity(); rebuildOverview() }
            Activity.RESULT_CANCELED -> { }
            else -> Toast.makeText(this, "Android couldn't clear everything", Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        p = UvPalette.from(this)

        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        val refresh = ViewerUi.iconButton(this, R.drawable.ic_reload, "Analyse again") { startScan(force = true); if (tab == 2) loadApps(force = true) }
        title = TextView(this).apply { text = "Storage analyzer"; textSize = 22f; setTextColor(p.foreground); typeface = UvFont.medium }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            addView(refresh)
        }

        val labels = listOf("Overview", "Map", "Apps")
        tabViews = labels.mapIndexed { i, label ->
            TextView(this).apply {
                text = label; textSize = 14.5f; gravity = Gravity.CENTER; typeface = UvFont.medium
                setPadding(dp(8), dp(9), dp(8), dp(9))
                isClickable = true; isFocusable = true
                setOnClickListener { selectTab(i) }
            }
        }
        val tabRow = LinearLayout(this).apply {
            setPadding(dp(16), dp(2), dp(16), dp(8))
            tabViews.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(8) }) }
        }

        overview = column()
        overviewScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(overview, FrameLayout.LayoutParams(-1, -2)) }
        mapBox = column()
        mapScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(mapBox, FrameLayout.LayoutParams(-1, -2)) }
        appAdapter = AppAdapter()
        appList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@StorageAnalyzerActivity); adapter = appAdapter
            clipToPadding = false; setPadding(0, 0, 0, dp(16)); overScrollMode = View.OVER_SCROLL_NEVER
        }
        appsNote = TextView(this).apply { textSize = 13f; setTextColor(p.secondary); setPadding(dp(20), dp(4), dp(20), dp(8)) }
        appsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appsControls(), LinearLayout.LayoutParams(-1, -2))
            addView(appsNote, LinearLayout.LayoutParams(-1, -2))
            addView(appList, LinearLayout.LayoutParams(-1, 0, 1f))
        }

        val content = FrameLayout(this).apply {
            addView(overviewScroll, FrameLayout.LayoutParams(-1, -1))
            addView(mapScroll, FrameLayout.LayoutParams(-1, -1))
            addView(appsBox, FrameLayout.LayoutParams(-1, -1))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(tabRow, LinearLayout.LayoutParams(-1, -2))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        WidthCap.install(root, content)
        ViewerUi.padForSystemBars(root)
        // Back goes up a folder on the Map tab, then to the Overview, then leaves.
        BackPolicy.install(
            this,
            BackLayer("map-folder", { tab == 1 && mapPath.size > 1 }) { mapPath.removeAt(mapPath.size - 1); renderMap() },
            BackLayer("tab", { tab != 0 }) { selectTab(0) }
        )
        selectTab(0)
        volumes = VolumeCatalog.detect(this)
        volume = volumes.firstOrNull()
        loadCapacity()
        startScan(force = false)
    }

    override fun onResume() {
        super.onResume()
        // Back from the Usage access page or from the all-files page: ask again what is allowed.
        val now = AppStorage.hasUsageAccess(this)
        if (now != usageAccess) { usageAccess = now; apps = null; if (tab == 2) loadApps(force = true) }
        rebuildOverview()
    }

    override fun onDestroy() { cancelScan = true; scanToken++; io.shutdownNow(); super.onDestroy() }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

    // ---- Tabs -------------------------------------------------------------------------------------------

    private fun selectTab(i: Int) {
        tab = i
        tabViews.forEachIndexed { index, v ->
            val on = index == i
            v.setTextColor(if (on) p.onAccent else p.foreground)
            v.background = if (on) ViewerUi.pillBackground(this, true) else ViewerUi.pillBackground(this, false)
        }
        overviewScroll.visibility = if (i == 0) View.VISIBLE else View.GONE
        mapScroll.visibility = if (i == 1) View.VISIBLE else View.GONE
        appsBox.visibility = if (i == 2) View.VISIBLE else View.GONE
        when (i) {
            0 -> rebuildOverview()
            1 -> renderMap()
            2 -> if (apps == null) loadApps(force = false) else updateApps()
        }
    }

    // ---- Loading ----------------------------------------------------------------------------------------

    private fun loadCapacity() {
        val v = volume ?: return
        io.execute {
            val info = VolumeCatalog.capacity(this, v)
            services.main.post { if (!isFinishing) { capacity = info; rebuildOverview() } }
        }
    }

    private fun startScan(force: Boolean) {
        val v = volume ?: return
        val cached = AnalyzerCache.get(v.id)
        if (!force && cached != null && System.currentTimeMillis() - cached.at < AnalyzerCache.FRESH_MS) { showScan(cached.result); return }
        if (AccessProbe.mode(this) == AccessMode.NONE) { scan = null; scanning = false; rebuildOverview(); return }
        val mine = ++scanToken
        cancelScan = false
        scanning = true; scanNote = "Looking through your files…"
        rebuildOverview()
        io.execute {
            val android = File(v.dir, "Android").path
            val result = StorageScan().run(
                v.dir, downloadsDir = File(v.dir, "Download"),
                skip = { it.path == File(android, "data").path || it.path == File(android, "obb").path },
                cancelled = { cancelScan || mine != scanToken },
                progress = { files, bytes -> services.main.post { if (mine == scanToken && !isFinishing) { scanNote = "Looking through your files… %,d files, %s".format(files, PathUtil.formatSize(bytes)); rebuildOverview() } } }
            )
            if (mine != scanToken) return@execute
            if (!result.partial) AnalyzerCache.put(v.id, result)
            services.main.post { if (mine == scanToken && !isFinishing) showScan(result) }
        }
    }

    private fun showScan(result: ScanResult) {
        scan = result; scanning = false
        mapPath = arrayListOf(result.root)
        rebuildOverview()
        if (tab == 1) renderMap()
    }

    private fun loadApps(force: Boolean) {
        if (appsLoading) return
        if (!force && apps != null) { updateApps(); return }
        appsLoading = true
        usageAccess = AppStorage.hasUsageAccess(this)
        updateApps()
        io.execute {
            val list = try { AppStorage.loadAll(this, usageAccess) } catch (e: Exception) { emptyList() }
            services.main.post { if (!isFinishing) { apps = list; appsLoading = false; updateApps(); rebuildOverview() } }
        }
    }

    // ---- Overview ---------------------------------------------------------------------------------------

    private fun rebuildOverview() {
        if (!::overview.isInitialized) return
        overview.removeAllViews()
        val info = capacity
        val result = scan

        // Which storage.
        if (volumes.size > 1) {
            val row = LinearLayout(this).apply { setPadding(0, dp(2), 0, dp(10)) }
            for (v in volumes) {
                val chip = ViewerUi.chip(this, v.label) { if (v !== volume) { volume = v; capacity = null; scan = null; mapPath.clear(); loadCapacity(); startScan(force = false) } }
                if (v === volume) { chip.setTextColor(p.onAccent); chip.background = ViewerUi.pillBackground(this, true) }
                row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            }
            overview.addView(row)
        }

        // Used and free.
        val card = panel()
        val used = info?.used ?: -1L
        card.addView(TextView(this).apply {
            text = if (info != null && info.total > 0) "${PathUtil.formatCapacity(used.coerceAtLeast(0))} used of ${PathUtil.formatCapacity(info.total)}" else "Reading the size…"
            textSize = 20f; setTextColor(p.foreground); typeface = UvFont.medium
        })
        val parts = ArrayList<StackedBar.Part>()
        val slices = if (result != null) Breakdown.build(used, result.byCategory, appsTotal()) else emptyList()
        if (info != null && info.total > 0) {
            for (s in slices) parts += StackedBar.Part(s.bytes.toFloat() / info.total, colorOf(s))
            card.addView(StackedBar(this, p.hairline).apply { set(parts) }, LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(12) })
            card.addView(TextView(this).apply { text = "${PathUtil.formatCapacity(info.free)} free"; textSize = 14f; setTextColor(p.secondary) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
        overview.addView(card, LinearLayout.LayoutParams(-1, -2))

        // Needs the permission, or is working.
        if (AccessProbe.mode(this) == AccessMode.NONE) {
            overview.addView(infoCard("Allow access to files", "Needed to add up your files.", "Allow") { AccessFlow.openAllFilesPage(this) })
        } else if (AccessProbe.mode(this) == AccessMode.LIMITED_MEDIA) {
            overview.addView(infoCard("Only photos, videos and audio are counted", "Allow all files access to count the rest.", "Allow") { AccessFlow.openAllFilesPage(this) })
        }
        if (scanning) overview.addView(noteView(scanNote), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        if (result?.partial == true) overview.addView(noteView("Some folders are not counted."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        // By kind.
        if (slices.isNotEmpty()) {
            overview.addView(sectionTitle("What takes the space"))
            val box = panel(0)
            for ((index, s) in slices.withIndex()) {
                box.addView(sliceRow(s, info?.total ?: 0), LinearLayout.LayoutParams(-1, dp(56)))
                if (index < slices.lastIndex) box.addView(hairline())
            }
            overview.addView(box, LinearLayout.LayoutParams(-1, -2))
            val downloads = result?.downloadsBytes ?: 0L
            if (downloads > 0) overview.addView(noteView("Downloads folder: ${PathUtil.formatSize(downloads)}"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            if (!usageAccess) overview.addView(infoCard("Apps are not counted yet", "Allow usage access to see app sizes.", "Allow usage access") { openUsageAccess() })
        }

        // Largest files.
        val largest = result?.largest?.get(categoryFilter?.let { id -> Category.fromId(id) })
        if (result != null && !largest.isNullOrEmpty()) {
            val filterLabel = categoryFilter?.let { Category.fromId(it)?.label }
            overview.addView(sectionTitle(if (filterLabel == null) "Largest files" else "Largest files · $filterLabel"))
            val box = panel(0)
            val shown = largest.take(15)
            for ((index, node) in shown.withIndex()) {
                box.addView(fileRow(node), LinearLayout.LayoutParams(-1, dp(60)))
                if (index < shown.lastIndex) box.addView(hairline())
            }
            overview.addView(box, LinearLayout.LayoutParams(-1, -2))
        }

        // Free up space.
        overview.addView(sectionTitle("Free up space"))
        val clean = panel(0)
        val own = ownCacheBytes()
        clean.addView(actionRow("Clear File Manager's cache", if (own >= 0) PathUtil.formatSize(own) else null, R.drawable.ic_delete) { clearOwnCache() })
        clean.addView(hairline())
        val trashCount = runCatching { services.allTrash().sumOf { (_, store) -> runCatching { store.count() }.getOrDefault(0) } }.getOrDefault(0)
        clean.addView(actionRow("Recently deleted", if (trashCount == 0) "Empty" else "$trashCount items", R.drawable.ic_cat_other) { startActivity(Intent(this, TrashActivity::class.java)) })
        clean.addView(hairline())
        clean.addView(actionRow("Clear the cache of all apps", cacheAllNote(), R.drawable.ic_cat_file) { clearAllAppCaches() })
        clean.addView(hairline())
        clean.addView(actionRow("Apps by size", null, R.drawable.ic_cat_apk) { selectTab(2) })
        clean.addView(hairline())
        clean.addView(actionRow("Android storage settings", null, R.drawable.ic_settings) { openSystemStorage() })
        overview.addView(clean, LinearLayout.LayoutParams(-1, -2))
    }

    private fun appsTotal(): Long = apps?.let { AppFilter.total(it) { e -> e.totalBytes } }?.takeIf { usageAccess } ?: -1L

    private fun colorOf(s: Slice): Int = when (s.id) {
        Breakdown.APPS -> AnalyzerColors.APPS
        Breakdown.SYSTEM -> AnalyzerColors.SYSTEM
        else -> AnalyzerColors.of(s.category)
    }

    private fun sliceRow(s: Slice, total: Long): View {
        val on = categoryFilter != null && categoryFilter == s.id
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, if (on) rounded(p.selection, 12) else null, 12)
            isClickable = s.category != null || s.id == Breakdown.APPS; isFocusable = isClickable
            setOnClickListener {
                when {
                    s.id == Breakdown.APPS -> selectTab(2)
                    s.category != null -> { categoryFilter = if (categoryFilter == s.id) null else s.id; rebuildOverview() }
                }
            }
        }
        row.addView(View(this).apply { background = rounded(colorOf(s), 4) }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(14) })
        row.addView(TextView(this).apply { text = s.label; textSize = 15.5f; setTextColor(p.foreground) }, LinearLayout.LayoutParams(0, -2, 1f))
        val pct = if (total > 0) " · ${(s.bytes * 100.0 / total).let { if (it < 1) "<1" else "%.0f".format(it) }}%" else ""
        row.addView(TextView(this).apply { text = PathUtil.formatSize(s.bytes) + pct; textSize = 14f; setTextColor(p.secondary) })
        return row
    }

    private fun fileRow(node: ScanNode): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 12)
            isClickable = true; isFocusable = true
            setOnClickListener { openNode(node) }
            setOnLongClickListener { nodeOptions(node); true }
        }
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, AnalyzerColors.icon(node.category), AnalyzerColors.of(node.category))) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) })
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = node.name; textSize = 15f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        text.addView(TextView(this).apply { this.text = shortPath(File(node.path).parent.orEmpty()); textSize = 12.5f; setTextColor(p.tertiary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.START })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply { this.text = PathUtil.formatSize(node.size); textSize = 14f; setTextColor(p.secondary) })
        row.addView(ViewerUi.iconButton(this, R.drawable.ic_more, "Options for ${node.name}", sizeDp = 40, iconDp = 20) { nodeOptions(node) })
        return row
    }

    private fun shortPath(path: String): String {
        val root = volume?.dir?.path ?: return path
        return if (path.startsWith(root)) (volume?.label ?: "Storage") + path.removePrefix(root) else path
    }

    private fun actionRow(label: String, detail: String?, icon: Int, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(10))
            minimumHeight = dp(60)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 12)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, icon, p.accent)) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) })
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = label; textSize = 15.5f; setTextColor(p.foreground) })
        if (!detail.isNullOrEmpty()) text.addView(TextView(this).apply { this.text = detail; textSize = 13f; setTextColor(p.secondary) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
        return row
    }

    private fun infoCard(titleText: String, message: String, button: String, onClick: () -> Unit): View {
        val card = panel()
        card.addView(TextView(this).apply { text = titleText; textSize = 15.5f; setTextColor(p.foreground); typeface = UvFont.medium })
        card.addView(TextView(this).apply { text = message; textSize = 13.5f; setTextColor(p.secondary) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        card.addView(ViewerUi.pillButton(this, button, primary = true) { onClick() }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        (card.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = dp(10)
        return LinearLayout(this).apply { setPadding(0, dp(10), 0, 0); addView(card, LinearLayout.LayoutParams(-1, -2)) }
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

    private fun cacheAllNote(): String? = when {
        Build.VERSION.SDK_INT < 30 -> "Needs Android 11 or newer"
        AccessProbe.mode(this) != AccessMode.FULL -> "Needs all files access"
        else -> null
    }

    private fun clearAllAppCaches() {
        val intent = AppStorage.clearAllExternalCachesIntent()
        if (intent == null) { Toast.makeText(this, "Needs Android 11 or newer", Toast.LENGTH_LONG).show(); return }
        if (AccessProbe.mode(this) != AccessMode.FULL) { AccessFlow.explain(this, AccessProbe.mode(this), { }); return }
        FmDialogs.confirm(
            this, "Clear the cache of all apps?",
            "Android asks you to confirm next. Only the cache apps keep in shared storage is cleared. For one app's own cache, open it on the Apps tab.",
            "Continue"
        ) { try { clearCache.launch(intent) } catch (_: ActivityNotFoundException) { openSystemStorage() } }
    }

    private fun openSystemStorage() {
        try { startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) { Toast.makeText(this, "Couldn't open Android's storage settings", Toast.LENGTH_SHORT).show() } }
    }

    private fun openUsageAccess() {
        try { startActivity(AppStorage.usageAccessIntent(this)) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) { Toast.makeText(this, "Couldn't open the Usage access page", Toast.LENGTH_LONG).show() } }
    }

    // ---- Files ----------------------------------------------------------------------------------------------

    private fun openNode(node: ScanNode) {
        if (node.isSummary) return
        if (node.isDir) { if (!node.children.isNullOrEmpty()) { mapPath.add(node); selectTab(1) }; return }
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

    // ---- Map ----------------------------------------------------------------------------------------------------

    private fun renderMap() {
        mapBox.removeAllViews()
        val result = scan
        if (result == null) {
            mapBox.addView(noteView(if (scanning) scanNote else "The map appears once your files have been analysed."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            return
        }
        if (mapPath.isEmpty()) mapPath = arrayListOf(result.root)
        val here = mapPath.last()
        val crumbs = mapPath.mapIndexed { i, n -> if (i == 0) (volume?.label ?: "Storage") else n.name }.joinToString("  ›  ")
        mapBox.addView(TextView(this).apply { text = crumbs; textSize = 13.5f; setTextColor(p.secondary); setPadding(0, dp(2), 0, dp(8)) })
        val children = here.children.orEmpty().filter { it.size > 0 }
        if (children.isEmpty()) {
            mapBox.addView(noteView("Nothing here takes any space."), LinearLayout.LayoutParams(-1, -2))
            return
        }
        val shown = children.take(MAP_TILES)
        val rest = children.drop(MAP_TILES)
        val tiles = ArrayList<TreemapTile>()
        var folderIndex = 0
        for (n in shown) tiles += TreemapTile(n, if (n.isDir) AnalyzerColors.folder(folderIndex++) else if (n.isSummary) AnalyzerColors.SYSTEM else AnalyzerColors.of(n.category))
        if (rest.isNotEmpty()) tiles += TreemapTile(ScanNode("${rest.size} more", here.path, false, rest.sumOf { it.size }, null, null, smaller = rest.size), AnalyzerColors.SYSTEM)
        val view = TreemapView(this).apply {
            setTiles(tiles)
            onTap = { openNode(it.node) }
            onLongPress = { nodeOptions(it.node) }
        }
        mapBox.addView(view, LinearLayout.LayoutParams(-1, (resources.displayMetrics.widthPixels * 0.85f).toInt().coerceIn(dp(240), dp(440))))
        val box = panel(0)
        for ((i, n) in children.withIndex()) {
            box.addView(mapRow(n, here.size), LinearLayout.LayoutParams(-1, dp(60)))
            if (i < children.lastIndex) box.addView(hairline())
        }
        mapBox.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        mapScroll.scrollTo(0, 0)
    }

    private fun mapRow(node: ScanNode, total: Long): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(8), 0)
            background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 12)
            isClickable = !node.isSummary; isFocusable = isClickable
            setOnClickListener { openNode(node) }
            setOnLongClickListener { nodeOptions(node); !node.isSummary }
        }
        val icon = when { node.isDir -> R.drawable.ic_folder; node.isSummary -> R.drawable.ic_cat_other; else -> AnalyzerColors.icon(node.category) }
        row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, icon, if (node.isDir) p.accent else AnalyzerColors.of(node.category))) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) })
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(TextView(this).apply { this.text = node.name; textSize = 15f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        val pct = if (total > 0) (node.size * 100.0 / total).let { if (it < 1) "<1%" else "%.0f%%".format(it) } else ""
        text.addView(TextView(this).apply { this.text = pct; textSize = 12.5f; setTextColor(p.tertiary) })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply { this.text = PathUtil.formatSize(node.size); textSize = 14f; setTextColor(p.secondary) })
        if (node.isDir && !node.children.isNullOrEmpty()) row.addView(ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@StorageAnalyzerActivity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
        else row.addView(View(this), LinearLayout.LayoutParams(dp(24), dp(24)))
        return row
    }

    // ---- Apps ---------------------------------------------------------------------------------------------------

    private fun appsControls(): View {
        val search = EditText(this).apply {
            hint = "Search apps"; setHintTextColor(p.tertiary); setTextColor(p.foreground); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            background = ViewerUi.glass(this@StorageAnalyzerActivity, 14, ViewerUi.Glass.PANEL)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { appQuery = s?.toString().orEmpty(); updateApps() }
            })
        }
        val sortRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            for (s in AppSort.values()) {
                val chip = ViewerUi.chip(this@StorageAnalyzerActivity, s.label) { appSort = s; updateSortChips(this); updateApps() }
                addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            }
            addView(View(this@StorageAnalyzerActivity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(TextView(this@StorageAnalyzerActivity).apply { text = "System apps"; textSize = 13.5f; setTextColor(p.secondary) })
            addView(SwitchCompat(this@StorageAnalyzerActivity).apply {
                isChecked = showSystem
                setOnCheckedChangeListener { _, on -> showSystem = on; updateApps() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        updateSortChips(sortRow)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(4))
            addView(search, LinearLayout.LayoutParams(-1, -2))
            addView(sortRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
    }

    private fun updateSortChips(row: LinearLayout) {
        for ((i, s) in AppSort.values().withIndex()) {
            val chip = row.getChildAt(i) as? TextView ?: continue
            val on = s == appSort
            chip.setTextColor(if (on) p.onAccent else p.foreground)
            chip.background = ViewerUi.pillBackground(this, on)
        }
    }

    private fun updateApps() {
        val all = apps
        val list = if (all == null) emptyList() else AppFilter.apply(all, showSystem, appQuery, appSort)
        appAdapter.submit(list)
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

    private fun appOptions(app: AppEntry) {
        val rows = ArrayList<ViewerUi.OptionRow>()
        val sizes = if (usageAccess && app.dataBytes >= 0)
            "App ${PathUtil.formatSize(maxOf(app.appBytes, 0))} · data ${PathUtil.formatSize(maxOf(app.dataBytes - maxOf(app.cacheBytes, 0), 0))} · cache ${PathUtil.formatSize(maxOf(app.cacheBytes, 0))}"
        else "App file ${PathUtil.formatSize(maxOf(app.appBytes, 0))}"
        rows += ViewerUi.OptionRow(sizes, app.packageName, R.drawable.ic_info) { }
        rows += ViewerUi.OptionRow("Clear cache or data", null, R.drawable.ic_settings) {
            try { startActivity(AppStorage.appInfoIntent(app.packageName)) } catch (_: Exception) { Toast.makeText(this, "Couldn't open the app's page", Toast.LENGTH_SHORT).show() }
        }
        val launch = packageManager.getLaunchIntentForPackage(app.packageName)
        if (launch != null && app.packageName != packageName) rows += ViewerUi.OptionRow("Open the app", null, R.drawable.ic_open) { try { startActivity(launch) } catch (_: Exception) { } }
        if (!app.isSystem && app.packageName != packageName) rows += ViewerUi.OptionRow("Uninstall", "Android asks you to confirm", R.drawable.ic_delete) {
            try { startActivity(AppStorage.uninstallIntent(app.packageName)) } catch (_: Exception) { Toast.makeText(this, "Couldn't start the uninstall", Toast.LENGTH_SHORT).show() }
        }
        ViewerUi.showOptionsDialog(this, app.label, rows)
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppAdapter.Holder>() {
        private var list: List<AppEntry> = emptyList()
        fun submit(next: List<AppEntry>) { list = next; notifyDataSetChanged() }
        inner class Holder(val row: LinearLayout, val icon: ImageView, val name: TextView, val sub: TextView, val size: TextView) : RecyclerView.ViewHolder(row) { var token: String? = null }

        override fun getItemCount() = list.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(this@StorageAnalyzerActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), 0, dp(20), 0)
                layoutParams = RecyclerView.LayoutParams(-1, dp(64))
                background = ViewerUi.ripple(this@StorageAnalyzerActivity, null, 0)
                isClickable = true; isFocusable = true
            }
            val icon = ImageView(this@StorageAnalyzerActivity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val name = TextView(this@StorageAnalyzerActivity).apply { textSize = 15.5f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            val sub = TextView(this@StorageAnalyzerActivity).apply { textSize = 12.5f; setTextColor(p.tertiary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            val size = TextView(this@StorageAnalyzerActivity).apply { textSize = 14f; setTextColor(p.secondary); typeface = Typeface.DEFAULT }
            val text = LinearLayout(this@StorageAnalyzerActivity).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(sub) }
            row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
            row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(size)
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
            h.row.setOnClickListener { appOptions(app) }
        }
    }

    // ---- Small views ----------------------------------------------------------------------------------------------

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }

    private fun panel(pad: Int = 16): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ViewerUi.glass(this@StorageAnalyzerActivity, 18, ViewerUi.Glass.PANEL)
        setPadding(dp(pad), dp(if (pad == 0) 4 else pad), dp(pad), dp(if (pad == 0) 4 else pad))
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(p.secondary); typeface = UvFont.medium
        setPadding(dp(4), dp(20), 0, dp(8))
    }

    private fun noteView(text: String) = TextView(this).apply { this.text = text; textSize = 13f; setTextColor(p.secondary); setPadding(dp(4), 0, dp(4), 0) }

    private fun hairline() = View(this).apply { setBackgroundColor(p.hairline) }.also { it.layoutParams = LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(16); marginEnd = dp(16) } }

    companion object { const val MAP_TILES = 40 }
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
