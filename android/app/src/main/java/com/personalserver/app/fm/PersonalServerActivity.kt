package com.personalserver.app.fm

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.personalserver.app.ApkInstaller
import com.personalserver.app.R
import com.personalserver.app.hub.HostService
import com.personalserver.app.UvPalette
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerOpenCoordinator
import com.personalserver.app.ViewerUtils
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.storage.Category
import java.util.concurrent.Executors

/**
 * The launcher screen: two destinations, Home and Browse, under one bottom bar. Home shows where files are (storage cards,
 * categories, recently deleted); Browse is the folder view. Open-with and Share still go through [com.personalserver.app.MainActivity],
 * which is unchanged, so this screen never sits in the way of a file another app sends here.
 *
 * Insets are handled once, here, at the root, and handed to the two screens as plain numbers: a child that consumes insets stops
 * its siblings from receiving them on Android 9 and 10.
 */
class PersonalServerActivity : AppCompatActivity() {

    private enum class Tab { HOME, BROWSE }

    private lateinit var services: AppServices
    private lateinit var home: HomeScreen
    private lateinit var browse: BrowseScreen
    private lateinit var nav: LinearLayout
    private lateinit var body: FrameLayout
    private lateinit var homeItem: NavItem
    private lateinit var browseItem: NavItem
    /** The same two destinations as a vertical rail on the left of a wide window (a tablet, a phone on its side), where a full-width bottom bar looks stretched. */
    private lateinit var rail: LinearLayout
    private lateinit var railHome: NavItem
    private lateinit var railBrowse: NavItem
    private lateinit var rootView: View
    private var tab = Tab.HOME
    private var navWanted = true
    private var imeVisible = false
    private var lastMode: AccessMode? = null
    private var barInset = 0

    private val runtimePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onAccessMaybeChanged() }

    private lateinit var extra: ExtraCards
    /** Unlocking, setting up and recovering the private vault (created here because it registers for a result before the screen starts). */
    private val vaultGate = VaultGate(this)
    private var afterNetwork: (() -> Unit)? = null
    private val networkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        services.applyVisibility()
        val next = afterNetwork; afterNetwork = null
        if (granted) next?.invoke()
        extra.refresh(true)
    }

    /** Runs [block] once the local-network permission (Android 17 and newer) is granted, asking first with an explanation. */
    private fun withNetwork(block: () -> Unit) {
        LocalNetwork.ensure(this, { afterNetwork = block; networkPermission.launch(LocalNetwork.PERMISSION) }, block)
    }

    /**
     * Opens a storage from a Home card. Browse is shown only when the storage was really opened: if it is not there (a card that was drawn
     * a moment before the storage went away) Browse used to appear with whatever it showed last, which looked like "another storage opened".
     */
    private fun go(storageId: String) {
        if (storageId == com.personalserver.app.vault.VaultProvider.ID && !services.vault.isUnlocked) { vaultGate.open { go(storageId) }; return }
        if (services.registry.get(storageId) == null) { Toast.makeText(this, "That storage isn't available right now", Toast.LENGTH_SHORT).show(); return }
        showBrowse()               // first: Browse hides or shows its bottom bar for the place that is opened next
        browse.openFolder(storageId)
    }

    private val extraActions = object : ExtraCards.Actions {
        override fun addDevice() = withNetwork { startActivity(Intent(this@PersonalServerActivity, PairActivity::class.java)) }
        override fun addDrive() { startActivity(Intent(this@PersonalServerActivity, DriveSignInActivity::class.java)) }
        override fun openLocation(storageId: String) { if (storageId.startsWith("dev:")) withNetwork { go(storageId) } else go(storageId) }
        override fun lockVault() {
            services.vault.lock(); vaultGate.applySecureFlag(); if (tab == Tab.HOME) home.rerenderCards()
            Toast.makeText(this@PersonalServerActivity, "Private vault locked", Toast.LENGTH_SHORT).show()
        }
        override fun setupCommon() {
            FmDialogs.confirm(
                this@PersonalServerActivity, "Set up Common Storage",
                "One folder kept in sync on your own phones and available offline on each.",
                "Turn on"
            ) { CommonSetup.turnOn(this@PersonalServerActivity, services) { home.refresh() } }
        }
        override fun syncNow() = withNetwork {
            Toast.makeText(this@PersonalServerActivity, "Syncing…", Toast.LENGTH_SHORT).show()
            extra.setSyncing(true); home.refresh()
            services.inBackground {
                val summary = services.ensureHub().syncNow()
                services.main.post {
                    extra.setSyncing(false)
                    if (!isFinishing) { Toast.makeText(this@PersonalServerActivity, SyncText.of(summary), Toast.LENGTH_LONG).show(); home.refresh() }
                }
            }
        }
    }

    private class NavItem(val root: LinearLayout, val icon: ImageView, val label: TextView, val pill: View)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A pinned file of this phone (an icon made before pins had their own entry, or the Quick access widget) is handed to the small step that
        // opens it, before any screen is built: the person never sees Personal Server come up first.
        if (savedInstanceState == null && PinOpen.handOver(this, intent)) { finish(); return }
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        val p = UvPalette.from(this)

        // The bottom bar exists before either screen: BrowseScreen's constructor already asks for it to be shown or hidden
        // (building it afterwards crashed on launch with "lateinit property nav has not been initialized").
        homeItem = navItem("Home", R.drawable.ic_home) { showHome() }
        // Browse opens the list of every storage; a storage, a folder or a category is one step inside it and has no bottom bar.
        browseItem = navItem("Browse", R.drawable.ic_folder) { showBrowse(); browse.openStorages() }
        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.uv_nav_bar))
            addView(homeItem.root, LinearLayout.LayoutParams(0, ViewerUtils.dp(this@PersonalServerActivity, 64), 1f))
            addView(browseItem.root, LinearLayout.LayoutParams(0, ViewerUtils.dp(this@PersonalServerActivity, 64), 1f))
        }

        home = HomeScreen(this, services, object : HomeScreen.Host {
            override fun openCategory(c: Category) { showBrowse(); browse.openCategory(c) }
            override fun openLocation(storageId: String) { go(storageId) }
            override fun openSearch() { showBrowse(); browse.openStorages(); browse.startSearch() }
            override fun openSettings() { startActivity(Intent(this@PersonalServerActivity, SettingsActivity::class.java)) }
            override fun openTrash() { startActivity(Intent(this@PersonalServerActivity, TrashActivity::class.java)) }
            override fun openAnalyzer() { startActivity(Intent(this@PersonalServerActivity, com.personalserver.app.analyzer.StorageAnalyzerActivity::class.java)) }
            override fun requestAccess() { this@PersonalServerActivity.requestAccess() }
            override fun addStorage() { AddStorageDialog.show(this@PersonalServerActivity, services, extraActions) }
        })
        extra = ExtraCards(this, services, extraActions) { if (tab == Tab.HOME) home.rerenderCards() }
        home.extraCards = { extra.cards() }
        browse = BrowseScreen(this, services, object : BrowseScreen.Host {
            override fun showHome() { this@PersonalServerActivity.showHome() }
            override fun setNavVisible(visible: Boolean) { if (tab == Tab.BROWSE) { navWanted = visible; applyNav() } }
            override fun requestAccess() { this@PersonalServerActivity.requestAccess() }
            override fun openSettings() { startActivity(Intent(this@PersonalServerActivity, SettingsActivity::class.java)) }
            override fun addStorage() { AddStorageDialog.show(this@PersonalServerActivity, services, extraActions) }
            override fun unlockVault(then: () -> Unit) { vaultGate.open(then) }
            override fun vaultLeft() { lockVaultUnlessBusy() }
        })

        browse.extraSelectionActions = { items, chainIds -> SelectionActions.build(this, services, items, { browse.clearSelection() }, chainIds, vaultGate) }

        body = FrameLayout(this).apply {
            addView(home.view, FrameLayout.LayoutParams(-1, -1))
            addView(browse.view, FrameLayout.LayoutParams(-1, -1))
        }
        railHome = navItem("Home", R.drawable.ic_home) { showHome() }
        railBrowse = navItem("Browse", R.drawable.ic_folder) { showBrowse(); browse.openStorages() }
        rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(getColor(R.color.uv_nav_bar))
            visibility = View.GONE
            addView(railHome.root, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this@PersonalServerActivity, 72)))
            addView(railBrowse.root, LinearLayout.LayoutParams(-1, ViewerUtils.dp(this@PersonalServerActivity, 72)))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(nav, LinearLayout.LayoutParams(-1, -2))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(p.background)
            addView(rail, LinearLayout.LayoutParams(ViewerUtils.dp(this@PersonalServerActivity, 88), -1))
            addView(column, LinearLayout.LayoutParams(0, -1, 1f))
        }
        rootView = root
        setContentView(root)
        installInsets(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (tab == Tab.BROWSE) { if (!browse.handleBack()) showHome() } else finish()
            }
        })

        if (savedInstanceState != null) restore(savedInstanceState) else { selectTab(Tab.HOME) }
        // Started from a home screen icon or the Quick access widget: go straight to that file, folder or storage.
        if (savedInstanceState == null && PinActions.isPinIntent(intent)) root.post { openPinFrom(intent) }
        if (savedInstanceState == null && intent.action == ACTION_SAVE_SHARED) root.post { openSharedFrom(intent) }

        // Tidy up on a worker, never on the launch path: expired recycle-bin items and old temporary copies.
        if (savedInstanceState == null) Executors.newSingleThreadExecutor(SafeThreads.factory("uv-fm-cleanup")).execute {
            services.allTrash().forEach { (_, store) -> runCatching { store.purgeExpired() } }
            runCatching { OpenCache.cleanup(applicationContext) }
            runCatching { com.personalserver.app.ShareStaging.cleanup(java.io.File(cacheDir, com.personalserver.app.ShareStaging.DIR)) }
        }
        // First launch without any access: explain what the permission is for and let the user decide (never just a system prompt).
        if (savedInstanceState == null && !services.settings.accessExplained && AccessProbe.mode(this) != AccessMode.FULL) {
            services.settings.accessExplained = true
            root.post { requestAccess() }
        }
    }

    // ---- Pins: home screen icons and the Quick access widget ---------------------------------------------------

    /** The activity is already open and an icon or the widget was tapped: show that place without starting a second copy. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (PinOpen.handOver(this, intent)) return
        if (PinActions.isPinIntent(intent)) openPinFrom(intent)
        if (intent.action == ACTION_SAVE_SHARED) openSharedFrom(intent)
    }

    /** "Save to Personal Server": Browse opens in its choose-a-place mode with the shared files waiting to be put somewhere. */
    private fun openSharedFrom(intent: Intent) {
        val name = intent.getStringExtra(EXTRA_BATCH)
        intent.action = Intent.ACTION_MAIN       // handled once: turning the screen must not offer the same files again
        val batch = com.personalserver.app.ShareStaging.resolve(java.io.File(cacheDir, com.personalserver.app.ShareStaging.DIR), name)
        if (batch == null) { Toast.makeText(this, "Those files are no longer available. Share them again.", Toast.LENGTH_LONG).show(); return }
        showBrowse()
        browse.receiveShared(batch)
    }

    private fun openPinFrom(intent: Intent) {
        val pin = PinActions.verified(this, intent)
        // Handled once: turning the screen or coming back from the recent apps must not jump there again.
        intent.action = Intent.ACTION_MAIN
        if (pin == null) {
            Toast.makeText(this, "This shortcut is out of date. Remove it and add it again.", Toast.LENGTH_LONG).show()
            return
        }
        // After a cold start the list of storages (and of paired devices) may not be read yet, so look on a worker first.
        services.inBackground {
            services.refreshLocations()
            if (!pin.storageId.startsWith("vol:") && pin.storageId != VolumeCatalog.PHONE_ID) runCatching { services.ensureHub() }
            val provider = services.registry.get(pin.storageId)
            val local = provider?.localFile(pin.itemId)
            val remoteFile = pin.kind == PinKind.FILE && provider != null && local == null &&
                (provider.kind == com.personalserver.app.storage.LocationKind.DRIVE || provider.kind == com.personalserver.app.storage.LocationKind.DEVICE)
            // A file kept offline opens from this phone with no connection at all; otherwise its details are asked from Drive or the other phone.
            val offlineCopy = if (remoteFile) services.offline.fileFor(pin.storageId, pin.itemId) else null
            var remoteItem: com.personalserver.app.storage.StorageItem? = null
            var remoteProblem: String? = null
            if (remoteFile && offlineCopy == null) {
                try { remoteItem = provider!!.getItem(pin.itemId) }
                catch (e: com.personalserver.app.storage.StorageException) {
                    remoteProblem = if (e.kind == com.personalserver.app.storage.StorageException.Kind.OFFLINE) "Connect to ${provider!!.label} to open \"${pin.name}\"" else (e.message ?: "Couldn't open \"${pin.name}\"")
                }
            }
            val gone = when {
                provider == null -> true
                remoteFile -> offlineCopy == null && remoteItem == null && remoteProblem == null
                pin.kind == PinKind.FILE -> local == null || !local.isFile
                pin.kind == PinKind.FOLDER && provider.kind.let { it == com.personalserver.app.storage.LocationKind.PHONE || it == com.personalserver.app.storage.LocationKind.REMOVABLE } ->
                    !java.io.File(pin.itemId).isDirectory
                else -> false
            }
            val fetched = remoteItem
            val problem = remoteProblem
            services.main.post {
                if (isFinishing || isDestroyed) return@post
                when {
                    gone && provider == null -> Toast.makeText(this, "${pin.name.ifBlank { "That storage" }} isn't available right now", Toast.LENGTH_LONG).show()
                    problem != null -> Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                    gone -> Toast.makeText(this, "\"${pin.name}\" isn't there any more", Toast.LENGTH_LONG).show()
                    offlineCopy != null -> ViewerOpenCoordinator.openLocal(this, listOf(offlineCopy), 0, { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }, services.settings.openWithSystemChoice)
                    fetched != null -> {
                        val open = { showBrowse(); browse.openPinned(fetched); Unit }
                        if (pin.storageId.startsWith("dev:")) withNetwork(open) else open()
                    }
                    pin.kind == PinKind.STORAGE -> extraActions.openLocation(pin.storageId)
                    pin.kind == PinKind.FOLDER -> {
                        val open = { showBrowse(); browse.openFolder(pin.storageId, pin.itemId); Unit }
                        if (pin.storageId.startsWith("dev:")) withNetwork(open) else open()
                    }
                    else -> ViewerOpenCoordinator.openLocal(this, listOf(local!!), 0, { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }, services.settings.openWithSystemChoice)
                }
            }
        }
    }

    // ---- Insets ----------------------------------------------------------------------------------------

    private fun installInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            imeVisible = ime.bottom > bars.bottom
            barInset = bars.bottom
            val wide = isWide()
            // With the rail the content has no bottom bar to carry the gesture-bar inset, so the whole window keeps clear of it.
            v.setPadding(bars.left, 0, bars.right, if (imeVisible) ime.bottom else if (wide) bars.bottom else 0)
            rail.setPadding(0, bars.top + ViewerUtils.dp(this, 16), 0, 0)
            home.setInsets(bars.top)
            browse.setInsets(bars.top, if (imeVisible || wide) 0 else bars.bottom)
            applyNav()
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** A window at least this wide (dp) gets the rail on its left instead of the bottom bar. */
    private fun isWide(): Boolean {
        val c = resources.configuration
        // A tablet, or any wide-and-short window (a phone on its side, a floating window): a bottom bar would eat the little height there is.
        return c.screenWidthDp >= RAIL_MIN_DP || (c.screenWidthDp > c.screenHeightDp && c.screenWidthDp >= RAIL_SHORT_MIN_DP)
    }

    private fun applyNav() {
        if (!::nav.isInitialized || !::rail.isInitialized) return
        val wide = isWide()
        rail.visibility = if (wide) View.VISIBLE else View.GONE
        val show = !wide && navWanted && !imeVisible
        nav.visibility = if (show) View.VISIBLE else View.GONE
        nav.setPadding(0, 0, 0, barInset)
        // With the bar hidden (selection, paste) the content runs to the bottom edge and Browse pads its own action bars.
    }

    // ---- Tabs ------------------------------------------------------------------------------------------

    private fun navItem(label: String, icon: Int, onClick: () -> Unit): NavItem {
        val p = UvPalette.from(this)
        val image = ImageView(this).apply { setImageDrawable(ViewerUi.icon(this@PersonalServerActivity, icon, p.tertiary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val text = TextView(this).apply { this.text = label; textSize = 12f; setTextColor(getColor(R.color.uv_nav_inactive)); gravity = Gravity.CENTER }
        // The icon sits in a soft pill that shows which destination is open (bar and rail alike), so the active tab reads at a glance.
        val pill = FrameLayout(this).apply {
            addView(image, FrameLayout.LayoutParams(ViewerUtils.dp(this@PersonalServerActivity, 24), ViewerUtils.dp(this@PersonalServerActivity, 24), Gravity.CENTER))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true; isFocusable = true
            contentDescription = label
            background = ViewerUi.ripple(this@PersonalServerActivity, null, 0)
            setOnClickListener { onClick() }
            addView(pill, LinearLayout.LayoutParams(ViewerUtils.dp(this@PersonalServerActivity, 56), ViewerUtils.dp(this@PersonalServerActivity, 30)))
            addView(text, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ViewerUtils.dp(this@PersonalServerActivity, 3) })
        }
        return NavItem(box, image, text, pill)
    }

    private fun selectTab(t: Tab) {
        tab = t
        home.view.visibility = if (t == Tab.HOME) View.VISIBLE else View.GONE
        browse.view.visibility = if (t == Tab.BROWSE) View.VISIBLE else View.GONE
        val p = UvPalette.from(this)
        fun paint(item: NavItem, icon: Int, active: Boolean) {
            item.icon.setImageDrawable(ViewerUi.icon(this, icon, if (active) p.foreground else getColor(R.color.uv_nav_inactive)))
            item.label.setTextColor(if (active) p.foreground else getColor(R.color.uv_nav_inactive))
            item.label.typeface = if (active) com.personalserver.app.UvFont.semibold else com.personalserver.app.UvFont.medium
            item.pill.background = if (active) android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = ViewerUtils.dp(this@PersonalServerActivity, 15).toFloat()
                setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(p.foreground, 0x26))
            } else null
            item.root.isSelected = active
        }
        paint(homeItem, R.drawable.ic_home, t == Tab.HOME)
        paint(browseItem, R.drawable.ic_folder, t == Tab.BROWSE)
        paint(railHome, R.drawable.ic_home, t == Tab.HOME)
        paint(railBrowse, R.drawable.ic_folder, t == Tab.BROWSE)
        if (t == Tab.HOME) { navWanted = true; applyNav(); home.refresh() }
    }

    private fun showHome() { browse.clearSelection(); lockVaultUnlessBusy(); selectTab(Tab.HOME) }

    /** The private vault locks as soon as the person leaves it, so every visit starts with the fingerprint or screen lock. */
    private fun lockVaultUnlessBusy() {
        if (!services.vault.isUnlocked || browse.holdsVaultItems()) return
        services.vault.lock(); vaultGate.applySecureFlag()
        if (tab == Tab.HOME) home.rerenderCards()
    }
    private fun showBrowse() { selectTab(Tab.BROWSE) }

    // ---- Access ----------------------------------------------------------------------------------------

    private fun requestAccess() {
        AccessFlow.explain(this, AccessProbe.mode(this), { perms -> runtimePermissions.launch(perms) }) { }
    }

    private fun onAccessMaybeChanged() {
        val mode = AccessProbe.mode(this)
        if (mode != lastMode) {
            lastMode = mode
            browse.onAccessChanged()
            if (tab == Tab.HOME) home.refresh()
        }
    }

    // ---- Lifecycle -------------------------------------------------------------------------------------

    // ---- A paired device asks to browse this one ------------------------------------------------------------

    private var shareHub: com.personalserver.app.hub.DeviceHub? = null
    private var shareDialog: android.app.AlertDialog? = null
    private var changeDialog: android.app.AlertDialog? = null
    private var shareWatching = false
    private val shareListener: () -> Unit = { showShareRequest(); showChangeRequest() }

    private fun watchShareRequests() {
        shareWatching = true
        services.inBackground {
            val hub = services.ensureHub()
            services.main.post {
                if (!shareWatching || isFinishing || isDestroyed) return@post
                if (shareHub == null) { hub.addListener(shareListener); shareHub = hub }
                showShareRequest(); showChangeRequest()
            }
        }
    }

    private fun stopWatchingShareRequests() {
        shareWatching = false
        shareHub?.removeListener(shareListener); shareHub = null
        shareDialog?.dismiss(); shareDialog = null
        changeDialog?.dismiss(); changeDialog = null
    }

    private fun showShareRequest() {
        if (!shareWatching || isFinishing || isDestroyed || shareDialog?.isShowing == true) return
        val device = shareHub?.pendingShareRequest ?: return
        shareDialog = SharingSetup.askToBrowse(this, services, device) { shareDialog = null }
    }

    /** A paired device tried to change a file here without being allowed: ask the owner, once. */
    private fun showChangeRequest() {
        if (!shareWatching || isFinishing || isDestroyed || changeDialog?.isShowing == true || shareDialog?.isShowing == true) return
        val device = shareHub?.pendingChangeRequest ?: return
        changeDialog = SharingSetup.askToChange(this, services, device) { changeDialog = null }
    }

    /** An SD card or USB drive was inserted or removed: Home and the storage list show the change at once. */
    private val volumeListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) { if (tab == Tab.HOME) home.refresh(true); browse.onVolumesChanged() }
    }

    /** Files changed (here, by another app, by a sync, by an offline update): what is on screen is read again, quietly, so nothing has to be pulled to refresh. */
    private val dataListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) { if (tab == Tab.HOME) home.refresh() else browse.onDataChanged() }
    }

    override fun onStart() {
        super.onStart(); browse.onStart()
        services.addVolumeListener(volumeListener)
        services.addMediaListener(dataListener)
        watchShareRequests()
        services.screenVisible(true)
        // "Make this device available" and Common Storage's background listening survive a restart of the app, not of the phone: opening the app
        // brings the notification and listener back. (Catching up with other devices happens in screenVisible, once, not on every start.)
        services.inBackground {
            val hub = services.ensureHub()
            if (hub.backgroundWanted) services.main.post { if (!isFinishing) HostService.sync(this, true) }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the all-files Settings page, from Settings, or after an SD card was removed.
        val before = lastMode
        lastMode = AccessProbe.mode(this)
        if (before != null && before != lastMode) browse.onAccessChanged()
        services.refreshLocationsAsync()                          // off the main thread, and only when Android said a storage came or went
        services.warmUpSoon()                                     // lists, thumbnails and device folders get ready while Home is showing
        services.inBackground { services.ensureHub().start() }   // picks up all-files access that was just allowed (Common Storage needs it)
        extra.refresh()
        if (tab == Tab.HOME) home.refresh()
        // The vault locks itself after the app was left for a while: if it was open on screen, go back to Home; screenshots are allowed again.
        if (!services.vault.isUnlocked && browse.showingStorage() == com.personalserver.app.vault.VaultProvider.ID) {
            showHome(); Toast.makeText(this, "Private vault locked", Toast.LENGTH_SHORT).show()
        }
        vaultGate.applySecureFlag()
        // Back from the "Install unknown apps" switch: the install that was waiting for it continues.
        ApkInstaller.resumePending(this) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
    }

    override fun onStop() { services.removeVolumeListener(volumeListener); services.removeMediaListener(dataListener); stopWatchingShareRequests(); browse.onStop(); services.screenVisible(false); super.onStop() }

    override fun onDestroy() {
        vaultGate.dismiss(); extra.detach(); home.onDestroy(); browse.onDestroy()
        super.onDestroy()
    }

    /** The window was resized or rotated (this activity handles that itself): Browse works out its columns and margins again. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        com.personalserver.app.FontScale.apply(this)
        applyNav()
        ViewCompat.requestApplyInsets(rootView)
        browse.onWindowResized()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TAB, tab.name)
        browse.saveState(outState)
    }

    private fun restore(state: Bundle) {
        browse.restoreState(state)
        val t = runCatching { Tab.valueOf(state.getString(KEY_TAB, Tab.HOME.name)) }.getOrDefault(Tab.HOME)
        selectTab(if (t == Tab.BROWSE && browse.hasPlace()) Tab.BROWSE else Tab.HOME)
    }

    companion object {
        /** Sent by "Save to Personal Server" (see [com.personalserver.app.ShareSaveActivity]): the shared files wait in a batch folder and the person chooses where they go. */
        const val ACTION_SAVE_SHARED = "com.personalserver.app.action.SAVE_SHARED"
        const val EXTRA_BATCH = "com.personalserver.app.extra.SHARE_BATCH"
        private const val KEY_TAB = "fm.tab"
        private const val RAIL_MIN_DP = 720
        private const val RAIL_SHORT_MIN_DP = 540
    }
}
