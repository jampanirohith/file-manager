package com.filemanager.app.fm

import android.app.Activity
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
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
        text = "My Files"; textSize = 28f; setTextColor(p.foreground); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        setPadding(dp(GUTTER + 8), dp(2), dp(GUTTER + 8), dp(12))
        isFocusable = true
        ViewCompatHeading.mark(this)
    }
    /** Row one: this device's own storage and, when one is inserted, the SD card or USB drive. Nothing else goes here. */
    private val topCards = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private val otherLabel = TextView(activity).apply {
        text = "Other storage and devices"; textSize = 13f; setTextColor(p.secondary); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
        addView(TextView(activity).apply { text = "Add storage"; textSize = 15f; setTextColor(p.accent); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) },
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
    private val categoryBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(GUTTER), 0, dp(GUTTER), 0) }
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
    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(20))
        addView(title)
        addView(storageBox, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(GUTTER), 0, dp(GUTTER), 0) })
        addView(accessBanner, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(GUTTER), dp(GAP + 4), dp(GUTTER), 0) })
        addView(categoryBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(SECTION) })
        addView(trashRow, LinearLayout.LayoutParams(-1, dp(ROW_HEIGHT)).apply { setMargins(dp(GUTTER), dp(GAP), dp(GUTTER), 0) })
    }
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
        buildCategories()
        WidthCap.install(view, content, HOME_MAX_DP)
        // The search and menu buttons line up with the centred content, not with the edge of a wide screen.
        view.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val side = WidthCap.side(right - left, dp(HOME_MAX_DP))
            if (side != capSide) { capSide = side; applyTopPadding() }
        }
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
            textSize = 16f; setTextColor(p.foreground); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        accessBanner.addView(TextView(activity).apply {
            text = "Documents, downloads and other folders need access to all files. You decide, and you can change it any time in Settings."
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
                onClick = { host.openLocation(v.id) }
            ) else {
                val asked = v.id in sizeAsked
                HomeCardModel(
                    id = v.id, label = label, iconRes = icon,
                    primary = if (asked) "—" else "…", status = if (asked) "Size unavailable" else null,
                    onClick = { host.openLocation(v.id) }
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
        val key = (top + others).joinToString("\n") { listOf(it.id, it.label, it.primary, it.secondary, it.fraction, it.status).joinToString("\u001f") }
        if (key == cardsKey) return
        cardsKey = key

        topCards.removeAllViews()
        top.forEachIndexed { i, m ->
            topCards.addView(card(m), LinearLayout.LayoutParams(0, dp(CARD_HEIGHT), 1f).apply { if (i > 0) marginStart = dp(GAP) })
        }
        otherLabel.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        otherCards.removeAllViews()
        HomeStorageLayout.rows(others).forEachIndexed { row, group ->
            group.forEach { m -> otherCards.addView(wideCard(m), LinearLayout.LayoutParams(-1, -2).apply { if (row > 0) topMargin = dp(GAP) }) }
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

    /**
     * A card that has a row to itself: icon and name on the left, the numbers on the right, the bar (or the state in words) underneath.
     * Used for everything below the first row, so a long device name never has to share its row with a second card.
     */
    private fun wideCard(m: HomeCardModel): View {
        val box = cardSurface(m, 16, 12, 16, 14).apply { minimumHeight = dp(WIDE_CARD_MIN_HEIGHT) }
        box.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(activity).apply { setImageDrawable(ViewerUi.icon(activity, m.iconRes, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(activity).apply {
                text = m.label; textSize = 14.5f; setTextColor(p.foreground); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(12) })
            addView(TextView(activity).apply {
                val text = SpannableStringBuilder(m.primary)
                if (!m.secondary.isNullOrEmpty()) {
                    val start = text.length
                    text.append("  ").append(m.secondary)
                    text.setSpan(RelativeSizeSpan(0.8f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    text.setSpan(ForegroundColorSpan(p.tertiary), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                this.text = text; textSize = 15f; setTextColor(p.secondary); maxLines = 1
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            }, LinearLayout.LayoutParams(-2, -2))
        })
        if (m.fraction != null) {
            box.addView(UsageBar(activity).apply { fraction = m.fraction }, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(12) })
        } else if (!m.status.isNullOrEmpty()) {
            box.addView(TextView(activity).apply {
                text = m.status; textSize = 12f; setTextColor(p.secondary); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(32), dp(6), 0, 0)
            })
        }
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
            this.text = text; setTextColor(p.foreground); maxLines = 1; typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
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
        val all = com.filemanager.app.storage.HomeCategories.ALL
        all.chunked(COLUMNS).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEachIndexed { i, c ->
                row.addView(tile(c), LinearLayout.LayoutParams(0, dp(TILE_HEIGHT), 1f).apply { if (i > 0) marginStart = dp(GAP) })
            }
            // Pad the last row so the tiles keep the width of the others.
            repeat(COLUMNS - rowItems.size) { row.addView(View(activity), LinearLayout.LayoutParams(0, dp(TILE_HEIGHT), 1f).apply { marginStart = dp(GAP) }) }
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
/** The six categories sit in two full rows of three, so the grid has no hole and every label has room on a narrow phone. */
private const val COLUMNS = 3
/** Home is a centred column this wide on a tablet. */
private const val HOME_MAX_DP = 600
/** Category counts are read again after this long even if the media index reported nothing (files in folders it does not watch). */
private const val COUNTS_MAX_AGE_MS = 120_000L

/** Where each storage goes on Home. The first row never holds more than the device's own storage and one SD card / USB drive. */
internal object HomeStorageLayout {
    /** The two places of the first row: this device, then the first removable volume (null when none is inserted). */
    fun <T : Any> topRow(device: T?, removable: List<T>): Pair<T?, T?> = device to removable.firstOrNull()

    /** Removable volumes beyond the first one; they join the other storage below. */
    fun <T : Any> below(removable: List<T>): List<T> = removable.drop(1)

    /** The cards below the first row, one to a row, each as wide as the screen. */
    fun <T : Any> rows(cards: List<T>): List<List<T>> = cards.map { listOf(it) }
}

/** Marks a view as a heading for TalkBack without an extra dependency on every call site. */
private object ViewCompatHeading {
    fun mark(v: View) { androidx.core.view.ViewCompat.setAccessibilityHeading(v, true) }
}
