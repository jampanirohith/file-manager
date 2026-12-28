package com.filemanager.app.fm

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.widget.TextViewCompat
import com.filemanager.app.MenuAction
import com.filemanager.app.MenuGroup
import com.filemanager.app.R
import com.filemanager.app.UvPalette
import com.filemanager.app.ViewerUi
import com.filemanager.app.ViewerUtils
import com.filemanager.app.storage.AccessMode
import com.filemanager.app.storage.Category
import com.filemanager.app.storage.PathUtil
import java.io.File
import java.util.concurrent.Executors

/** One storage card. Common Storage, Google Drive and paired devices add theirs through [HomeScreen.extraCards]. */
class HomeCardModel(
    val id: String,
    val label: String,
    @param:DrawableRes val iconRes: Int,
    /** The big line: used space ("38.8 GB") or a short state ("Connected"). */
    val primary: String,
    /** Small grey text after the big line ("64.0 GB"). */
    val secondary: String? = null,
    /** Fill of the capacity bar, or null for a card that has no capacity. */
    val fraction: Float? = null,
    /** One line under the numbers when there is no bar ("Not connected", "Waiting for Wi-Fi"). */
    val status: String? = null,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null
)

/**
 * Home: the title, the storage locations as cards, the categories as colour tiles and "Recently deleted". It follows the reference
 * layout (true-black canvas, #1A1A1A glass cards, thin green capacity bars). There is no Recent and no Favourites on purpose.
 */
class HomeScreen(
    private val activity: Activity,
    private val services: AppServices,
    private val host: Host
) {
    interface Host {
        fun openCategory(c: Category)
        fun openLocation(storageId: String)
        fun openSearch()
        fun openSettings()
        fun openTrash()
        fun openAnalyzer()
        fun openPlaylists()
        fun requestAccess()
        /** The one "Add storage" button: Google Drive, another device. */
        fun addStorage()
    }

    /** The cards under "Other storage and devices" (Common Storage, Google Drive, paired devices). Called on the main thread each time Home refreshes. */
    var extraCards: () -> List<HomeCardModel> = { emptyList() }

    private val p = UvPalette.from(activity)
    // Two workers: one reads the sizes of the storages, the other counts the categories, so neither waits for the other.
    private val io = Executors.newFixedThreadPool(2, SafeThreads.factory("uv-home"))
    private var generation = 0
    // What Home knows so far. It is drawn at once on every refresh and then corrected, so the screen never goes back to "…".
    private val sizes = HashMap<String, com.filemanager.app.storage.StorageInfo?>()
    private val sizeAsked = HashSet<String>()
    private var counts: Map<Category, Int> = emptyMap()
    private var countsAt = 0L
    private var countsMode: AccessMode? = null
    private var trashItems = -1
    private var cardsKey = ""
    private var bannerMode: AccessMode? = null
    private val sizeListener: (SpaceReader.Result) -> Unit = { r -> applySize(r) }
    private var topInset = 0
    /** Extra side padding that keeps the content a readable width on a tablet (see [WidthCap]); 0 on a phone. */
    private var capSide = 0

    private fun dp(v: Int) = ViewerUtils.dp(activity, v)

    private val searchButton = ViewerUi.iconButton(activity, R.drawable.ic_search, "Search") { host.openSearch() }
    private val moreButton = ViewerUi.iconButton(activity, R.drawable.ic_more, "More options") { showMenu() }
    private val topRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        setPadding(dp(8), 0, dp(8), 0)
        addView(searchButton); addView(moreButton)
    }
    private val title = TextView(activity).apply {
        text = "My Files"; textSize = 28f; setTextColor(p.foreground); typeface = com.filemanager.app.UvFont.light
        setPadding(dp(GUTTER + 8), dp(2), dp(GUTTER + 8), dp(12))
        isFocusable = true
        ViewCompatHeading.mark(this)
    }
    /** Row one: this device's own storage and, when one is inserted, the SD card or USB drive. Nothing else goes here. */
    private val topCards = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private val otherLabel = TextView(activity).apply {
        text = "Other storage and devices"; textSize = 13f; setTextColor(p.secondary); typeface = com.filemanager.app.UvFont.medium
        setPadding(dp(8), dp(SECTION), 0, dp(GAP - 2))
        ViewCompatHeading.mark(this)
    }
    private val otherCards = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val addStorage = LinearLayout(activity).apply {
        gravity = Gravity.CENTER
        background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
        isClickable = true; isFocusable = true
        contentDescription = "Add storage"
        setOnClickListener { host.addStorage() }
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_add, p.accent)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(20), dp(20)))
        addView(TextView(activity).apply { text = "Add storage"; textSize = 15f; setTextColor(p.accent); typeface = com.filemanager.app.UvFont.medium },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
    }
    private val storageBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(topCards, LinearLayout.LayoutParams(-1, -2))
        addView(otherLabel, LinearLayout.LayoutParams(-1, -2))
        addView(otherCards, LinearLayout.LayoutParams(-1, -2))
        addView(addStorage, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { topMargin = dp(GAP) })
    }
    private val accessBanner = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL)
        setPadding(dp(16), dp(12), dp(16), dp(8))
        visibility = View.GONE
    }
    private val categoryBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val trashCount = TextView(activity).apply { textSize = 13.5f; setTextColor(p.secondary) }
    private val trashRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
        setPadding(dp(16), 0, dp(12), 0)
        isClickable = true; isFocusable = true
        setOnClickListener { host.openTrash() }
        addView(TextView(activity).apply { text = "Recently deleted"; textSize = 15f; setTextColor(p.foreground) })
        addView(trashCount, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }
    private val analyzerRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
        setPadding(dp(16), 0, dp(12), 0)
        isClickable = true; isFocusable = true
        setOnClickListener { host.openAnalyzer() }
        addView(TextView(activity).apply { text = "Storage analyzer"; textSize = 15f; setTextColor(p.foreground) })
        addView(TextView(activity).apply { text = "What takes the space, clear caches"; textSize = 13.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }
    private val playlistsRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
        setPadding(dp(16), 0, dp(12), 0)
        isClickable = true; isFocusable = true
        setOnClickListener { host.openPlaylists() }
        addView(TextView(activity).apply { text = "Playlists"; textSize = 15f; setTextColor(p.foreground) })
        addView(TextView(activity).apply { text = "Music and videos, from a folder or files"; textSize = 13.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, R.drawable.ic_chevron_right, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }
    /** Holds the storage cards, the categories and Recently deleted: one column on a phone, two panes side by side on a wide window (see [arrange]). */
    private val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(20))
        addView(title)
        addView(body, LinearLayout.LayoutParams(-1, -2))
    }
    private var size = Size.COMPACT
    private val scroll = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; isFillViewport = true
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }
    val view: View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(p.background)
        addView(topRow, LinearLayout.LayoutParams(-1, dp(56)))
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private val countViews = HashMap<Category, TextView>()

    init {
        services.space.addListener(sizeListener)
        arrange()
        buildCategories()
        // Home follows the width it really has (a window, a split screen, a rotation, a navigation rail beside it): the layout class decides
        // the columns, and the content is a centred column of a sensible width. The search and menu buttons line up with that column.
        view.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width <= 0) return@addOnLayoutChangeListener
            val wanted = Size.forWidth((width / activity.resources.displayMetrics.density).toInt())
            if (wanted != size) { size = wanted; view.post { relayoutForSize() } }
            val side = WidthCap.side(width, dp(wanted.maxDp))
            if (side != capSide) { capSide = side; content.setPadding(side, 0, side, dp(20)); applyTopPadding() }
        }
    }

    /** Puts the four blocks of Home where the current window class wants them. */
    private fun arrange() {
        for (v in listOf<View>(storageBox, accessBanner, categoryBox, playlistsRow, analyzerRow, trashRow)) (v.parent as? ViewGroup)?.removeView(v)
        body.removeAllViews()
        val g = dp(GUTTER)
        if (size == Size.EXPANDED) {
            // Wide window: the storages on the left, the categories on the right, both visible without scrolling on a tablet in landscape.
            body.orientation = LinearLayout.HORIZONTAL
            val left = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val right = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            left.addView(storageBox, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g, 0, g / 2, 0) })
            right.addView(accessBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g / 2, 0, g, dp(GAP)) })
            right.addView(categoryBox, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g / 2, 0, g, 0) })
            right.addView(playlistsRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g / 2, dp(GAP), g, 0) })
            right.addView(analyzerRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g / 2, dp(GAP), g, 0) })
            right.addView(trashRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g / 2, dp(GAP), g, 0) })
            body.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(right, LinearLayout.LayoutParams(0, -2, 1f))
        } else {
            body.orientation = LinearLayout.VERTICAL
            body.addView(storageBox, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g, 0, g, 0) })
            body.addView(accessBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g, dp(GAP + 4), g, 0) })
            body.addView(categoryBox, LinearLayout.LayoutParams(-1, -2).apply { setMargins(g, dp(SECTION), g, 0) })
            body.addView(playlistsRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g, dp(GAP), g, 0) })
            body.addView(analyzerRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g, dp(GAP), g, 0) })
            body.addView(trashRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(g, dp(GAP), g, 0) })
        }
    }

    private fun relayoutForSize() {
        if (activity.isFinishing) return
        arrange()
        buildCategories()
        cardsKey = ""
        renderCards()
        renderCategoryCounts(AccessProbe.mode(activity), counts)
    }

    private fun applyTopPadding() { topRow.setPadding(dp(8) + capSide, topInset, dp(8) + capSide, 0) }

    fun setInsets(top: Int) {
        topInset = top
        applyTopPadding()
        topRow.layoutParams = (topRow.layoutParams as LinearLayout.LayoutParams).apply { height = dp(56) + top }
    }

    fun onDestroy() { generation++; services.space.removeListener(sizeListener); io.shutdownNow() }

    // ---- Menu --------------------------------------------------------------------------------------------

    private fun showMenu() {
        ViewerUi.showMenu(activity, moreButton, listOf(
            MenuAction("refresh", "Refresh", R.drawable.ic_reload, MenuGroup.FILE) { refresh() },
            MenuAction("settings", "Settings", R.drawable.ic_settings, MenuGroup.APPEARANCE) { host.openSettings() }
        ))
    }

    // ---- Content -----------------------------------------------------------------------------------------

    /**
     * Brings Home up to date without ever leaving it blank or making it wait. The last known sizes and counts are drawn straight away; then
     * the storages and their sizes are read (all at once, each drawn as soon as it answers, none waited for longer than a few seconds) and
     * the categories counted, but only when something could have changed: the counts are reused until the media index reports a change.
     * Several calls in a row (resume, a device answering, a sync finishing) cost one read, not one each. [force] reads everything again.
     */
    fun refresh(force: Boolean = false) {
        val token = ++generation
        val mode = AccessProbe.mode(activity)
        if (bannerMode != mode) { bannerMode = mode; renderBanner(mode) }
        for ((id, info) in services.space.snapshot()) if (id !in sizes) sizes[id] = info
        renderCards()
        renderCategoryCounts(mode, counts)
        if (trashItems >= 0) trashCount.text = "· " + PathUtil.itemCount(trashItems)

        io.execute {
            // The list of storages (an SD card may have been inserted) is read here, off the main thread.
            if (services.refreshLocations(force)) services.main.post { if (token == generation && !activity.isFinishing) renderCards() }
            services.space.refresh(services.volumes, force) { r -> applySize(r) }
        }

        val countsStale = force || countsMode != mode || counts.isEmpty() || services.mediaChangedAt > countsAt || System.currentTimeMillis() - countsAt > COUNTS_MAX_AGE_MS
        if (!countsStale) return
        io.execute {
            val started = System.currentTimeMillis()
            val fresh = HashMap<Category, Int>()
            for (c in com.filemanager.app.storage.HomeCategories.ALL) {
                if (token != generation) return@execute
                fresh[c] = runCatching { countOf(c, mode) }.getOrDefault(-1)
                // Each tile fills in as its own count arrives.
                val partial = HashMap(fresh)
                services.main.post { if (token == generation && !activity.isFinishing) renderCategoryCounts(mode, partial) }
            }
            val trash = runCatching { services.allTrash().sumOf { (_, store) -> runCatching { store.count() }.getOrDefault(0) } }.getOrDefault(0)
            services.main.post {
                if (token != generation || activity.isFinishing) return@post
                counts = fresh; countsAt = started; countsMode = mode; trashItems = trash
                renderCategoryCounts(mode, fresh)
                trashCount.text = "· " + PathUtil.itemCount(trash)
            }
        }
    }

    /** A storage's size is a fact whenever it arrives, so it is applied even when a newer refresh has started in the meantime (or the read finished late). */
    private fun applySize(r: SpaceReader.Result) {
        services.main.post {
            if (activity.isFinishing) return@post
            sizes[r.id] = r.info; sizeAsked += r.id
            renderCards()
        }
    }

    /** Draws the cards again from what is known (a device answered, Drive reported its size) without reading anything. */
    fun rerenderCards() { renderCards() }

    private fun countOf(c: Category, mode: AccessMode): Int {
        if (c == Category.DOWNLOADS) {
            if (mode != AccessMode.FULL) return -1
            val phone = services.volumes.firstOrNull { it.primary } ?: return -1
            val files = File(phone.dir, "Download").list() ?: return 0
            return if (services.settings.showHidden) files.size else files.count { !it.startsWith(".") }
        }
        return services.categories.count(c)
    }

    private fun renderBanner(mode: AccessMode) {
        accessBanner.removeAllViews()
        if (mode == AccessMode.FULL) { accessBanner.visibility = View.GONE; return }
        accessBanner.visibility = View.VISIBLE
        accessBanner.addView(TextView(activity).apply {
            text = if (mode == AccessMode.NONE) "Allow access to your files" else "Showing photos, videos and audio only"
            textSize = 16f; setTextColor(p.foreground); typeface = com.filemanager.app.UvFont.medium
        })
        accessBanner.addView(TextView(activity).apply {
            text = "Allow all files access to see documents, downloads and other folders."
            textSize = 13.5f; setTextColor(p.secondary); setPadding(0, dp(4), 0, dp(2))
        })
        accessBanner.addView(ViewerUi.textButton(activity, "Allow") { host.requestAccess() }, LinearLayout.LayoutParams(-2, dp(44)).apply { gravity = Gravity.END })
    }

    private fun renderCards() {
        fun volumeModel(v: VolumeInfo): HomeCardModel {
            val info = sizes[v.id]
            val label = if (v.primary) "Internal storage" else v.label
            val icon = if (v.primary) R.drawable.ic_phone else R.drawable.ic_sd_card
            return if (info != null && info.total > 0) HomeCardModel(
                id = v.id, label = label, iconRes = icon,
                primary = PathUtil.formatCapacity(info.used), secondary = "| " + PathUtil.formatCapacity(info.total), fraction = info.usedFraction,
                onClick = { host.openLocation(v.id) }, onLongClick = { PinActions.storageOptions(activity, v.id, label, { host.openLocation(v.id) }) }
            ) else {
                val asked = v.id in sizeAsked
                HomeCardModel(
                    id = v.id, label = label, iconRes = icon,
                    primary = if (asked) "—" else "…", status = if (asked) "Size unavailable" else null,
                    onClick = { host.openLocation(v.id) }, onLongClick = { PinActions.storageOptions(activity, v.id, label, { host.openLocation(v.id) }) }
                )
            }
        }

        val phone = services.volumes.firstOrNull { it.primary }
        val removable = services.volumes.filter { !it.primary }

        // Row one: the phone and, when one is inserted, the SD card or USB drive. Two cards share the row equally; a phone with no SD card
        // has the row to itself, so the screen never has a hole in it.
        val (first, second) = HomeStorageLayout.topRow(phone, removable)
        val top = listOfNotNull(first, second).map { volumeModel(it) }
        // Everything else sits below, one card to a row and each as wide as the screen: further USB drives, Common Storage, Google
        // accounts, paired devices. They read as a list instead of a second grid squeezed beside each other.
        val others = HomeStorageLayout.below(removable).map { volumeModel(it) } + extraCards()

        // The views are only rebuilt when something on a card changed: Home is refreshed often, and rebuilding identical cards each time costs
        // frames and makes a press in progress vanish.
        val columns = size.storageColumns
        val key = size.name + (top + others).joinToString("\n", prefix = "\n") { listOf(it.id, it.label, it.primary, it.secondary, it.fraction, it.status).joinToString("\u001f") }
        if (key == cardsKey) return
        cardsKey = key

        topCards.removeAllViews()
        top.forEachIndexed { i, m ->
            topCards.addView(card(m), LinearLayout.LayoutParams(0, dp(CARD_HEIGHT), 1f).apply { if (i > 0) marginStart = dp(GAP) })
        }
        otherLabel.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        otherCards.removeAllViews()
        HomeStorageLayout.rows(others, columns).forEachIndexed { row, group ->
            val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            // Cards of one row are as tall as the tallest of them, so the row has an even edge.
            group.forEachIndexed { i, m -> line.addView(wideCard(m), LinearLayout.LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = dp(GAP) }) }
            repeat(columns - group.size) { line.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(GAP) }) }
            otherCards.addView(line, LinearLayout.LayoutParams(-1, -2).apply { if (row > 0) topMargin = dp(GAP) })
        }
        (addStorage.layoutParams as LinearLayout.LayoutParams).topMargin = dp(GAP)
    }

    /** The surface every storage card shares: the flat panel, the ripple, the tap and long-press, and what TalkBack reads. */
    private fun cardSurface(m: HomeCardModel, padStart: Int, padTop: Int, padEnd: Int, padBottom: Int) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
        setPadding(dp(padStart), dp(padTop), dp(padEnd), dp(padBottom))
        isClickable = true; isFocusable = true
        setOnClickListener { m.onClick() }
        m.onLongClick?.let { l -> setOnLongClickListener { l(); true } }
        contentDescription = listOfNotNull(m.label, m.primary, m.secondary?.removePrefix("| ")?.let { "of $it" }, m.status).joinToString(", ")
    }

    /** A round-cornered tile that holds a storage's symbol: tinted with the accent, the same on every card. */
    private fun iconTile(@DrawableRes res: Int): View = FrameLayout(activity).apply {
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(p.accent, 34)) }
        addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, res, p.accent)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
    }

    /**
     * A storage on a row of its own (everything below the first row): its symbol, its name (the address of a Google account, the name of a
     * device) with one small line under it, the amount on the right and the capacity bar under all of it. The name gets whatever room is
     * left, so a long address is shortened with "..." instead of pushing the numbers off the card.
     */
    private fun wideCard(m: HomeCardModel): View {
        val box = cardSurface(m, 14, 12, 14, 12).apply { minimumHeight = dp(WIDE_CARD_MIN_HEIGHT) }
        val caption = listOfNotNull(m.status, m.secondary?.removePrefix("| ")?.let { "$it total" }).joinToString("  ·  ")
        box.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(iconTile(m.iconRes), LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply {
                    text = m.label; textSize = 15f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = com.filemanager.app.UvFont.medium
                })
                if (caption.isNotEmpty()) addView(TextView(activity).apply {
                    text = caption; textSize = 12.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(10) })
            addView(TextView(activity).apply {
                text = m.primary; textSize = 15f; setTextColor(p.foreground); maxLines = 1
                typeface = com.filemanager.app.UvFont.light
            }, LinearLayout.LayoutParams(-2, -2))
        })
        if (m.fraction != null) box.addView(UsageBar(activity).apply { fraction = m.fraction }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(10) })
        return box
    }

    private fun card(m: HomeCardModel): View {
        val box = cardSurface(m, 14, 12, 14, 14)
        box.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = m.label; textSize = 13.5f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, m.iconRes, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(16), dp(16)))
        })
        box.addView(View(activity), LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(TextView(activity).apply {
            // One text with a big first part and a small grey second part. It shrinks to fit the card instead of being cut off, so the
            // same card works 150 dp wide on a phone and 340 dp wide on a tablet.
            val text = SpannableStringBuilder(m.primary)
            if (!m.secondary.isNullOrEmpty()) {
                val start = text.length
                text.append("  ").append(m.secondary)
                text.setSpan(RelativeSizeSpan(0.55f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(ForegroundColorSpan(p.tertiary), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            this.text = text; setTextColor(p.foreground); maxLines = 1; typeface = com.filemanager.app.UvFont.light
            gravity = Gravity.CENTER_VERTICAL
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 12, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(-1, dp(30)))
        if (m.fraction != null) {
            box.addView(UsageBar(activity).apply { fraction = m.fraction }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(8) })
        } else {
            box.addView(TextView(activity).apply {
                text = m.status.orEmpty(); textSize = 12f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0); minHeight = dp(12)
            })
        }
        return box
    }

    // ---- Categories --------------------------------------------------------------------------------------

    private fun buildCategories() {
        categoryBox.removeAllViews()
        countViews.clear()
        val all = com.filemanager.app.storage.HomeCategories.ALL
        val columns = size.categoryColumns
        all.chunked(columns).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEachIndexed { i, c ->
                row.addView(tile(c), LinearLayout.LayoutParams(0, dp(TILE_HEIGHT), 1f).apply { if (i > 0) marginStart = dp(GAP) })
            }
            // Pad the last row so the tiles keep the width of the others.
            repeat(columns - rowItems.size) { row.addView(View(activity), LinearLayout.LayoutParams(0, dp(TILE_HEIGHT), 1f).apply { marginStart = dp(GAP) }) }
            categoryBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (rowIndex > 0) topMargin = dp(GAP) })
        }
    }

    private fun tile(c: Category): View {
        val count = TextView(activity).apply {
            textSize = 11f; setTextColor(p.secondary); maxLines = 1; text = " "; gravity = Gravity.CENTER
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        countViews[c] = count
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = ViewerUi.ripple(activity, ViewerUi.glass(activity, RADIUS, ViewerUi.Glass.PANEL), RADIUS)
            setPadding(dp(4), dp(10), dp(4), dp(8))
            isClickable = true; isFocusable = true
            setOnClickListener { host.openCategory(c) }
            addView(CategoryStyle.tile(activity, c, 34, 19))
            addView(TextView(activity).apply {
                text = c.label; setTextColor(p.foreground); maxLines = 1; gravity = Gravity.CENTER
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 11, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(-1, dp(20)).apply { topMargin = dp(8) })
            addView(count, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun renderCategoryCounts(mode: AccessMode, counts: Map<Category, Int>) {
        val needsAll = setOf(Category.DOCUMENTS, Category.DOWNLOADS, Category.ARCHIVES, Category.APK, Category.OTHER)
        for ((c, tv) in countViews) {
            val n = counts[c]
            val blocked = mode == AccessMode.NONE || (mode == AccessMode.LIMITED_MEDIA && c in needsAll)
            tv.text = when {
                counts.isEmpty() -> " "
                blocked -> "Needs access"
                n == null || n < 0 -> " "
                else -> PathUtil.itemCount(n)
            }
            (tv.parent as View).contentDescription = c.label + if (tv.text.isBlank()) "" else ", " + tv.text
        }
    }
}

/** One grid for the whole screen: the same outer margin on both sides, the same gap between neighbours, the same corner radius on every card. */
private const val GUTTER = 16
private const val GAP = 8
private const val SECTION = 16
private const val RADIUS = 16
private const val CARD_HEIGHT = 100
/** A card that has its own row (other storage and devices): as tall as its content, never shorter than this. */
private const val WIDE_CARD_MIN_HEIGHT = 68
private const val TILE_HEIGHT = 84
private const val ROW_HEIGHT = 48
/**
 * What kind of window Home is in, decided by its real width in dp: a phone (one column), a tablet in portrait or a phone in landscape
 * (a wider column, storages two to a row, the categories in one row), and a wide window (two panes side by side).
 */
private enum class Size(val maxDp: Int, val categoryColumns: Int, val storageColumns: Int) {
    COMPACT(10_000, 3, 1), MEDIUM(820, 6, 2), EXPANDED(1180, 3, 1);
    companion object {
        fun forWidth(dp: Int): Size = when { dp >= 860 -> EXPANDED; dp >= 600 -> MEDIUM; else -> COMPACT }
    }
}
/** Category counts are read again after this long even if the media index reported nothing (files in folders it does not watch). */
private const val COUNTS_MAX_AGE_MS = 120_000L

/** Where each storage goes on Home. The first row never holds more than the device's own storage and one SD card / USB drive. */
internal object HomeStorageLayout {
    /** The two places of the first row: this device, then the first removable volume (null when none is inserted). */
    fun <T : Any> topRow(device: T?, removable: List<T>): Pair<T?, T?> = device to removable.firstOrNull()

    /** Removable volumes beyond the first one; they join the other storage below. */
    fun <T : Any> below(removable: List<T>): List<T> = removable.drop(1)

    /** The cards below the first row: one to a row on a phone, [columns] to a row on a wider window. */
    fun <T : Any> rows(cards: List<T>, columns: Int = 1): List<List<T>> = cards.chunked(columns.coerceAtLeast(1))
}

/** Marks a view as a heading for TalkBack without an extra dependency on every call site. */
private object ViewCompatHeading {
    fun mark(v: View) { androidx.core.view.ViewCompat.setAccessibilityHeading(v, true) }
}
