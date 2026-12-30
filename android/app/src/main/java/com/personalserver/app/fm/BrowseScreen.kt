package com.personalserver.app.fm

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.personalserver.app.GenerationToken
import com.personalserver.app.FileClassifier
import com.personalserver.app.FileType
import com.personalserver.app.MenuAction
import com.personalserver.app.MenuGroup
import com.personalserver.app.R
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.Capabilities
import com.personalserver.app.storage.Capability
import com.personalserver.app.storage.Categories
import com.personalserver.app.storage.Category
import com.personalserver.app.storage.ConflictPolicy
import com.personalserver.app.storage.FileOps
import com.personalserver.app.storage.GalleryFilter
import com.personalserver.app.storage.GalleryTab
import com.personalserver.app.storage.HomeCategories
import com.personalserver.app.storage.ItemFilter
import com.personalserver.app.storage.LocalStorageProvider
import com.personalserver.app.storage.LocationKind
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.SortKey
import com.personalserver.app.storage.SortSpec
import com.personalserver.app.storage.StorageException
import com.personalserver.app.storage.StorageItem
import com.personalserver.app.storage.StorageProvider
import com.personalserver.app.storage.TransferKind
import com.personalserver.app.storage.TransferManager
import com.personalserver.app.storage.TransferRequest
import com.personalserver.app.storage.TransferState
import com.personalserver.app.storage.TransferStatus
import com.personalserver.app.storage.TransferText
import com.personalserver.app.storage.ViewMode
import java.io.File
import java.util.concurrent.Executors

/**
 * The Browse destination: a folder of any location (this phone, an SD card, Drive, a paired phone, Common Storage) shown as the
 * reference layout does: back arrow and folder name, breadcrumb, "N items in total" with the sort choice, then the rows.
 * It also hosts search, multi-select with its action bar, the copy / move destination picker and the transfer banner.
 *
 * Every provider call runs on one background thread; a result is applied only while it is still the newest request.
 */
class BrowseScreen(
    private val activity: Activity,
    private val services: AppServices,
    private val host: Host
) : BrowseCallbacks {

    interface Host {
        fun showHome()
        fun setNavVisible(visible: Boolean)
        fun requestAccess()
        fun openSettings()
        fun addStorage()
        /** Unlocks the private vault (setting it up the first time), then runs [then]. */
        fun unlockVault(then: () -> Unit)
        /** The person went from the private vault to another place: it locks again, so the next visit asks for the fingerprint or screen lock. */
        fun vaultLeft()
    }

    /** Extra rows for the More menu of the selection bar (Add to Common Storage, Keep offline ...), supplied by later features. */
    /** Extra rows for the selection More menu: the selected items and the ids of the folders from the root down to the one that holds them. */
    var extraSelectionActions: (List<StorageItem>, List<String>) -> List<MenuAction> = { _, _ -> emptyList() }

    /** [hereProvider] / [hereFolder]: the folder the items were chosen in, offered first in the destination list (null from a category or a search). */
    private class Pending(val kind: TransferKind, val source: StorageProvider, val items: List<StorageItem>, val hereProvider: String? = null, val hereFolder: String? = null,
        /** Files shared into Personal Server from another app ("Save to Personal Server"): the folder they wait in, deleted when the person cancels. */
        val sharedBatch: File? = null)
    /** [savedAt] is non-zero when the list is the saved copy of a folder that could not be reached just now. */
    private class Loaded(val entries: List<Entry>, val chain: List<StorageItem>, val writable: Boolean, val sourceMode: AccessMode?, val savedAt: Long = 0L, val savedReason: String? = null,
        /** Folders whose item count was left out so the list could appear at once; [countFolders] fills them in. */
        val uncounted: List<Entry> = emptyList(),
        /** For a category list shown from the saved index: the list is read again in the background and replaces this one when it differs. */
        val revalidate: Long? = null,
        /** A folder of another device or Drive shown from its saved copy: it is listed again from the device in the background. */
        val liveCheck: Boolean = false,
        /** The day headings of a Gallery grid, worked out on the loader thread together with the list (see [headings]). */
        val headings: List<String?>? = null)

    private val p = UvPalette.from(activity)
    private val settings = services.settings
    private val registry = services.registry
    private val gen = GenerationToken()
    // Two threads, and a load that is no longer wanted is dropped before it starts: one slow load (the first read of the music list, a
    // Drive folder on a weak connection) used to hold up the Gallery that was opened right after it.
    private val io = Executors.newFixedThreadPool(2, SafeThreads.factory("uv-browse"))
    private var searchToken = CancelToken()
    private val prefetchPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-prefetch", Thread.MIN_PRIORITY))
    private val countPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-count", Thread.MIN_PRIORITY))
    // Opening a file of another phone copies it first, which can take minutes. That runs here, never on [io] (which every folder, category and
    // search load waits for): a big download used to freeze the whole screen behind it. [liveCheckPool] re-reads a folder shown from its saved copy.
    private val openPool = Executors.newFixedThreadPool(3, SafeThreads.factory("uv-open"))
    private val liveCheckPool = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-live"))
    private var openCancel: CancelToken? = null

    // ---- State ---------------------------------------------------------------------------------------
    private var providerId: String? = null
    private var folderId: String? = null
    private var category: Category? = null
    /** True while the list of storages (the Browse tab, and the destination list of a copy) is what is shown. */
    private var storagesOpen = false
    /** True when the current place was reached from the storage list, so Back from its top returns there instead of to Home. */
    private var fromStorages = false
    private var savedAt = 0L
    private var savedReason: String? = null
    private var categorySort: SortSpec? = null
    private var navVisible = true
    /** Gallery (Albums tab) and Music: the folder that is open, or null while the folders are shown. */
    private var albumFolder: String? = null
    private var albumTitle: String? = null
    /** Gallery (Albums tab): the group of albums that is open (a folder with folders inside), or null at the top. An album opened from it is [albumFolder]. */
    private var albumGroup: String? = null
    private var albumGroupTitle: String? = null
    /** The Gallery as rows instead of the picture grid (the toggle in the top bar). */
    private var categoryAsList = false
    /** The tab of the Gallery: All (every picture and video, newest first) or Albums. */
    private var galleryTab = GalleryTab.ALL
    /** Which of the Gallery's files are shown: pictures and videos, only pictures or only videos. */
    private var galleryFilter = GalleryFilter.ALL
    private var listSide = 0
    private var gridInset = 0
    /** What the list was last laid out for (window width in px, grid or list, visual category), so a resize only rebuilds it when something changed. */
    private var appliedLayoutKey = ""
    private var chain: List<StorageItem> = emptyList()
    private var allEntries: List<Entry> = emptyList()
    private var shown: List<Entry> = emptyList()
    private var writable = false
    private var limitedAccess = false
    private val selected = LinkedHashMap<String, Entry>()
    private var selecting = false
    private var pending: Pending? = null
    private var searching = false
    private var query = ""
    private var topInset = 0
    private var bottomInset = 0
    private val scrollMemory = HashMap<String, Int>()
    private var restoreScrollFor: String? = null
    private var loadedOnce = false
    private var spinnerRunnable: Runnable? = null
    private var searchRunnable: Runnable? = null
    private var lastReported = 0L

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    // ---- Views ---------------------------------------------------------------------------------------
    private val backButton = ViewerUi.iconButton(activity, R.drawable.ic_back, "Back") { onBackArrow() }
    private val titleView = TextView(activity).apply {
        textSize = 22f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = com.personalserver.app.UvFont.medium
    }
    private val newFolderButton = ViewerUi.iconButton(activity, R.drawable.ic_add, "New folder") { promptNewFolder() }
    private val searchButton = ViewerUi.iconButton(activity, R.drawable.ic_search, "Search") { startSearch() }
    private val viewButton = ViewerUi.iconButton(activity, R.drawable.ic_list, "List view") { toggleView() }
    private val moreButton = ViewerUi.iconButton(activity, R.drawable.ic_more, "More options") { showOverflow() }
    private val normalRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(4), 0)
        addView(backButton)
        addView(titleView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        addView(newFolderButton); addView(searchButton); addView(viewButton); addView(moreButton)
    }

    private val closeSelectionButton = ViewerUi.iconButton(activity, R.drawable.ic_close, "Cancel selection") { clearSelection() }
    private val selectionTitle = TextView(activity).apply {
        textSize = 20f; setTextColor(p.foreground); maxLines = 1; typeface = com.personalserver.app.UvFont.medium
    }
    private val selectAllButton = ViewerUi.iconButton(activity, R.drawable.ic_select_all, "Select all") { selectAll() }
    private val selectionRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(4), 0)
        addView(closeSelectionButton)
        addView(selectionTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        addView(selectAllButton)
        visibility = View.GONE
    }

    private val searchBack = ViewerUi.iconButton(activity, R.drawable.ic_back, "Close search") { exitSearch() }
    private val searchField = EditText(activity).apply {
        hint = "Search"; setHintTextColor(p.tertiary); setTextColor(p.foreground); textSize = 18f
        background = null; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH
        setPadding(dp(4), 0, dp(4), 0)
        highlightColor = p.selection
    }
    private val searchClear = ViewerUi.iconButton(activity, R.drawable.ic_close, "Clear") { searchField.setText("") }
    private val searchRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(4), 0)
        addView(searchBack)
        addView(searchField, LinearLayout.LayoutParams(0, -2, 1f))
        addView(searchClear)
        visibility = View.GONE
    }

    private val topFrame = FrameLayout(activity).apply {
        addView(normalRow, FrameLayout.LayoutParams(-1, dp(56)))
        addView(selectionRow, FrameLayout.LayoutParams(-1, dp(56)))
        addView(searchRow, FrameLayout.LayoutParams(-1, dp(56)))
    }

    private val crumbRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
    private val crumbScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(crumbRow, FrameLayout.LayoutParams(-2, -1)) }

    /**
     * The two destinations of the Gallery, Photos and Albums, along the bottom edge with an icon each, drawn like the Home / Browse bar of the
     * app (they used to be two words at the top of the screen, out of reach of the thumb).
     */
    private val galleryBar = BottomTabs(
        activity,
        GalleryTab.values().map { BottomTabs.Item(it.label, if (it == GalleryTab.ALL) R.drawable.ic_image else R.drawable.ic_albums) }
    ) { index -> chooseTab(GalleryTab.values()[index]) }

    /** Marks the open tab in the bar. */
    private fun paintTabs() { galleryBar.select(galleryTab.ordinal) }

    private fun chooseTab(tab: GalleryTab) {
        if (tab == galleryTab) return
        galleryTab = tab
        albumFolder = null; albumTitle = null; albumGroup = null; albumGroupTitle = null
        paintTabs()
        resetTransient()
        load()
    }

    /**
     * The bottom of Music: Play and Shuffle, and under them the strip of the song that plays (tap a song and it plays from there, the next one
     * follows by itself). See [MusicDock].
     */
    private val dock = MusicDock(
        activity, services,
        onPlay = { playFolder(false) },
        onShuffle = { playFolder(true) },
        onMessage = { toast(it) },
        onSongChanged = { old, new -> repaintSongs(old, new) },
        onShownChanged = { applyListPadding() }
    )

    private val scopeThis = scopeChip("This folder") { setSearchAll(false) }
    private val scopeAll = scopeChip("All locations") { setSearchAll(true) }
    private val scopeRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), dp(4)); visibility = View.GONE
        addView(scopeThis); addView(scopeAll, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }

    private val countView = TextView(activity).apply { textSize = 15f; setTextColor(p.secondary) }
    private val sortLabel = TextView(activity).apply { textSize = 17f; setTextColor(p.foreground) }
    private val sortButton = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.ripple(activity, null, 18, p.ripple)
        setPadding(dp(8), dp(6), dp(4), dp(6))
        isClickable = true; isFocusable = true
        contentDescription = "Sort"
        addView(sortLabel)
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_sort_arrows, p.foreground)) }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(6) })
        setOnClickListener { FmDialogs.sort(activity, effectiveSort()) { spec -> setSort(spec) } }
    }
    private val infoRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(4), dp(10), dp(4))
        addView(countView, LinearLayout.LayoutParams(0, -2, 1f))
        addView(sortButton)
    }

    private val limitedBanner = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.glass(activity, 16)
        setPadding(dp(14), dp(8), dp(8), dp(8)); visibility = View.GONE
        addView(TextView(activity).apply { text = "Only photos, videos and audio are shown."; textSize = 13.5f; setTextColor(p.secondary) }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ViewerUi.textButton(activity, "Allow") { host.requestAccess() })
    }

    private val savedText = TextView(activity).apply { textSize = 13.5f; setTextColor(p.secondary) }
    private val savedBanner = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.glass(activity, 16)
        setPadding(dp(14), dp(8), dp(8), dp(8)); visibility = View.GONE
        addView(savedText, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ViewerUi.textButton(activity, "Retry") { load() })
    }

    private val adapter = BrowseAdapter(activity, services, this)
    private val recycler = RecyclerView(activity).apply {
        clipToPadding = false
        itemAnimator = null
        setHasFixedSize(true)
        setItemViewCacheSize(14)
        // Rows that scroll out of sight wait here to be reused; the default of five per kind runs out when a whole row of a grid leaves at once,
        // and every missing one is a new set of views built in the middle of a scroll.
        recycledViewPool.setMaxRecycledViews(BrowseAdapter.VIEW_MEDIA, 36)
        recycledViewPool.setMaxRecycledViews(BrowseAdapter.VIEW_LIST, 24)
        recycledViewPool.setMaxRecycledViews(BrowseAdapter.VIEW_GRID, 24)
        recycledViewPool.setMaxRecycledViews(BrowseAdapter.VIEW_ALBUM, 24)
        overScrollMode = View.OVER_SCROLL_NEVER
        addItemDecoration(RowDividers(activity) { listLike() })
        addItemDecoration(GroupHeaders(activity) { position -> groupLabel(position) })
    }
    private val stateView = StateView(activity)
    private val content = FrameLayout(activity).apply {
        addView(recycler, FrameLayout.LayoutParams(-1, -1))
        addView(stateView, FrameLayout.LayoutParams(-1, -1))
    }

    // ---- Transfer banner and bottom bars --------------------------------------------------------------
    private val bannerText = TextView(activity).apply { textSize = 14.5f; setTextColor(p.foreground); maxLines = 2 }
    private val bannerAction = ViewerUi.textButton(activity, "Cancel") { }
    private val banner = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.glass(activity, 18, ViewerUi.Glass.FLOAT)
        setPadding(dp(16), dp(6), dp(8), dp(6)); visibility = View.GONE
        elevation = dp(4).toFloat()
        addView(bannerText, LinearLayout.LayoutParams(0, -2, 1f))
        addView(bannerAction)
    }
    private var bannerJobId = 0L
    private val transferTouches = HashMap<Long, List<Pair<String, String>>>()
    private val hideBanner = Runnable { banner.visibility = View.GONE }

    private val selectBar = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(activity.getColor(R.color.uv_nav_bar))
        visibility = View.GONE
    }
    private val pasteSummary = TextView(activity).apply { textSize = 14.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val pasteConfirm = ViewerUi.pillButton(activity, "Paste here", primary = true) { confirmPaste() }
    private val pasteBar = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(activity.getColor(R.color.uv_nav_bar))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        visibility = View.GONE
        addView(ViewerUi.textButton(activity, "Cancel") { cancelPaste() })
        addView(pasteSummary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        addView(pasteConfirm, LinearLayout.LayoutParams(-2, dp(44)))
    }

    val view: View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(p.background)
        addView(topFrame, LinearLayout.LayoutParams(-1, -2))
        addView(crumbScroll, LinearLayout.LayoutParams(-1, dp(40)))
        addView(scopeRow, LinearLayout.LayoutParams(-1, -2))
        addView(infoRow, LinearLayout.LayoutParams(-1, -2))
        addView(limitedBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), 0, dp(12), dp(6)) })
        addView(savedBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), 0, dp(12), dp(6)) })
        addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(banner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })
        addView(dock.view, LinearLayout.LayoutParams(-1, -2))
        addView(galleryBar.view, LinearLayout.LayoutParams(-1, -2))
        addView(selectBar, LinearLayout.LayoutParams(-1, -2))
        addView(pasteBar, LinearLayout.LayoutParams(-1, -2))
    }

    private val transferListener = object : TransferManager.Listener {
        override fun onTransferChanged(status: TransferStatus) = onTransfer(status)
    }

    init {
        buildSelectBar()
        paintTabs()
        WidthCap.install(view, galleryBar.view, 520)
        WidthCap.install(view, dock.view, 560)
        applyViewMode()
        // On a tablet the bars above the list line up with the centred list instead of sitting at the far edges of the screen.
        for (row in listOf<View>(normalRow, selectionRow, searchRow, crumbRow, scopeRow, infoRow)) WidthCap.install(view, row)
        // The columns follow the width this screen really has (a navigation rail, a floating window or split screen take some of it), not the
        // width of the display. The change is applied after the layout pass that reported it.
        view.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ -> if (right - left > 0 && layoutKey() != appliedLayoutKey) view.post { onWindowResized() } }
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { onQueryChanged(s?.toString().orEmpty()) }
        })
        searchField.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(); true } else false }
        renderHeader()
    }

    fun onStart() { services.transfers.addListener(transferListener); dock.onStart() }
    fun onStop() { services.transfers.removeListener(transferListener); dock.onStop() }
    fun onDestroy() { dock.release(); gen.invalidate(); searchToken.cancel(); openCancel?.cancel(); io.shutdownNow(); countPool.shutdownNow(); prefetchPool.shutdownNow(); openPool.shutdownNow(); liveCheckPool.shutdownNow() }

    fun setInsets(top: Int, bottom: Int) {
        topInset = top; bottomInset = bottom
        applyListPadding()
        topFrame.setPadding(0, top, 0, 0)
        selectBar.setPadding(0, 0, 0, bottom)
        galleryBar.setBottomInset(bottom)
        dock.setBottomInset(bottom)
        pasteBar.setPadding(dp(12), dp(8), dp(12), dp(8) + bottom)
    }

    // ---- Opening places ------------------------------------------------------------------------------

    /** Shows a folder of [storageId]; null [itemId] is the root of that location. */
    fun openFolder(storageId: String, itemId: String? = null, viaStorages: Boolean = false): Boolean {
        val provider = registry.get(storageId)
        if (provider == null) { Diag.log("browse", "asked to open a storage that is not there"); return false }
        // The private vault only opens after the person unlocked it (fingerprint or screen lock).
        if (provider.kind == LocationKind.VAULT && !services.vault.isUnlocked) {
            host.unlockVault { openFolder(storageId, itemId, viaStorages) }
            return false
        }
        // Going into a different place (not just into one of its folders) wakes what that place needs: Common Storage syncs, a device's saved folders
        // and the offline copies from it or from Drive are checked for changes.
        val enteringPlace = storagesOpen || providerId != storageId
        category = null
        storagesOpen = false
        fromStorages = viaStorages
        providerId = storageId
        folderId = itemId ?: provider.rootId
        if (enteringPlace) services.locationOpened(provider)
        resetTransient()
        showNewPlace()
        updateNav()
        load()
        return true
    }

    /** The list of every storage (this phone, SD card, Common Storage, Drive, paired devices): the first screen of the Browse tab. */
    fun openStorages() {
        category = null
        providerId = null
        folderId = null
        storagesOpen = true
        fromStorages = false
        resetTransient()
        showNewPlace()
        updateNav()
        load()
    }

    private var wasInVault = false

    /** True while a Move or Copy that started in the vault is waiting for its destination: the vault has to stay open until it is done. */
    fun holdsVaultItems(): Boolean = pending?.source?.kind == LocationKind.VAULT

    private fun inVaultNow(): Boolean = providerId?.let { registry.get(it)?.kind == LocationKind.VAULT } == true

    private fun vaultLocked(storageId: String): Boolean = registry.get(storageId)?.kind == LocationKind.VAULT && !services.vault.isUnlocked

    private fun notifyIfVaultLeft() {
        val inVault = inVaultNow()
        if (wasInVault && !inVault && !holdsVaultItems()) host.vaultLeft()
        wasInVault = inVault
    }

    private fun inStorages() = storagesOpen && category == null && providerId == null

    /** The Home / Browse bar shows on the storage list only; the screen asks for it the moment the place changes, not when the list arrives. */
    private fun updateNav() {
        notifyIfVaultLeft()
        navVisible = inStorages() && !selecting && pending == null && !searching
        host.setNavVisible(navVisible)
        applyListPadding()
    }

    /** Shows a category: the Gallery, Music or Apps. [album] and [tab] bring back a folder or tab that was open (after a rotation). */
    fun openCategory(c: Category, album: String? = null, tab: GalleryTab = GalleryTab.ALL, group: String? = null) {
        category = c
        categorySort = null
        albumFolder = album; albumTitle = album?.trimEnd('/')?.substringAfterLast('/'); categoryAsList = false
        albumGroup = group; albumGroupTitle = group?.trimEnd('/')?.substringAfterLast('/')
        galleryTab = if (c == Category.GALLERY) tab else GalleryTab.ALL; paintTabs()
        galleryFilter = GalleryFilter.ALL
        storagesOpen = false
        fromStorages = false
        providerId = null
        folderId = null
        resetTransient()
        showNewPlace()
        updateNav()
        load()
    }

    /** Remembers where Browse was, so a rotation or a process restart returns to the same folder instead of Home. */
    fun saveState(out: android.os.Bundle) {
        out.putString("fm.browse.provider", providerId)
        out.putString("fm.browse.folder", folderId)
        out.putString("fm.browse.category", category?.id)
        out.putString("fm.browse.album", albumFolder)
        out.putString("fm.browse.group", albumGroup)
        out.putString("fm.browse.tab", galleryTab.name)
        out.putBoolean("fm.browse.storages", inStorages())
    }

    fun restoreState(state: android.os.Bundle) {
        // Only the three Home categories can be shown again; a saved one that no longer has a tile is ignored.
        val c = Category.fromId(state.getString("fm.browse.category"))?.takeIf { it in com.personalserver.app.storage.HomeCategories.ALL }
        val provider = state.getString("fm.browse.provider")
        when {
            c != null -> openCategory(c, state.getString("fm.browse.album"), GalleryTab.values().firstOrNull { it.name == state.getString("fm.browse.tab") } ?: GalleryTab.ALL, state.getString("fm.browse.group"))
            provider != null && registry.get(provider) != null -> openFolder(provider, state.getString("fm.browse.folder"), viaStorages = true)
            state.getBoolean("fm.browse.storages", false) -> openStorages()
        }
    }

    /** True once something has been opened (a folder, a category or the storage list). */
    fun hasPlace(): Boolean = providerId != null || category != null || storagesOpen

    fun refresh() { if (hasPlace()) load() }

    fun onAccessChanged() { if (hasPlace()) load() }

    /**
     * Something this screen shows may have changed (a picture was taken or deleted, a Common Storage sync brought files, an offline copy was updated,
     * a device told us its files changed): the list is read again quietly. The old rows stay on screen and the scroll position and the selection are
     * kept; no spinner shows because the list is not empty.
     */
    fun onDataChanged() {
        if (!hasPlace()) return
        // Never while a finger is moving the list: the refresh waits a moment so scrolling stays smooth.
        if (recycler.scrollState != RecyclerView.SCROLL_STATE_IDLE) { services.main.postDelayed({ onDataChanged() }, 1_000); return }
        load()
    }

    /**
     * A storage was inserted or removed. The storage list shows it at once; a screen inside a storage that is gone goes back to the list
     * instead of staying on folders that cannot be read.
     */
    fun onVolumesChanged() {
        val id = providerId
        if (id != null && registry.get(id) == null) { openStorages(); return }
        if (inStorages()) load()
    }

    private fun resetTransient() {
        clearSelectionSilently()
        if (searching) closeSearchUi()
    }

    /**
     * A different place was asked for: what the old place showed is dropped at once, so the rows of the Music list never sit under the
     * title of the Gallery while it loads (the list stayed until the new one arrived, which looked like the Gallery "loading music first").
     */
    private fun showNewPlace() {
        allEntries = emptyList(); shown = emptyList(); chain = emptyList()
        savedAt = 0L; limitedAccess = false; loadedOnce = false
        adapter.submit(emptyList())
        stateView.hide()
        renderHeader()
    }

    // ---- Loading -------------------------------------------------------------------------------------

    private fun load() {
        val token = gen.next()
        val cat = category
        val pid = providerId
        val fid = folderId
        val sort = effectiveSort()
        val hidden = settings.showHidden
        val shape = CategoryShape(albumFolder, categoryAsList, galleryTab, searching, galleryFilter, albumGroup, settings.albumPrefs)
        val now = System.currentTimeMillis()
        stateView.hide()
        spinnerRunnable?.let { services.main.removeCallbacks(it) }
        spinnerRunnable = Runnable { if (gen.isCurrent(token) && allEntries.isEmpty()) stateView.loading() }.also { services.main.postDelayed(it, 250) }
        io.execute {
            if (!gen.isCurrent(token)) return@execute
            val result: Any = try {
                when {
                    cat != null -> loadCategory(cat, sort, hidden, now, shape)
                    pid == null -> loadStorages(now)
                    else -> loadFolder(pid, fid ?: registry.get(pid)?.rootId.orEmpty(), sort, hidden, now)
                }
            } catch (e: StorageException) { e } catch (e: Exception) { StorageException(StorageException.Kind.IO, e.message ?: "Something went wrong", e) }
            services.main.post {
                if (!gen.isCurrent(token)) return@post
                applyResult(result)
                if (result is Loaded && result.uncounted.isNotEmpty()) pid?.let { registry.get(it) }?.let { countFolders(it, result.uncounted, token) }
                if (result is Loaded && result.revalidate != null && cat != null) revalidateCategory(cat, token, result.revalidate, sort, hidden, shape)
                if (result is Loaded && result.liveCheck && pid != null) registry.get(pid)?.let { checkFolderLive(it, fid ?: it.rootId, token, sort, hidden) }
            }
        }
    }

    /** A folder Android keeps every app out of (Android/data, Android/obb): there is nothing to list, only something to explain. */
    private class Restricted(val path: String, val chain: List<com.personalserver.app.storage.StorageItem>)

    private fun loadFolder(pid: String, fid: String, sort: SortSpec, hidden: Boolean, now: Long): Any {
        val provider = registry.get(pid) ?: throw StorageException(StorageException.Kind.OFFLINE, "This location isn't available")
        // A vault that was locked for the screens (even if a copy still holds its key) shows nothing until it is unlocked again.
        if (provider.kind == LocationKind.VAULT && !services.vault.isUnlocked) throw StorageException(StorageException.Kind.DENIED, "The private vault is locked")
        if (provider is LocalStorageProvider && com.personalserver.app.storage.AndroidFolderRule.isRestricted(fid, android.os.Build.VERSION.SDK_INT, activity.packageName)) {
            return Restricted(fid, try { provider.pathChain(fid) } catch (_: Exception) { emptyList() })
        }
        val remote = provider.kind == LocationKind.DEVICE || provider.kind == LocationKind.DRIVE
        if (!remote) return listLive(provider, fid, sort, hidden, now)
        // A paired phone or a Drive account: the folder as it was last seen is shown at once, and the device is asked again in the background
        // (see checkFolderLive). That way a folder opens without waiting for the network, and a device that has gone away cannot make this
        // screen wait for its answer.
        savedListing(pid, fid)?.let { return fromSaved(provider, it, sort, hidden, now) }
        return listLive(provider, fid, sort, hidden, now)
    }

    /**
     * What is known about a folder of another device or of Drive without asking it: the saved view of the last visit or the listing kept with
     * an offline copy, whichever is newer. The offline listings are never trimmed, so a folder saved offline can always be opened.
     */
    private fun savedListing(pid: String, fid: String): com.personalserver.app.storage.CachedListing? {
        val a = services.listings.get(pid, fid)
        val b = services.offline.listings.get(pid, fid)
        return when { a == null -> b; b == null -> a; a.savedAt >= b.savedAt -> a; else -> b }
    }

    /** [items] with "available offline" marked where a copy is kept on this phone (only for another device or Drive). */
    private fun withOffline(provider: StorageProvider, chain: List<StorageItem>, items: List<StorageItem>): List<StorageItem> =
        if (provider.kind == LocationKind.DEVICE || provider.kind == LocationKind.DRIVE) services.offline.decorate(provider.id, chain.map { it.itemId }, items) else items

    /** A saved listing shown as a normal folder (no "can't be reached" notice); its live copy is fetched next. */
    private fun fromSaved(provider: StorageProvider, saved: com.personalserver.app.storage.CachedListing, sort: SortSpec, hidden: Boolean, now: Long): Loaded {
        val items = ItemFilter.visible(withOffline(provider, saved.chain, saved.items), hidden).sortedWith(sort.comparator())
        val entries = items.map { Entry(it, PathUtil.subtitle(it, -1, now) + stateNote(it)) }
        return Loaded(entries, saved.chain, false, null, liveCheck = true)
    }

    /**
     * Asks the device (or Drive) for the folder that is already on screen from its saved copy. A changed folder replaces the copy; one that
     * could not be reached keeps the saved copy and says so, exactly as before.
     */
    private fun checkFolderLive(provider: StorageProvider, fid: String, token: Int, sort: SortSpec, hidden: Boolean) {
        liveCheckPool.execute {
            if (!gen.isCurrent(token)) return@execute
            val now = System.currentTimeMillis()
            val result: Loaded? = try {
                listLive(provider, fid, sort, hidden, now)
            } catch (e: StorageException) {
                val usable = e.kind == StorageException.Kind.OFFLINE || e.kind == StorageException.Kind.IO ||
                    (e.kind == StorageException.Kind.DENIED && provider.kind == LocationKind.DEVICE)
                val saved = if (usable) savedListing(provider.id, fid) else null
                if (saved != null) { Diag.log("browse", "${provider.label}: showing the saved view of a folder (${e.kind})"); savedView(provider, saved, e, sort, hidden, now) }
                else { services.main.post { if (gen.isCurrent(token)) applyResult(e) }; null }
            } catch (e: Exception) { Diag.log("browse", "${provider.label}: a folder could not be checked", e); null }
            if (result != null) services.main.post {
                if (!gen.isCurrent(token) || activity.isFinishing) return@post
                applyResult(result)
                if (result.uncounted.isNotEmpty()) countFolders(provider, result.uncounted, token)
            }
        }
    }

    private fun listLive(provider: StorageProvider, fid: String, sort: SortSpec, hidden: Boolean, now: Long): Loaded {
        val local = provider is LocalStorageProvider || provider.kind == LocationKind.COMMON
        val mode = if (local) AccessProbe.mode(activity) else null
        if (mode == AccessMode.NONE) throw StorageException(StorageException.Kind.DENIED, "Access to files hasn't been allowed")
        val all = provider.listChildren(fid)
        val chain = provider.pathChain(fid)
        val items = ItemFilter.visible(withOffline(provider, chain, all), hidden).sortedWith(sort.comparator())
        // The first screenful of folders is counted before the list is shown; counting every folder of a big folder on an SD card made the
        // whole list wait. The rest are counted afterwards (see countFolders) and appear a moment later.
        var counted = 0
        val uncounted = ArrayList<Entry>()
        val entries = items.map { item ->
            val countNow = item.isDirectory && counted < FOLDER_COUNTS_BEFORE_SHOWING
            val count = if (countNow) { counted++; provider.childCount(item.itemId) } else -1
            Entry(item, PathUtil.subtitle(item, count, now) + stateNote(item)).also { if (item.isDirectory && !countNow && uncounted.size < FOLDER_COUNTS_AFTER) uncounted += it }
        }
        // A paired device has just said (in the listing above) whether it lets this phone change its files, so what a folder allows is known
        // without asking again: new folders and pasting are offered only where the other device accepts changes (or will ask its owner).
        val caps = if (provider is com.personalserver.app.device.RemoteDeviceProvider) provider.folderCapabilities(fid) else provider.getItem(fid)?.capabilities ?: Capabilities.NONE
        if (provider.kind == LocationKind.DEVICE || provider.kind == LocationKind.DRIVE) {
            services.listings.put(provider.id, fid, chain, all)
            if (provider.kind == LocationKind.DEVICE && pending == null) prefetchFolders(provider, all)
        }
        return Loaded(entries, chain, caps.has(Capability.CREATE), mode, uncounted = uncounted)
    }

    /** Fills in "12 items" under folders that were listed without a count, a few at a time, as long as the folder is still on screen. */
    private fun countFolders(provider: StorageProvider, folders: List<Entry>, token: Int) {
        countPool.execute {
            val now = System.currentTimeMillis()
            val batch = ArrayList<Entry>()
            for ((i, e) in folders.withIndex()) {
                if (!gen.isCurrent(token)) return@execute
                val n = try { provider.childCount(e.item.itemId) } catch (_: Exception) { -1 }
                if (n >= 0) { e.subtitle = PathUtil.subtitle(e.item, n, now) + stateNote(e.item); batch += e }
                if (batch.size >= 20 || (i == folders.lastIndex && batch.isNotEmpty())) {
                    val ready = ArrayList(batch); batch.clear()
                    services.main.post { if (gen.isCurrent(token) && !activity.isFinishing) adapter.entriesChanged(ready) }
                }
            }
        }
    }

    /**
     * The folder as it was when the location was last reachable. A file whose contents were opened before is still on this phone and
     * opens normally; the others show their name but say what they need. Nothing here can be changed.
     */
    private fun savedView(provider: StorageProvider, saved: com.personalserver.app.storage.CachedListing, why: StorageException, sort: SortSpec, hidden: Boolean, now: Long): Loaded {
        val items = ItemFilter.visible(withOffline(provider, saved.chain, saved.items), hidden).sortedWith(sort.comparator())
        val entries = items.map { item ->
            val saved = item.offlineState == com.personalserver.app.storage.OfflineState.PINNED
            val kept = !item.isDirectory && (saved || OpenCache.cachedCopy(activity, provider.id, item) != null)
            val note = when {
                item.isDirectory -> if (saved) " | Available offline" else ""
                saved -> " | Available offline"
                kept -> " | On this phone"
                else -> " | Needs ${provider.label}"
            }
            Entry(item, PathUtil.subtitle(item, -1, now) + note, unavailable = !item.isDirectory && !kept)
        }
        val reason = if (why.kind == StorageException.Kind.DENIED) "${provider.label} isn't sharing right now" else "${provider.label} can't be reached right now"
        return Loaded(entries, saved.chain, false, null, savedAt = saved.savedAt, savedReason = reason)
    }

    /**
     * After a paired phone's folder is shown, the folders inside it are listed quietly in the background (at most a couple of dozen,
     * none that were saved in the last ten minutes), so going one level deeper still works when the phone goes out of reach.
     */
    private fun prefetchFolders(provider: StorageProvider, children: List<StorageItem>) {
        val now = System.currentTimeMillis()
        val todo = children.filter { it.isDirectory && !it.isHidden && now - services.listings.savedAt(provider.id, it.itemId) > 10 * 60_000L }.take(24)
        if (todo.isEmpty()) return
        prefetchPool.execute {
            for (dir in todo) {
                try {
                    val kids = provider.listChildren(dir.itemId)
                    services.listings.put(provider.id, dir.itemId, provider.pathChain(dir.itemId), kids)
                } catch (e: StorageException) {
                    if (e.kind == StorageException.Kind.OFFLINE || e.kind == StorageException.Kind.DENIED) return@execute
                } catch (_: Exception) { }
            }
        }
    }

    /** One row per storage: this phone, SD cards, Common Storage, paired devices, Drive accounts. Cheap: it asks no remote location anything. */
    private fun loadStorages(now: Long): Loaded {
        val pend = pending
        val hub = services.hubOrNull
        val rows = ArrayList<Entry>()
        val order = listOf(LocationKind.PHONE, LocationKind.REMOVABLE, LocationKind.COMMON, LocationKind.DEVICE, LocationKind.DRIVE, LocationKind.VAULT)
        // While a destination is being chosen, the folder the items came from comes first: copying inside it is the commonest case.
        if (pend?.hereProvider != null && pend.hereFolder != null) {
            val here = registry.get(pend.hereProvider)
            val folder = try { here?.getItem(pend.hereFolder) } catch (_: Exception) { null }
            if (here != null && folder != null && folder.capabilities.has(Capability.CREATE)) {
                rows += Entry(folder.copy(name = folder.name.ifEmpty { here.label }), "This folder | ${here.label}")
            }
        }
        // The size of every local storage, read at the same time and given at most a few seconds: a failing SD card shows "Storage" instead of
        // keeping this list on its spinner, and recent sizes are not read again.
        val sizes = HashMap<String, com.personalserver.app.storage.StorageInfo?>()
        services.space.refresh(services.volumes) { r -> sizes[r.id] = r.info }
        for (provider in registry.all().sortedBy { order.indexOf(it.kind) }) {
            val root = try { provider.getItem(provider.rootId) } catch (_: Exception) { null }
            val caps = root?.capabilities ?: Capabilities.READ_ONLY
            // Another device's top level only lists its storages, so whether it takes changes is known from what it last said; a device not
            // asked yet is tried (the folder inside decides), and only one known to be unchangeable is greyed out.
            val canWrite = caps.has(Capability.CREATE) || (provider is com.personalserver.app.device.RemoteDeviceProvider && provider.changeState != com.personalserver.app.device.ChangeState.NO)
            val item = StorageItem(provider.id, provider.rootId, null, provider.label, true, capabilities = caps, sourceLabel = provider.label, isVirtual = provider.kind != LocationKind.PHONE && provider.kind != LocationKind.REMOVABLE)
            val note = when (provider.kind) {
                LocationKind.PHONE, LocationKind.REMOVABLE -> (sizes[provider.id] ?: services.space.known(provider.id))?.takeIf { it.total > 0 }?.let { "${PathUtil.formatCapacity(it.free)} free of ${PathUtil.formatCapacity(it.total)}" } ?: "Storage"
                LocationKind.COMMON -> "Shared between your devices"
                LocationKind.DRIVE -> "Google Drive"
                LocationKind.VAULT -> if (services.vault.isUnlocked) "Private vault | Unlocked" else "Private vault | Locked"
                LocationKind.DEVICE -> when (hub?.linkState((provider as? com.personalserver.app.device.RemoteDeviceProvider)?.device?.deviceId.orEmpty())) {
                    com.personalserver.app.device.LinkState.CONNECTED -> "Paired device | Connected"
                    com.personalserver.app.device.LinkState.UNREACHABLE -> "Paired device | Not reachable, saved folders available"
                    else -> "Paired device"
                }
            }
            val disabled = pend != null && !canWrite
            val shown = if (disabled) {
                if (provider.kind == LocationKind.DEVICE) "Can't copy into this device: its Personal Server is too old to be changed from here" else "Can't be changed"
            } else note
            rows += Entry(item, shown, storageKind = provider.kind, disabled = disabled)
        }
        return Loaded(rows, emptyList(), false, null)
    }

    /** Sync and offline state shown after the size and date, only where the location has such a state. */
    private fun stateNote(item: StorageItem): String {
        val sync = when (item.syncState) {
            com.personalserver.app.storage.SyncState.PENDING -> "Waiting to sync"
            com.personalserver.app.storage.SyncState.SYNCING -> "Syncing…"
            com.personalserver.app.storage.SyncState.CONFLICT -> "Conflict copy"
            com.personalserver.app.storage.SyncState.PAUSED -> "Paused, low space"
            com.personalserver.app.storage.SyncState.SYNCED -> if (item.isDirectory) null else "Synced"
            com.personalserver.app.storage.SyncState.NONE -> null
        }
        val offline = if (item.offlineState == com.personalserver.app.storage.OfflineState.PINNED) "Available offline" else null
        return listOfNotNull(sync, offline).joinToString(" | ").let { if (it.isEmpty()) "" else " | $it" }
    }

    /** What a category screen shows besides the files: the folder that is open, the picture grid or rows, the Gallery tab, and whether a search lists the files flat. */
    private class CategoryShape(
        val album: String?, val asList: Boolean, val tab: GalleryTab, val flat: Boolean, val filter: GalleryFilter = GalleryFilter.ALL,
        /** The group of albums that is open (Gallery, Albums tab), or null. */
        val group: String? = null,
        /** Which albums are hidden, pinned and whether folders with folders inside are grouped. */
        val albums: com.personalserver.app.storage.AlbumPrefs = com.personalserver.app.storage.AlbumPrefs.DEFAULT
    )

    private fun loadCategory(c: Category, sort: SortSpec, hidden: Boolean, now: Long, shape: CategoryShape): Loaded {
        val mode = AccessProbe.mode(activity)
        if (!com.personalserver.app.storage.AccessPolicy.canList(c, mode)) throw StorageException(StorageException.Kind.DENIED, "Access to files hasn't been allowed")
        // This device's own files, from the saved index of its media list: every storage of this device (phone, SD card, USB), never another device.
        // The saved list is shown at once; the real one is read again in the background and replaces it if anything changed (see revalidateCategory).
        val saved = services.categoryIndex.peek(c.id)?.takeIf { it.items.isNotEmpty() }
        if (saved == null) {
            val fresh = services.refreshCategory(c).first
            return buildCategory(fresh.items, c, sort, hidden, now, shape, mode)
        }
        val check = if (services.categoryNeedsCheck(saved)) saved.signature else null
        return buildCategory(saved.items, c, sort, hidden, now, shape, mode, check)
    }

    private fun buildCategory(raw: List<StorageItem>, c: Category, sort: SortSpec, hidden: Boolean, now: Long, shape: CategoryShape, mode: AccessMode, revalidate: Long? = null): Loaded {
        val shownRaw = ItemFilter.visible(raw, hidden)
        // The pictures of an album the person hid are not in the Gallery at all (not in Photos, not in a search), until the album is shown again.
        val visible = if (c == Category.GALLERY && (shape.albums.hidden.isNotEmpty())) shownRaw.filter { val f = com.personalserver.app.storage.Albums.folderOf(it); f == null || !shape.albums.hides(f) } else shownRaw
        val items = (if (c == Category.GALLERY && shape.filter != GalleryFilter.ALL) visible.filter { shape.filter.matches(it.name) } else visible).sortedWith(sort.comparator())
        // The Albums tab of the Gallery shows one card per folder of pictures and videos; Music shows one row per folder of songs.
        // A search (flat) and an open folder show the files themselves.
        val folderLevel = shape.album == null && !shape.flat
        val folders: List<com.personalserver.app.storage.Album>? = when {
            !folderLevel -> null
            c == Category.GALLERY && shape.tab == GalleryTab.ALBUMS -> {
                val top = com.personalserver.app.storage.Albums.layout(items, shape.albums)
                // Inside a group: its albums. A group that is no longer there (its pictures were deleted) shows the top again.
                if (shape.group != null) com.personalserver.app.storage.Albums.childrenOf(top, shape.group) ?: top else top
            }
            c == Category.AUDIO -> com.personalserver.app.storage.Albums.folders(items)
            else -> null
        }
        if (folders != null) {
            // Two folders with the same name (Download on the phone and on the SD card) say where each one is.
            val same = com.personalserver.app.storage.Albums.duplicateNames(folders)
            val cards = folders.map { a ->
                val count = when {
                    c == Category.AUDIO -> HomeCategories.countText(c, a.count)
                    a.isGroup -> "${a.children.size} albums | ${a.count}"
                    else -> a.count.toString()
                }
                val where = if (a.name in same) " | " + com.personalserver.app.storage.Albums.where(a) else ""
                val pinned = if (c == Category.GALLERY && a.folder in shape.albums.pinned) " | Pinned" else ""
                Entry(StorageItem(storageId = a.cover.storageId, itemId = a.folder, parentId = null, name = a.name, isDirectory = true, sourceLabel = a.cover.sourceLabel), count + where + pinned, album = a)
            }
            return Loaded(cards, emptyList(), false, mode, revalidate = revalidate)
        }
        val scoped = if (shape.album != null && (c == Category.GALLERY || c == Category.AUDIO)) com.personalserver.app.storage.Albums.inFolder(items, shape.album) else items
        val grid = Categories.isVisual(c) && !shape.asList
        // A list row reads "8.0 MB | 6 February 2025", as in the system Files app; a picture grid has no text under the pictures.
        // A song reads "3:45 | 4.2 MB" under its name, which has no extension.
        val entries = scoped.map {
            when {
                grid -> Entry(it, "")
                c == Category.AUDIO -> Entry(it, com.personalserver.app.storage.SongText.subtitle(it.durationMs, it.size), title = com.personalserver.app.storage.SongText.title(it.name))
                else -> Entry(it, PathUtil.subtitle(it, -1, now))
            }
        }
        // The Gallery grid is grouped by day: the headings of a library of thousands of pictures are worked out here, not while the list is applied on the main thread.
        val heads = if (c == Category.GALLERY && grid && !shape.flat && sort.key == SortKey.DATE)
            com.personalserver.app.storage.DateGroups.starts(scoped.map { it.modifiedAt }, now, java.time.ZoneId.systemDefault(), java.util.Locale.getDefault()) else null
        return Loaded(entries, emptyList(), false, mode, revalidate = revalidate, headings = heads)
    }

    /**
     * The list on screen came from the saved index. Read the media list again (checking that each file is still there) on the quiet thread
     * and, only if it differs from what was shown, replace the list. Nothing happens on screen when nothing changed.
     */
    private fun revalidateCategory(c: Category, token: Int, shownSignature: Long, sort: SortSpec, hidden: Boolean, shape: CategoryShape) {
        countPool.execute {
            try {
                if (!gen.isCurrent(token)) return@execute
                val (fresh, changed) = services.refreshCategory(c, verify = true)
                if (!changed && fresh.signature == shownSignature) return@execute
                val loaded = buildCategory(fresh.items, c, sort, hidden, System.currentTimeMillis(), shape, AccessProbe.mode(activity))
                services.main.post { if (gen.isCurrent(token) && !activity.isFinishing) applyResult(loaded) }
            } catch (e: Exception) { Diag.log("browse", "${c.id}: the list could not be checked again", e) }
        }
    }

    private fun applyResult(result: Any) {
        spinnerRunnable?.let { services.main.removeCallbacks(it) }
        stateView.hide()
        loadedOnce = true
        if (result is StorageException) {
            allEntries = emptyList(); shown = emptyList(); chain = emptyList(); writable = false; savedAt = 0L
            adapter.submit(emptyList())
            showError(result)
            renderHeader()
            return
        }
        if (result is Restricted) {
            allEntries = emptyList(); shown = emptyList(); chain = result.chain; writable = false
            adapter.submit(emptyList())
            stateView.message(R.drawable.ic_lock, "Android keeps this folder private",
                "Android blocks this folder for every file manager. Your phone's Files app can open it.",
                "Open in system Files" to { SystemFolders.openInSystemFiles(activity, result.path) }, "Why?" to { SystemFolders.explain(activity, result.path) })
            renderHeader()
            return
        }
        result as Loaded
        allEntries = result.entries
        // A path saved by an earlier version repeats the top of My Drive ("My Drive > My Drive > Docs"); it is shown once.
        chain = if (result.chain.size >= 2 && currentProvider()?.kind == LocationKind.DRIVE) com.personalserver.app.drive.DriveProvider.cleanChain(result.chain) else result.chain
        writable = result.writable
        savedAt = result.savedAt
        savedReason = result.savedReason
        if (appliedLayoutKey != layoutKey()) applyViewMode()
        limitedAccess = result.sourceMode == AccessMode.LIMITED_MEDIA
        shown = if (searching && query.isNotEmpty() && category != null) ItemFilter.byName(allEntries.map { it.item }, query).let { hits -> allEntries.filter { e -> hits.any { it === e.item } } } else allEntries
        // Only a selection can name entries that are gone: building a set of every key of a big list for nothing cost tens of milliseconds here.
        if (selected.isNotEmpty()) selected.keys.retainAll(allEntries.map { it.key }.toSet())
        if (selected.isEmpty()) selecting = false
        readyHeadings = result.headings; readyHeadingsFor = result.entries
        adapter.submit(shown)
        restoreScroll()
        showEmptyIfNeeded()
        renderHeader()
    }

    private fun showError(e: StorageException) {
        when (e.kind) {
            StorageException.Kind.DENIED ->
                if (providerId?.let { registry.get(it)?.kind } == LocationKind.VAULT) {
                    stateView.message(R.drawable.ic_lock, "Private vault is locked", "", "Unlock" to { host.unlockVault { load() } })
                } else if (providerId?.let { registry.get(it)?.kind } == com.personalserver.app.storage.LocationKind.DEVICE) {
                    stateView.message(R.drawable.ic_devices, "That device isn't sharing its files", e.message.orEmpty(), "Try again" to { load() })
                } else if (AccessProbe.mode(activity) == AccessMode.FULL) {
                    // Access to all files is already allowed, so asking for it again would be wrong: Android itself refuses this folder.
                    stateView.message(R.drawable.ic_lock, "Android doesn't let apps open this", e.message.orEmpty().ifBlank { "This folder can't be read." }, "Try again" to { load() })
                } else stateView.message(R.drawable.ic_lock, "Allow access to your files",
                    "Allow access to see the files in this folder.",
                    "Allow access" to { host.requestAccess() }, "Try again" to { load() })
            StorageException.Kind.OFFLINE -> stateView.message(R.drawable.ic_wifi, "Not available right now", e.message.orEmpty(), "Try again" to { load() })
            else -> stateView.message(R.drawable.ic_warning, "Couldn't open this folder", e.message.orEmpty(), "Try again" to { load() })
        }
    }

    private fun showEmptyIfNeeded() {
        if (shown.isNotEmpty()) { stateView.hide(); return }
        val c = category
        when {
            searching && query.isNotEmpty() -> stateView.message(R.drawable.ic_search, "No results", "Nothing matches \"$query\".")
            c == Category.GALLERY -> stateView.message(R.drawable.ic_folder_open, galleryFilter.emptyText, "", "Refresh" to { load() })
            c != null -> stateView.message(R.drawable.ic_folder_open, HomeCategories.emptyText(c), "", "Refresh" to { load() })
            else -> stateView.message(R.drawable.ic_folder_open, "This folder is empty", "")
        }
    }

    /** The Gallery and Apps list newest first; the songs of a Music folder list A to Z (the way an album plays). The person's own choice wins. */
    private fun effectiveSort(): SortSpec {
        val c = category ?: return settings.sort
        categorySort?.let { return it }
        return if (c == Category.AUDIO) SortSpec(SortKey.NAME, true) else SortSpec(SortKey.DATE, false)
    }

    private fun setSort(spec: SortSpec) {
        if (category != null) categorySort = spec else settings.sort = spec
        reapplySort()
    }

    private fun reapplySort() {
        // Sorting is cheap and local, but a reload keeps subtitles, categories and hidden-file filtering consistent in one path.
        if (searching && query.isNotEmpty()) runSearch() else load()
    }

    private fun restoreScroll() {
        val key = restoreScrollFor ?: return
        restoreScrollFor = null
        val pos = scrollMemory[key] ?: return
        (recycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, 0)
    }

    private fun rememberScroll() {
        val lm = recycler.layoutManager as? LinearLayoutManager ?: return
        val key = folderId ?: return
        scrollMemory[key] = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
    }

    // ---- Header, breadcrumb, counts ---------------------------------------------------------------------

    private fun currentProvider(): StorageProvider? = providerId?.let { registry.get(it) }

    private fun renderHeader() {
        val c = category
        val storages = inStorages()
        val pend = pending
        val title = when {
            storages && pend != null -> (if (pend.kind == TransferKind.COPY) "Copy to" else "Move to")
            storages -> "Browse"
            c != null && albumFolder != null -> albumTitle ?: HomeCategories.title(c)
            c != null && albumGroup != null -> albumGroupTitle ?: HomeCategories.title(c)
            // A filtered Gallery is named for what it shows.
            c == Category.GALLERY && galleryFilter != GalleryFilter.ALL -> galleryFilter.label
            c != null -> HomeCategories.title(c)
            chain.isNotEmpty() -> chain.last().name
            else -> currentProvider()?.label ?: "Browse"
        }
        titleView.text = title
        newFolderButton.visibility = if (c == null && !storages && writable && !searching) View.VISIBLE else View.GONE
        // The grid / list toggle sits beside search on every file view; the album list of Photos has no list form, and the storage list none.
        viewButton.visibility = if (storages || foldersShown()) View.GONE else View.VISIBLE
        val showsGrid = gridNow()
        viewButton.setImageDrawable(ViewerUi.icon(activity, if (showsGrid) R.drawable.ic_list else R.drawable.ic_grid, p.foreground))
        viewButton.contentDescription = if (showsGrid) "List view" else "Grid view"
        galleryBar.visible = c == Category.GALLERY && albumFolder == null && albumGroup == null && !searching && !selecting
        // Music: the bar along the bottom holds Play and Shuffle for a folder (Shuffle all above the list of folders) and the song that plays.
        val onMusic = c == Category.AUDIO && !searching && !selecting
        dock.configure(
            onMusic,
            when {
                !onMusic || !loadedOnce || allEntries.isEmpty() -> MusicDock.Pills.NONE
                albumFolder != null -> MusicDock.Pills.PLAY_AND_SHUFFLE
                else -> MusicDock.Pills.SHUFFLE_ALL
            }
        )
        normalRow.visibility = if (!selecting && !searching) View.VISIBLE else View.GONE
        selectionRow.visibility = if (selecting) View.VISIBLE else View.GONE
        searchRow.visibility = if (searching && !selecting) View.VISIBLE else View.GONE
        // Inside the Gallery, Music or Apps the search looks in that category only, so there is nothing to choose.
        scopeRow.visibility = if (searching && !selecting && !storages && c == null) View.VISIBLE else View.GONE
        updateScopeChips()
        selectionTitle.text = if (selected.isEmpty()) "Select items" else "${selected.size} selected"
        selectAllButton.contentDescription = if (selected.size == shown.size && shown.isNotEmpty()) "Deselect all" else "Select all"

        // The path shows from the second step on; the top of a storage is already the title, so a row that only repeated it is left out.
        crumbScroll.visibility = if (c == null && !searching && !selecting && (chain.size > 1 || (chain.isNotEmpty() && pend != null))) View.VISIBLE else View.GONE
        if (crumbScroll.visibility == View.VISIBLE) buildCrumbs()

        sortLabel.text = FmDialogs.sortLabel(effectiveSort())
        sortButton.visibility = if (storages && !searching) View.GONE else View.VISIBLE
        countView.text = when {
            selecting -> PathUtil.summary(selected.values.map { it.item }).ifEmpty { "Nothing selected" }
            storages && !searching -> if (pend != null) "Choose where to put ${if (pend.items.size == 1) "\"${pend.items[0].name}\"" else "${pend.items.size} items"}" else if (shown.size == 1) "1 storage" else "${shown.size} storages"
            else -> if (shown.size == 1) "1 item in total" else "${shown.size} items in total"
        }
        infoRow.visibility = if (loadedOnce && !(foldersShown() && !selecting)) View.VISIBLE else View.GONE
        limitedBanner.visibility = if (limitedAccess && !selecting && !searching) View.VISIBLE else View.GONE
        savedBanner.visibility = if (savedAt > 0 && !selecting && !searching) View.VISIBLE else View.GONE
        if (savedAt > 0) savedText.text = "Saved view from " + android.text.format.DateUtils.getRelativeTimeSpanString(savedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS) +
            ". " + (savedReason ?: "Not reachable right now") + "."


        val showSelectBar = selecting && pending == null
        selectBar.visibility = if (showSelectBar) View.VISIBLE else View.GONE
        pasteBar.visibility = if (pending != null && !selecting) View.VISIBLE else View.GONE
        // The Home / Browse bar belongs to the two top-level screens: Home and the storage list. Inside a storage, a folder or a category
        // the screen is a plain file view with no bar under it, as in a system file manager.
        updateNav()
        if (showSelectBar) updateSelectBarState()
        if (pending != null) updatePasteBar()
    }

    private fun buildCrumbs() {
        crumbRow.removeAllViews()
        if (pending != null) {
            // Choosing a destination: the first step of the path is the list of storages.
            crumbRow.addView(TextView(activity).apply {
                text = "Storage"; textSize = 17f; setTextColor(p.foreground); maxLines = 1
                setPadding(dp(2), dp(8), dp(2), dp(8)); isClickable = true
                setOnClickListener { openStoragesKeepingPaste() }
            })
            crumbRow.addView(ImageView(activity).apply {
                setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_crumb_arrow, p.secondary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
        chain.forEachIndexed { index, item ->
            val last = index == chain.lastIndex
            if (index > 0) crumbRow.addView(ImageView(activity).apply {
                setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_crumb_arrow, p.secondary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(4); marginEnd = dp(4) })
            crumbRow.addView(TextView(activity).apply {
                text = item.name
                textSize = 17f
                setTextColor(if (last) p.accent else p.foreground)
                maxLines = 1
                setPadding(dp(2), dp(8), dp(2), dp(8))
                isClickable = !last
                if (!last) setOnClickListener { goToFolder(item.itemId) }
                contentDescription = item.name
            })
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun goToFolder(itemId: String) {
        rememberScroll()
        folderId = itemId
        resetTransient()
        load()
    }

    // ---- Back handling -------------------------------------------------------------------------------

    private fun onBackArrow() { if (!handleBack()) host.showHome() }

    /** Handles Back inside Browse. Returns false when Browse has nothing left to close and Home should be shown. */
    fun handleBack(): Boolean {
        when {
            selecting -> clearSelection()
            searching -> exitSearch()
            category != null && albumFolder != null -> { albumFolder = null; albumTitle = null; resetTransient(); load() }
            category != null && albumGroup != null -> { albumGroup = null; albumGroupTitle = null; resetTransient(); load() }
            category == null && chain.size > 1 -> {
                rememberScroll()
                val parent = chain[chain.size - 2].itemId
                restoreScrollFor = parent
                folderId = parent
                load()
            }
            // The top of a storage reached from the storage list (or while choosing a destination): back to that list.
            (providerId != null || category != null) && (fromStorages || pending != null) -> openStoragesKeepingPaste()
            pending != null -> cancelPaste()
            else -> return false
        }
        return true
    }

    /** The storage list again, with a copy or move that is being set up still waiting for its destination. */
    private fun openStoragesKeepingPaste() {
        category = null; providerId = null; folderId = null
        storagesOpen = true
        fromStorages = false
        clearSelectionSilently()
        if (searching) closeSearchUi()
        showNewPlace()
        updateNav()
        load()
    }

    // ---- Rows ----------------------------------------------------------------------------------------

    override fun viewMode(): ViewMode = if (musicFolders() || (category?.let { Categories.isVisual(it) } == true && categoryAsList)) ViewMode.LIST else settings.viewMode
    override fun isSelecting() = selecting
    override fun isSelected(entry: Entry) = selected.containsKey(entry.key)
    override fun isDimmed(entry: Entry) = pending != null && !entry.item.isDirectory
    /** The Gallery grid is grouped by day while it is sorted by date and not searching. */
    override fun headings(entries: List<Entry>): List<String?>? {
        if (category != Category.GALLERY || !mediaGrid() || searching || effectiveSort().key != SortKey.DATE) return null
        // The list that was just loaded brings its headings with it; any other list (a new sort, a search result) works them out here.
        if (entries === readyHeadingsFor && readyHeadings != null) return readyHeadings
        return com.personalserver.app.storage.DateGroups.starts(entries.map { it.item.modifiedAt }, System.currentTimeMillis(), java.time.ZoneId.systemDefault(), java.util.Locale.getDefault())
    }
    private var readyHeadings: List<String?>? = null
    private var readyHeadingsFor: List<Entry>? = null

    override fun mediaGrid(): Boolean = category?.let { Categories.isVisual(it) } == true && !albumGrid() && !categoryAsList

    /** The Albums tab of the Gallery: one card per folder of pictures and videos, until one is opened. */
    private fun albumGrid(): Boolean = category == Category.GALLERY && galleryTab == GalleryTab.ALBUMS && albumFolder == null && !searching

    /** Music before a folder is opened: one row per folder that holds songs. */
    private fun musicFolders(): Boolean = category == Category.AUDIO && albumFolder == null && !searching

    /** True while the list is folders (album cards or music folder rows) and not files. */
    private fun foldersShown(): Boolean = albumGrid() || musicFolders()

    override fun albumRows(): Boolean = musicFolders()

    /** The shuffle button on a Music folder row: that folder's songs, in random order, from the bar at the bottom. */
    override fun onShuffle(entry: Entry) {
        val folder = entry.album?.folder ?: return
        dock.start(MusicQueue.shuffle(songFiles(songsIn(folder))), entry.item.name)
    }

    /** Play / Shuffle at the bottom of Music: the open folder's songs as listed, or (from the list of folders) all the music. */
    private fun playFolder(shuffle: Boolean) {
        val folder = albumFolder
        val songs = if (folder == null) songsIn(null) else shown.filter { !it.item.isDirectory }.map { it.item }
        val files = songFiles(songs)
        val start = if (shuffle) MusicQueue.shuffle(files) else MusicQueue.play(files)
        dock.start(start, folder?.let { albumTitle })
    }

    /** The songs of [folder] (all the music when null) as the saved index holds them: what Shuffle hands to the player. */
    private fun songsIn(folder: String?): List<StorageItem> {
        val raw = services.categoryIndex.peek(Category.AUDIO.id)?.items ?: return emptyList()
        val items = ItemFilter.visible(raw, settings.showHidden)
        return if (folder == null) items else com.personalserver.app.storage.Albums.inFolder(items, folder)
    }

    /** The song that plays changed: the rows of the one that stopped and of the one that started are drawn again (the name of the playing one is coloured). */
    private fun repaintSongs(old: String?, new: String?) {
        if (category != Category.AUDIO) return
        val rows = shown.filter { !it.item.isDirectory && (it.item.itemId == old || it.item.itemId == new) }
        if (rows.isNotEmpty()) adapter.entriesChanged(rows)
    }

    override fun isNowPlaying(entry: Entry): Boolean = !entry.item.isDirectory && dock.isNowPlaying(entry.item.itemId)

    private fun songFiles(items: List<StorageItem>): List<File> = items.mapNotNull { registry.get(it.storageId)?.localFile(it.itemId) }

    /** Whether the list is drawn as rows (with a thin line between them) and not as a grid. */
    private fun listLike(): Boolean = !albumGrid() && !mediaGrid() && viewMode() == ViewMode.LIST

    private fun gridNow(): Boolean = albumGrid() || mediaGrid() || viewMode() == ViewMode.GRID

    /** The grid / list toggle of the top bar: pictures and videos switch between the picture grid and rows, everything else between icons and rows. */
    private fun toggleView() {
        val c = category
        if (c != null && Categories.isVisual(c)) { categoryAsList = !categoryAsList; load() }
        else settings.viewMode = if (settings.viewMode == ViewMode.GRID) ViewMode.LIST else ViewMode.GRID
        applyViewMode(); adapter.notifyDataSetChanged(); renderHeader()
    }

    /** The heading above [position] while a list is sorted by size, or null. */
    private fun groupLabel(position: Int): String? {
        val c = category ?: return null
        if (Categories.isVisual(c) || effectiveSort().key != SortKey.SIZE || !listLike()) return null
        val entry = adapter.entryAt(position) ?: return null
        return if (entry.item.isDirectory) null else com.personalserver.app.storage.SizeGroups.label(entry.item.size)
    }

    override fun onClick(entry: Entry) {
        when {
            entry.album != null && entry.album.isGroup -> { albumGroup = entry.album.folder; albumGroupTitle = entry.album.name; resetTransient(); load() }
            entry.album != null -> { albumFolder = entry.album.folder; albumTitle = entry.album.name; resetTransient(); load() }
            selecting -> toggle(entry)
            entry.disabled -> toast(entry.subtitle)
            // A locked vault asks for the fingerprint (or screen lock) first, from the list of storages as from Home, then opens.
            entry.item.isDirectory && vaultLocked(entry.item.storageId) -> host.unlockVault { onClick(entry) }
            entry.item.isDirectory -> {
                rememberScroll()
                val owner = entry.item.storageId
                val fromList = inStorages()
                if (owner != providerId || category != null || searching) { providerId = owner; category = null }
                storagesOpen = false
                if (fromList) fromStorages = true
                folderId = entry.item.itemId
                resetTransient()
                load()
            }
            pending != null -> Unit
            else -> openFile(entry)
        }
    }

    override fun onLongClick(entry: Entry) {
        // A storage in the list of storages can't be selected, but it can be put on the home screen or in the widget.
        if (pending == null && inStorages() && !entry.disabled && entry.storageKind != null) {
            PinActions.storageOptions(activity, entry.item.storageId, entry.item.name.ifBlank { "Storage" }, { onClick(entry) })
            return
        }
        // A card of the Gallery's Albums: pin it, hide it, rename its folder.
        if (entry.album != null && category == Category.GALLERY && pending == null) { showAlbumMenu(entry.album); return }
        if (pending != null || inStorages() || entry.disabled || entry.album != null) return
        val starts = !selecting
        selecting = true
        toggle(entry, starts)
    }

    /**
     * Ticks or unticks one row. Starting or ending the selection changes every row (the tick boxes appear or go), so the whole list is drawn
     * again; ticking one more row changes that row only, which keeps a tap in a long list from re-binding every visible row.
     */
    private fun toggle(entry: Entry, starts: Boolean = false) {
        if (selected.remove(entry.key) == null) selected[entry.key] = entry
        val ends = selected.isEmpty()
        if (ends) selecting = false
        if (starts || ends) adapter.notifyDataSetChanged() else adapter.entriesChanged(listOf(entry))
        renderHeader()
    }

    private fun selectAll() {
        if (selected.size == shown.size) { selected.clear(); selecting = false } else { shown.forEach { selected[it.key] = it }; selecting = true }
        adapter.notifyDataSetChanged()
        renderHeader()
    }

    fun clearSelection() { clearSelectionSilently(); adapter.notifyDataSetChanged(); renderHeader() }
    private fun clearSelectionSilently() { selected.clear(); selecting = false }

    private fun openFile(entry: Entry) {
        val provider = registry.get(entry.item.storageId) ?: return toast("This location isn't available")
        if (provider.kind == LocationKind.VAULT) { openVaultFile(provider, entry); return }
        // A song of Music plays from the bar at the bottom with the rest of its folder after it, like a music player. (Music is Personal Server's own
        // player, so Android's "Open with" choice is not asked here, as it is for a song found in a folder.)
        if (category == Category.AUDIO) {
            val songs = shown.filter { !it.item.isDirectory }.mapNotNull { e -> registry.get(e.item.storageId)?.localFile(e.item.itemId) }
            val tapped = provider.localFile(entry.item.itemId)
            val at = songs.indexOfFirst { it.path == tapped?.path }
            if (at >= 0) { dock.start(MusicQueue.from(songs, at), albumTitle, entry.item.durationMs); return }
        }
        if (provider.localFile(entry.item.itemId) != null) {
            // Neighbours in the same listing become the collection a picture or video viewer can swipe through.
            val files = shown.filter { !it.item.isDirectory && it.item.storageId == entry.item.storageId }.mapNotNull { provider.localFile(it.item.itemId) }
            val index = files.indexOfFirst { it.path == provider.localFile(entry.item.itemId)?.path }
            // In the Gallery (and the Images and Videos lists) a tap opens the picture in Personal Server's own viewer at once, like any gallery:
            // Android's "Open with" question is for files found in folders.
            if (index >= 0 && category != null && Categories.isVisual(category!!)) ViewerOpenCoordinator.openMedia(activity, files, index, { toast(it) })
            else if (index >= 0) ViewerOpenCoordinator.openLocal(activity, files, index, { toast(it) }, services.settings.openWithSystemChoice)
            return
        }
        openRemoteFile(provider, entry, shown, savedAt)
    }

    /**
     * A file of the private vault is decrypted into a private cache folder and opened from there in Personal Server's own viewer (never handed to
     * another app on its own). The copies are removed as soon as the vault locks, and when the app starts.
     */
    private fun openVaultFile(provider: StorageProvider, entry: Entry) {
        val item = entry.item
        if (item.size > 8L * 1024 * 1024) toast("Decrypting…")
        io.execute {
            try {
                val dir = File(File(activity.cacheDir, "vault-open"), item.itemId)
                dir.mkdirs()
                val target = File(dir, com.personalserver.app.ShareNaming.sanitizeFileName(item.name, 120))
                if (!target.isFile || target.length() != item.size) {
                    val partial = File(dir, ".part")
                    provider.openRead(item.itemId).use { input -> partial.outputStream().use { out -> input.copyTo(out, 128 * 1024) } }
                    if (target.exists()) target.delete()
                    if (!partial.renameTo(target)) throw StorageException(StorageException.Kind.IO, "The decrypted copy could not be made")
                }
                services.main.post { ViewerOpenCoordinator.openLocal(activity, listOf(target), 0, { toast(it) }, false) }
            } catch (e: StorageException) {
                services.main.post { toast(if (e.kind == StorageException.Kind.DENIED) "The private vault is locked" else "Couldn't open it: ${e.message}") }
            } catch (e: Exception) {
                services.main.post { toast("Couldn't open it: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    /** The storage this screen is showing ("vault" for the private vault), or null on Home-like lists. */
    fun showingStorage(): String? = providerId

    /** A pinned file of Google Drive or of another phone, opened from the home screen or the widget exactly as if it had been tapped in its folder. */
    fun openPinned(item: StorageItem) {
        val provider = registry.get(item.storageId) ?: return toast("This location isn't available")
        val entry = Entry(item, "")
        openRemoteFile(provider, entry, listOf(entry), 0L)
    }

    /**
     * Opens a file that does not live on this phone: its offline copy when there is one, a stream for a video or song, otherwise a download first.
     * [shown] are the files around it in the list it was tapped in (what a picture viewer may swipe through) and [savedAt] is when that list was
     * saved (0 for a live one).
     */
    private fun openRemoteFile(provider: StorageProvider, entry: Entry, shown: List<Entry>, savedAt: Long) {
        // A file that was saved offline opens from this phone with or without a connection, together with the other saved files of its folder.
        if (provider.kind == LocationKind.DEVICE || provider.kind == LocationKind.DRIVE) {
            val store = services.offline
            fun copyOf(i: StorageItem): java.io.File? = if (savedAt > 0) store.fileFor(provider.id, i.itemId) else store.currentFor(provider.id, i)
            val mine = copyOf(entry.item)
            if (mine != null) {
                val files = shown.filter { !it.item.isDirectory && it.item.storageId == entry.item.storageId }.mapNotNull { copyOf(it.item) }
                val index = files.indexOfFirst { it.path == mine.path }
                ViewerOpenCoordinator.openLocal(activity, files.ifEmpty { listOf(mine) }, index.coerceAtLeast(0), { toast(it) }, services.settings.openWithSystemChoice)
                return
            }
        }
        if (entry.unavailable) return toast("Connect to ${provider.label} to open this file")
        // A file of a saved view that was opened before is still on this phone.
        if (savedAt > 0) OpenCache.cachedCopy(activity, provider.id, entry.item)?.let { copy -> ViewerOpenCoordinator.openLocal(activity, listOf(copy), 0, { toast(it) }, services.settings.openWithSystemChoice); return }
        // A video or a song on another phone or in Drive plays as it arrives.
        if (savedAt == 0L && StreamOpen.canStream(provider, entry.item)) {
            toast("Starting…")
            StreamOpen.open(activity, services, provider, shown.map { it.item }.filter { it.storageId == entry.item.storageId }, entry.item) { toast(it) }
            return
        }
        // A picture of another phone or of Drive opens with the other pictures of its folder, to swipe through like on this phone.
        // (With Android's own chooser in charge the picture is copied and handed over alone: another app cannot fetch the rest of the folder.)
        if (savedAt == 0L && !services.settings.openWithSystemChoice && FileClassifier.byName(entry.item.name) == FileType.IMAGE && (provider.kind == LocationKind.DEVICE || provider.kind == LocationKind.DRIVE)) {
            val pictures = shown.map { it.item }.filter { !it.isDirectory && it.storageId == entry.item.storageId && FileClassifier.byName(it.name) == FileType.IMAGE }
            val at = pictures.indexOfFirst { it.itemId == entry.item.itemId }
            if (at >= 0 && pictures.size > 1) { downloadAndOpen(provider, entry.item, pictures, at); return }
        }
        downloadAndOpen(provider, entry.item)
    }

    /**
     * Copies a file that cannot be streamed to this phone, then opens the copy. The progress and a Cancel button show at once (not only for
     * a big file: a small one over a slow Wi-Fi looked like nothing was happening). The copy runs on [openPool], so folders keep loading
     * and the screen keeps answering while it runs. For a picture with neighbours ([pictures], opened at [at]) the viewer is given the whole
     * folder: the chosen one is ready when it opens and the rest are fetched when the viewer reaches them.
     */
    private fun downloadAndOpen(provider: StorageProvider, item: StorageItem, pictures: List<StorageItem> = emptyList(), at: Int = 0) {
        openCancel?.cancel()
        val cancel = CancelToken().also { openCancel = it }
        val tiny = item.size in 0..(128 * 1024)
        if (tiny) toast("Opening…") else showProgress("Downloading \"${item.name}\"…", cancel)
        var lastTick = 0L
        openPool.execute {
            try {
                val local = OpenCache.materialize(activity, provider, item, cancel) { done ->
                    val now = System.currentTimeMillis()
                    if (!tiny && item.size > 0 && now - lastTick > 250) {
                        lastTick = now
                        services.main.post { if (!cancel.cancelled) bannerText.text = "Downloading \"${item.name}\"… ${(done * 100 / item.size).toInt().coerceIn(0, 100)}%" }
                    }
                }
                if (pictures.size > 1) {
                    val (from, to) = com.personalserver.app.CollectionPolicy.window(pictures.size, at)
                    val group = pictures.subList(from, to)
                    val uris = group.map { RemoteContentProvider.uriFor(activity, it) }
                    val intent = com.personalserver.app.ViewerRouter.forwardCollectionIntent(activity, uris, group.indexOfFirst { it.itemId == item.itemId }.coerceAtLeast(0), FileType.IMAGE)
                    services.main.post {
                        if (!tiny) hideProgress()
                        if (!activity.isFinishing && !cancel.cancelled) try { activity.startActivity(intent) } catch (_: Exception) { toast("Couldn't open this file") }
                    }
                } else services.main.post {
                    if (!tiny) hideProgress()
                    if (!activity.isFinishing && !cancel.cancelled) ViewerOpenCoordinator.openLocal(activity, listOf(local), 0, { toast(it) }, services.settings.openWithSystemChoice)
                }
            } catch (e: StorageException) {
                services.main.post { if (!tiny) hideProgress(); if (e.kind != StorageException.Kind.CANCELLED) toast(e.message ?: "Couldn't open this file") }
            } catch (e: Exception) {
                services.main.post { if (!tiny) hideProgress(); toast(e.message ?: "Couldn't open this file") }
            }
        }
    }

    private fun showProgress(text: String, cancel: CancelToken) {
        services.main.removeCallbacks(hideBanner)
        bannerText.text = text
        bannerAction.text = "Cancel"
        bannerAction.visibility = View.VISIBLE
        bannerAction.setOnClickListener { cancel.cancel(); hideProgress() }
        banner.visibility = View.VISIBLE
    }

    private fun hideProgress() { services.main.removeCallbacks(hideBanner); banner.visibility = View.GONE }

    // ---- View mode ------------------------------------------------------------------------------------

    /**
     * The window changed size (a tablet was rotated, split-screen was entered or the window was resized). The activity handles that
     * itself, so the grid's column count and the centred column's side padding are worked out again here; a resize that changes
     * neither leaves the list, and where it is scrolled to, alone.
     */
    fun onWindowResized() {
        val key = layoutKey()
        if (key != appliedLayoutKey) applyViewMode()
    }

    /** The width this screen has right now, in pixels (before it is first laid out: the window's). */
    private fun screenWidthPx(): Int = view.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels

    private fun layoutKey() = "${screenWidthPx()}/${viewMode()}/${albumGrid()}/${mediaGrid()}/${musicFolders()}"

    private fun applyViewMode() {
        appliedLayoutKey = layoutKey()
        val metrics = activity.resources.displayMetrics
        val widthPx = screenWidthPx()
        val media = mediaGrid()
        val albums = albumGrid()
        // On a tablet the list is a centred column instead of rows a thousand dp wide.
        val side = WidthCap.side(widthPx, dp(if (media || albums) 900 else WidthCap.MAX_DP))
        listSide = side
        val contentDp = ((widthPx - 2 * side) / metrics.density).toInt()
        when {
            // Photos albums: three to a row on a phone. Pictures and videos: four to a row on a phone, more on a wider window.
            albums -> recycler.layoutManager = GridLayoutManager(activity, (contentDp / 104).coerceIn(3, 7))
            media -> recycler.layoutManager = GridLayoutManager(activity, (contentDp / 80).coerceIn(4, 12)).also { grid ->
                // A day heading runs across the whole row.
                grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int) = if (adapter.isHeader(position)) grid.spanCount else 1
                }
            }
            viewMode() == ViewMode.GRID -> recycler.layoutManager = GridLayoutManager(activity, (contentDp / 100).coerceIn(3, 9))
            else -> recycler.layoutManager = LinearLayoutManager(activity)
        }
        gridInset = if (albums) dp(10) else if (media) dp(1) else if (viewMode() == ViewMode.GRID) dp(8) else 0
        applyListPadding()
        recycler.adapter = adapter
    }

    /** Side padding for a centred column on a tablet, and room under the list for the gesture bar when no bottom bar is showing. */
    private fun applyListPadding() {
        recycler.setPadding(listSide + gridInset, 0, listSide + gridInset, dp(12) + (if (navVisible || galleryBar.visible || dock.visible) 0 else bottomInset))
    }

    // ---- Overflow menu -------------------------------------------------------------------------------

    private fun showOverflow() {
        val rows = ArrayList<MenuAction>()
        val grid = gridNow()
        when {
            inStorages() -> {
                rows += MenuAction("add", "Add storage", R.drawable.ic_add, MenuGroup.FILE) { host.addStorage() }
                rows += MenuAction("refresh", "Refresh", R.drawable.ic_reload, MenuGroup.FILE) { load() }
            }
            else -> {
                rows += MenuAction("select", "Select", R.drawable.ic_select_all, MenuGroup.FILE) { if (shown.isNotEmpty()) { selecting = true; adapter.notifyDataSetChanged(); renderHeader() } }
                // The folder on screen can be kept on this phone as a whole (another device or Drive only).
                if (category == null && !searching && chain.isNotEmpty()) {
                    val here = chain.last()
                    rows += SelectionActions.offlineRows(activity, services, listOf(here), { load() }, chain.dropLast(1).map { it.itemId })
                        .map { r -> MenuAction(r.id, if (r.id == "offline_save") "Save this folder offline" else r.title, r.iconRes, r.group, r.subtitle, r.enabled, r.destructive, r.onClick) }
                }
                // The folder on screen can be put on the home screen or in the Quick access widget.
                if (category == null && !searching && chain.isNotEmpty()) rows += PinActions.menuRows(activity, services, listOf(chain.last()), {})
                    .map { r -> MenuAction(r.id, if (r.id == "pin_home") "Add this folder to home screen" else "Add this folder to widget", r.iconRes, r.group, r.subtitle, r.enabled, r.destructive, r.onClick) }
                if (category == Category.GALLERY && !searching) rows += MenuAction("show", "Show", R.drawable.ic_visibility, MenuGroup.VIEWER) { chooseGalleryFilter() }
                if (category == Category.GALLERY && !searching && galleryTab == GalleryTab.ALBUMS) rows += MenuAction("albums", "Manage albums", R.drawable.ic_albums, MenuGroup.VIEWER) { manageAlbums() }
                rows += MenuAction("sort", "Sort by", R.drawable.ic_sort, MenuGroup.VIEWER) { FmDialogs.sort(activity, effectiveSort()) { spec -> setSort(spec) } }
                if (!foldersShown()) rows += MenuAction("view", if (grid) "List view" else "Grid view", if (grid) R.drawable.ic_list else R.drawable.ic_grid, MenuGroup.VIEWER) { toggleView() }
                rows += MenuAction("hidden", if (settings.showHidden) "Hide hidden files" else "Show hidden files", R.drawable.ic_visibility, MenuGroup.VIEWER) {
                    settings.showHidden = !settings.showHidden; load()
                }
                rows += MenuAction("refresh", "Refresh", R.drawable.ic_reload, MenuGroup.VIEWER) { load() }
            }
        }
        ViewerUi.showMenu(activity, moreButton, rows)
    }

    // ---- Gallery albums: pin, hide, rename, group ----------------------------------------------------------

    private fun savePrefs(next: com.personalserver.app.storage.AlbumPrefs) { settings.albumPrefs = next; load() }

    /** What a long press on an album card offers. A group (a folder with folders inside) can be pinned and hidden; a plain album can also be renamed. */
    private fun showAlbumMenu(album: com.personalserver.app.storage.Album) {
        val prefs = settings.albumPrefs
        val pinned = album.folder in prefs.pinned
        val rows = ArrayList<ViewerUi.OptionRow>()
        rows += ViewerUi.OptionRow(if (pinned) "Unpin from the top" else "Pin to the top", null, R.drawable.ic_keep) { savePrefs(prefs.withPinned(album.folder, !pinned)) }
        if (!album.isGroup) rows += ViewerUi.OptionRow("Rename", "Renames the folder", R.drawable.ic_rename) { renameAlbum(album) }
        rows += ViewerUi.OptionRow("Hide album", "Its pictures leave the Gallery until you show it again", R.drawable.ic_visibility) {
            savePrefs(prefs.withHidden(album.folder, true)); toast("Hidden. Manage albums brings it back.")
        }
        ViewerUi.showOptionsDialog(activity, album.name, rows)
    }

    private fun renameAlbum(album: com.personalserver.app.storage.Album) {
        val owner = registry.localOwnerOf(album.folder) ?: return toast("This album can't be renamed")
        val siblings = try { File(album.folder).parentFile?.list()?.toList().orEmpty() } catch (_: Exception) { emptyList() }
        FmDialogs.prompt(activity, "Rename album", album.name, "Album name", "Rename", false, { PathUtil.nameProblem(it, siblings, album.name) }) { typed ->
            val name = typed.trim()
            if (name == album.name) return@prompt
            io.execute {
                try {
                    val item = owner.rename(album.folder, name)
                    services.main.post {
                        settings.albumPrefs = settings.albumPrefs.renamed(album.folder, item.itemId)
                        services.noteMediaChanged()
                        load()
                    }
                } catch (e: Exception) { services.main.post { toast("Couldn't rename: ${e.message ?: "something went wrong"}") } }
            }
        }
    }

    /** Group on or off, and the albums that are hidden (tap one to show it again). */
    private fun manageAlbums() {
        val prefs = settings.albumPrefs
        val rows = ArrayList<ViewerUi.OptionRow>()
        rows += ViewerUi.OptionRow("Group folders", "A folder with folders inside is one album", R.drawable.ic_albums, prefs.group) { savePrefs(prefs.withGroup(!prefs.group)) }
        if (prefs.hidden.isEmpty()) rows += ViewerUi.OptionRow("No hidden albums", "Long press an album to hide it", R.drawable.ic_visibility) { }
        else {
            rows += ViewerUi.OptionRow("Hidden albums (${prefs.hidden.size})", "Tap to show them again", R.drawable.ic_visibility) { showHiddenAlbums() }
            rows += ViewerUi.OptionRow("Show all albums", null, R.drawable.ic_check) { savePrefs(com.personalserver.app.storage.AlbumPrefs(emptySet(), prefs.pinned, prefs.group)) }
        }
        ViewerUi.showOptionsDialog(activity, "Manage albums", rows)
    }

    private fun showHiddenAlbums() {
        val prefs = settings.albumPrefs
        val folders = prefs.hidden.sortedBy { it.substringAfterLast('/').lowercase() }
        if (folders.isEmpty()) return
        ViewerUi.showChoiceDialog(activity, "Hidden albums", folders.map { ViewerUi.ChoiceOption(it.substringAfterLast('/'), R.drawable.ic_folder, it.substringBeforeLast('/', "")) }, -1) { i ->
            savePrefs(prefs.withHidden(folders[i], false))
        }
    }

    /** Pictures and videos, only pictures or only videos. */
    private fun chooseGalleryFilter() {
        val all = GalleryFilter.values()
        ViewerUi.showChoiceDialog(activity, "Show", all.map { ViewerUi.ChoiceOption(it.label) }, all.indexOf(galleryFilter)) { i ->
            if (all[i] != galleryFilter) { galleryFilter = all[i]; load() }
        }
    }

    // ---- New folder, rename, details -------------------------------------------------------------------

    private fun promptNewFolder() {
        val provider = currentProvider() ?: return
        val parent = folderId ?: return
        val existing = allEntries.map { it.item.name }
        FmDialogs.prompt(activity, "New folder", "", "Folder name", "Create", false, { PathUtil.nameProblem(it, existing) }) { name ->
            runOp("Couldn't create the folder") { provider.createDirectory(parent, name.trim()) }
        }
    }

    private fun promptRename(item: StorageItem) {
        val provider = registry.get(item.storageId) ?: return
        val siblings = allEntries.map { it.item.name }
        FmDialogs.prompt(activity, "Rename", item.name, "Name", "Rename", !item.isDirectory, { PathUtil.nameProblem(it, siblings, item.name) }) { name ->
            runOp("Couldn't rename") { provider.rename(item.itemId, name.trim()) }
        }
    }

    /** Runs [op] on the background thread, reports a failure with [failure] plus its reason, then reloads the list. */
    private fun runOp(failure: String, op: () -> Unit) {
        io.execute {
            val error = try { op(); null } catch (e: StorageException) { e.message } catch (e: Exception) { e.message ?: "Something went wrong" }
            services.main.post { if (error != null) toast("$failure: $error"); forgetSavedHere(); clearSelectionSilently(); load() }
        }
    }

    /**
     * The folder on screen was just changed on another device: its saved view (shown first while the device is asked again) is now out of
     * date, so it is dropped and the folder is read live. Without this a removed file would reappear for a moment.
     */
    private fun forgetSavedHere() {
        val pid = providerId ?: return
        val fid = folderId ?: return
        if (registry.get(pid)?.kind == LocationKind.DEVICE) services.listings.remove(pid, fid)
    }

    private fun forgetSaved(touched: List<Pair<String, String>>) {
        for ((pid, fid) in touched) if (registry.get(pid)?.kind == LocationKind.DEVICE) services.listings.remove(pid, fid)
    }

    private fun showDetails(items: List<StorageItem>) {
        toast("Calculating…")
        val cancel = CancelToken()
        val timeout = Runnable { cancel.cancel() }
        services.main.postDelayed(timeout, 4000)
        io.execute {
            var total = 0L
            var complete = true
            for (it in items) {
                val provider = registry.get(it.storageId) ?: continue
                try { total += FileOps.sizeOf(provider, it, cancel) } catch (e: Exception) { complete = false }
            }
            services.main.post {
                services.main.removeCallbacks(timeout)
                val rows = ArrayList<Pair<String, String>>()
                val now = System.currentTimeMillis()
                if (items.size == 1) {
                    val it = items[0]
                    val provider = registry.get(it.storageId)
                    rows += "Name" to it.name
                    rows += "Type" to if (it.isDirectory) "Folder" else (it.mime ?: "File")
                    rows += "Size" to (if (complete) PathUtil.formatSize(total).ifEmpty { "0 B" } else "Too large to measure quickly")
                    if (it.modifiedAt > 0) rows += "Modified" to (java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.modifiedAt)))
                    rows += "Location" to (provider?.label.orEmpty() + (it.relativePath?.let { r -> "/" + r.substringBeforeLast('/', "") }?.trimEnd('/') ?: ""))
                    if (provider is LocalStorageProvider) rows += "Path" to it.itemId
                    if (it.isHidden) rows += "Hidden" to "Yes"
                } else {
                    rows += "Selected" to PathUtil.summary(items)
                    rows += "Total size" to (if (complete) PathUtil.formatSize(total).ifEmpty { "0 B" } else "Too large to measure quickly")
                }
                FmDialogs.details(activity, if (items.size == 1) "Details" else "${items.size} items", rows)
                if (now < 0) Unit
            }
        }
    }

    // ---- Selection action bar -------------------------------------------------------------------------

    private fun buildSelectBar() {
        fun action(iconRes: Int, label: String, onClick: () -> Unit): View = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            background = ViewerUi.ripple(activity, null, 0, p.ripple)
            isClickable = true; isFocusable = true
            contentDescription = label
            tag = label
            setOnClickListener { onClick() }
            addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, iconRes, p.foreground)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(TextView(activity).apply { text = label; textSize = 12f; setTextColor(p.foreground); gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
        }
        selectBar.addView(action(R.drawable.ic_copy, "Copy") { beginPaste(TransferKind.COPY) }, LinearLayout.LayoutParams(0, -2, 1f))
        selectBar.addView(action(R.drawable.ic_move, "Move") { beginPaste(TransferKind.MOVE) }, LinearLayout.LayoutParams(0, -2, 1f))
        selectBar.addView(action(R.drawable.ic_share, "Share") { shareSelected() }, LinearLayout.LayoutParams(0, -2, 1f))
        selectBar.addView(action(R.drawable.ic_delete, "Delete") { deleteSelected() }, LinearLayout.LayoutParams(0, -2, 1f))
        selectBar.addView(action(R.drawable.ic_more, "More") { showSelectionMore() }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun updateSelectBarState() {
        val items = selected.values.map { it.item }
        val canChange = items.isNotEmpty() && items.all { it.capabilities.has(Capability.DELETE) }
        for (i in 0 until selectBar.childCount) {
            val b = selectBar.getChildAt(i)
            val enabled = when (b.tag) {
                "Move", "Delete" -> canChange
                "Share" -> items.any { !it.isDirectory }
                else -> items.isNotEmpty()
            }
            b.alpha = if (enabled) 1f else 0.38f
            b.isEnabled = enabled
        }
    }

    private fun shareSelected() {
        val items = selected.values.map { it.item }.filter { !it.isDirectory }
        if (items.isEmpty()) return toast("Folders can't be shared")
        if (items.size < selected.size) toast("Folders were left out")
        io.execute {
            try {
                val files = items.map { item ->
                    val provider = registry.get(item.storageId) ?: throw StorageException(StorageException.Kind.OFFLINE, "Not available")
                    provider.localFile(item.itemId) ?: OpenCache.materialize(activity, provider, item, CancelToken())
                }
                services.main.post { if (!activity.isFinishing) { FmShare.share(activity, files); clearSelection() } }
            } catch (e: Exception) { services.main.post { toast(e.message ?: "Couldn't share") } }
        }
    }

    private fun showSelectionMore() {
        val items = selected.values.map { it.item }
        val rows = ArrayList<MenuAction>()
        if (items.size == 1) rows += MenuAction("rename", "Rename", R.drawable.ic_rename, MenuGroup.FILE, enabled = items[0].capabilities.has(Capability.RENAME)) { promptRename(items[0]) }
        if (items.size == 1 && (category != null || searching)) {
            rows += MenuAction("show", "Show in folder", R.drawable.ic_goto, MenuGroup.FILE) {
                val it0 = items[0]; clearSelection()
                if (searching) closeSearchUi()
                category = null; storagesOpen = false; fromStorages = false
                openFolder(it0.storageId, it0.parentId ?: registry.get(it0.storageId)?.rootId)
            }
        }
        rows += MenuAction("details", "Details", R.drawable.ic_info, MenuGroup.FILE) { showDetails(items) }
        val openWithFile = if (items.size == 1 && !items[0].isDirectory) registry.get(items[0].storageId)?.localFile(items[0].itemId) else null
        if (openWithFile != null) {
            rows += MenuAction("open_with", "Open with", R.drawable.ic_open, MenuGroup.FILE) { FmShare.openWith(activity, openWithFile); clearSelection() }
        }
        rows += extraSelectionActions(items, chain.map { it.itemId })
        // Opens above the More button of the bar (never below it, where there is no room), clear of the whole bar.
        ViewerUi.showMenu(activity, selectBar.findViewWithTag<View>("More") ?: selectBar, rows, clear = selectBar)
    }

    // ---- Delete ----------------------------------------------------------------------------------------

    private fun deleteSelected() {
        val items = selected.values.map { it.item }
        if (items.isEmpty()) return
        val kinds = items.mapNotNull { registry.get(it.storageId)?.kind }.toSet()
        val what = if (items.size == 1) "\"${items[0].name}\"" else "${items.size} items"
        val message = when {
            kinds.all { it == com.personalserver.app.storage.LocationKind.PHONE || it == com.personalserver.app.storage.LocationKind.REMOVABLE } ->
                "They move to Recently deleted for 30 days."
            kinds == setOf(com.personalserver.app.storage.LocationKind.COMMON) ->
                "They are deleted on every device that shares Common Storage."
            kinds == setOf(com.personalserver.app.storage.LocationKind.DRIVE) -> "They move to the Google Drive trash."
            kinds == setOf(com.personalserver.app.storage.LocationKind.VAULT) -> "They are deleted from the vault for good."
            kinds == setOf(com.personalserver.app.storage.LocationKind.DEVICE) ->
                "They are deleted on ${registry.get(items[0].storageId)?.label ?: "that device"}."
            else -> "This can't be undone."
        }
        FmDialogs.confirm(activity, "Delete $what?", message, "Delete") { performDelete(items) }
    }

    private fun performDelete(items: List<StorageItem>) {
        io.execute {
            var failed = 0
            var firstError: String? = null
            for (item in items) {
                val provider = registry.get(item.storageId) ?: continue
                try {
                    if (provider is LocalStorageProvider) {
                        val bin = services.trashFor(item.itemId) ?: throw StorageException(StorageException.Kind.INVALID, "Not on a known volume")
                        bin.trash(File(item.itemId))
                    } else provider.delete(item.itemId)
                } catch (e: Exception) { failed++; if (firstError == null) firstError = e.message ?: "Something went wrong" }
            }
            services.main.post {
                toast(when { failed == 0 -> if (items.size == 1) "Deleted" else "Deleted ${items.size} items"; failed == items.size -> "Couldn't delete: $firstError"; else -> "$failed couldn't be deleted: $firstError" })
                forgetSaved(items.map { it.storageId to it.parentId.orEmpty() })
                clearSelectionSilently(); load()
            }
        }
    }

    // ---- Copy / move destination picker ----------------------------------------------------------------

    private fun beginPaste(kind: TransferKind) {
        val items = selected.values.map { it.item }
        if (items.isEmpty()) return
        val sourceId = items[0].storageId
        val sameSource = items.filter { it.storageId == sourceId }
        if (sameSource.size < items.size) toast("Only items from one location can be handled together; using the first group")
        val source = registry.get(sourceId) ?: return
        // Remember the folder the items were chosen in (none from a category or a search): it is offered first in the destination list.
        val here = if (category == null && !searching && providerId == sourceId) folderId else null
        pending = Pending(kind, source, sameSource, hereProvider = here?.let { sourceId }, hereFolder = here)
        clearSelectionSilently()
        if (searching) closeSearchUi()
        // Choosing the destination starts at the list of storages, so another storage (SD card, Drive, Common Storage) is one tap away.
        category = null; providerId = null; folderId = null
        storagesOpen = true; fromStorages = false
        adapter.notifyDataSetChanged()
        load()
        renderHeader()
    }

    /** "Save to Personal Server": the shared files in [batch] wait while the person picks a storage and a folder, starting from the list of storages. */
    fun receiveShared(batch: File) {
        io.execute {
            val provider = LocalStorageProvider("share-in:" + batch.name, "Shared files", LocationKind.PHONE, batch)
            val items = try { provider.listChildren(provider.rootId) } catch (e: Exception) { emptyList() }
            services.main.post {
                if (items.isEmpty()) { batch.deleteRecursively(); toast("Nothing to save"); return@post }
                pending?.sharedBatch?.let { old -> if (old != batch) io.execute { old.deleteRecursively() } }
                pending = Pending(TransferKind.MOVE, provider, items, sharedBatch = batch)
                clearSelectionSilently()
                if (searching) closeSearchUi()
                category = null; providerId = null; folderId = null
                storagesOpen = true; fromStorages = false
                adapter.notifyDataSetChanged()
                load()
                renderHeader()
            }
        }
    }

    private fun updatePasteBar() {
        val pend = pending ?: return
        val verb = if (pend.sharedBatch != null) "Save" else if (pend.kind == TransferKind.COPY) "Copy" else "Move"
        pasteSummary.text = "$verb ${if (pend.items.size == 1) "\"${pend.items[0].name}\"" else "${pend.items.size} items"}"
        pasteConfirm.text = if (pend.sharedBatch != null) "Save here" else if (pend.kind == TransferKind.COPY) "Copy here" else "Move here"
        val ok = writable && category == null && providerId != null
        pasteConfirm.isEnabled = ok
        pasteConfirm.alpha = if (ok) 1f else 0.4f
    }

    private fun cancelPaste() {
        val pend = pending
        pending = null
        pend?.sharedBatch?.let { batch -> io.execute { batch.deleteRecursively() } }
        // Cancelling while the list of storages is up goes back to the folder the items were chosen in.
        if (inStorages() && pend?.hereProvider != null) { openFolder(pend.hereProvider, pend.hereFolder); return }
        adapter.notifyDataSetChanged(); renderHeader()
    }

    private fun confirmPaste() {
        val pend = pending ?: return
        val dest = currentProvider() ?: return toast("Choose a folder first")
        val folder = folderId ?: return
        io.execute {
            val names = try { dest.listChildren(folder).map { it.name.lowercase() }.toSet() } catch (e: Exception) { services.main.post { toast(e.message ?: "Can't read this folder") }; return@execute }
            val sameFolderMove = pend.kind == TransferKind.MOVE && pend.source.id == dest.id && pend.items.all { it.parentId == folder }
            val clashes = pend.items.count { it.name.lowercase() in names }
            services.main.post {
                when {
                    sameFolderMove -> { toast("Already in this folder"); cancelPaste() }
                    clashes == 0 || (pend.kind == TransferKind.COPY && pend.source.id == dest.id && pend.items.all { it.parentId == folder }) -> submitTransfer(pend, dest, folder, ConflictPolicy.KEEP_BOTH)
                    else -> FmDialogs.conflict(activity, clashes) { policy -> if (policy != null) submitTransfer(pend, dest, folder, policy) }
                }
            }
        }
    }

    private fun submitTransfer(pend: Pending, dest: StorageProvider, folder: String, policy: ConflictPolicy) {
        pending = null
        val id = services.transfers.submit(TransferRequest(pend.kind, pend.source, pend.items, dest, folder, policy))
        // Items chosen in the vault are on their way to another storage: the vault locks now (the transfer keeps the key until it is done).
        if (pend.source.kind == LocationKind.VAULT && !inVaultNow()) host.vaultLeft()
        bannerJobId = id
        // Folders of another device that this transfer changes: their saved views are dropped when it ends (see onTransfer).
        transferTouches[id] = listOf(dest.id to folder) + if (pend.kind == TransferKind.MOVE) pend.items.map { pend.source.id to it.parentId.orEmpty() }.distinct() else emptyList()
        TransferService.start(activity)
        adapter.notifyDataSetChanged()
        renderHeader()
    }

    // ---- Transfer banner -------------------------------------------------------------------------------

    /** Tries a failed copy or move again; one that goes into or out of the private vault asks for the fingerprint first if the vault has locked since. */
    private fun retryTransfer(id: Long) {
        val touchesVault = transferTouches[id]?.any { registry.get(it.first)?.kind == LocationKind.VAULT } == true
        if (touchesVault && !services.vault.isUnlocked) host.unlockVault { services.transfers.retry(id) } else services.transfers.retry(id)
    }

    private fun onTransfer(status: TransferStatus) {
        val text = TransferText.describe(status)
        services.main.removeCallbacks(hideBanner)
        bannerText.text = text
        banner.visibility = View.VISIBLE
        when (status.state) {
            TransferState.QUEUED, TransferState.RUNNING -> {
                bannerAction.text = "Cancel"
                bannerAction.setOnClickListener { services.transfers.cancel(status.id) }
                bannerAction.visibility = View.VISIBLE
                // Refresh the list at most twice a second while a big copy runs, so new files show up as they finish.
                val now = System.currentTimeMillis()
                if (status.itemsDone > 0 && now - lastReported > 1500) { lastReported = now }
            }
            TransferState.FAILED -> {
                transferTouches[status.id]?.let { forgetSaved(it) }
                bannerAction.text = "Retry"
                bannerAction.setOnClickListener { retryTransfer(status.id) }
                bannerAction.visibility = View.VISIBLE
                load()
                services.main.postDelayed(hideBanner, 8000)
            }
            TransferState.DONE, TransferState.CANCELLED -> {
                transferTouches.remove(status.id)?.let { forgetSaved(it) }
                bannerAction.visibility = View.GONE
                load()
                services.main.postDelayed(hideBanner, 3000)
            }
        }
    }

    // ---- Search -----------------------------------------------------------------------------------------

    private fun scopeChip(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = label; textSize = 14f
        setPadding(dp(14), dp(7), dp(14), dp(7))
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun updateScopeChips() {
        val all = settings.searchAllLocations
        fun style(chip: TextView, on: Boolean) {
            chip.setTextColor(if (on) p.onAccent else p.foreground)
            chip.background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(if (on) p.accent else p.surfaceRaised) }
        }
        style(scopeThis, !all); style(scopeAll, all)
        scopeThis.text = if (category != null) "This category" else "This folder"
    }

    private fun setSearchAll(all: Boolean) {
        settings.searchAllLocations = all
        updateScopeChips()
        if (query.isNotEmpty()) runSearch()
    }

    fun startSearch() {
        if (!hasPlace()) return
        val foldersBefore = foldersShown()
        searching = true
        clearSelectionSilently()
        searchField.setText("")
        // While searching, the Gallery's albums and the Music folders give way to the files inside them, so a song or a picture can be found.
        if (foldersBefore) load()
        renderHeader()
        searchField.requestFocus()
        (activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(searchField, 0)
    }

    private fun exitSearch() {
        closeSearchUi()
        // The Gallery's albums and the Music folders were swapped for the plain list of files while searching: bring them back.
        if (category != null && albumFolder == null && (category == Category.AUDIO || galleryTab == GalleryTab.ALBUMS)) { load(); renderHeader(); return }
        shown = allEntries; adapter.submit(shown); showEmptyIfNeeded(); renderHeader()
    }

    private fun closeSearchUi() {
        searching = false
        query = ""
        searchToken.cancel()
        searchRunnable?.let { services.main.removeCallbacks(it) }
        hideKeyboard()
        searchField.setText("")
    }

    private fun hideKeyboard() {
        (activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchField.windowToken, 0)
    }

    private fun onQueryChanged(text: String) {
        if (!searching) return
        query = text.trim()
        searchRunnable?.let { services.main.removeCallbacks(it) }
        searchToken.cancel()
        if (query.isEmpty()) { shown = allEntries; adapter.submit(shown); showEmptyIfNeeded(); renderHeader(); return }
        searchRunnable = Runnable { runSearch() }.also { services.main.postDelayed(it, 300) }
    }

    private fun runSearch() {
        val q = query
        if (q.isEmpty()) return
        val cat = category
        if (cat != null) {
            // Inside a category the list is already in memory: filter it.
            val hits = ItemFilter.byName(allEntries.map { it.item }, q)
            shown = allEntries.filter { e -> hits.any { it === e.item } }
            adapter.submit(shown); showEmptyIfNeeded(); renderHeader()
            return
        }
        searchToken.cancel()
        val token = CancelToken().also { searchToken = it }
        val scope: List<Pair<StorageProvider, String>> = if (settings.searchAllLocations || providerId == null) {
            registry.all().filter { true }.map { it to it.rootId }
        } else listOfNotNull(currentProvider()?.let { it to (folderId ?: it.rootId) })
        val sort = settings.sort
        val hidden = settings.showHidden
        val now = System.currentTimeMillis()
        stateView.loading()
        io.execute {
            val found = ArrayList<Entry>()
            try {
                for ((provider, start) in scope) {
                    token.check()
                    val hits = try { provider.search(start, q, 200, token) } catch (e: StorageException) { if (e.kind == StorageException.Kind.CANCELLED) throw e else emptyList() } catch (e: Exception) { emptyList() }
                    for (item in ItemFilter.visible(hits, hidden).sortedWith(sort.comparator())) {
                        val where = item.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() } ?: item.sourceLabel.orEmpty()
                        found += Entry(item, listOf(PathUtil.subtitle(item, -1, now), where).filter { it.isNotEmpty() }.joinToString(" | "))
                    }
                }
            } catch (e: StorageException) { return@execute }
            services.main.post {
                if (token.cancelled || !searching || query != q) return@post
                shown = found
                stateView.hide()
                adapter.submit(shown); showEmptyIfNeeded(); renderHeader()
            }
        }
    }

    // ---- Small helpers ------------------------------------------------------------------------------------

    private fun toast(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
}

/** Folders whose item count is found before a listing is shown (about a screenful), and how many more are counted afterwards. */
private const val FOLDER_COUNTS_BEFORE_SHOWING = 40
private const val FOLDER_COUNTS_AFTER = 400
