package com.personalserver.app.fm

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.personalserver.app.ApkInstaller
import com.personalserver.app.BackPolicy
import com.personalserver.app.R
import com.personalserver.app.ShareCache
import com.personalserver.app.UvPalette
import com.personalserver.app.UvTheme
import com.personalserver.app.ViewerUi
import com.personalserver.app.ViewerUtils
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.personalserver.app.hub.HostService
import com.personalserver.app.storage.AccessMode
import com.personalserver.app.storage.PathUtil
import com.personalserver.app.storage.ThemeChoice
import com.personalserver.app.storage.ViewMode
import java.util.concurrent.Executors

/**
 * Settings of the file manager. Rows are flat cards, one per group, with hairlines between rows: Files, Access, Sync, Storage, About. Sections for later features
 * (accounts, paired phones) are added through [extraSections], so this screen does not change when they arrive.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var services: AppServices
    private lateinit var column: LinearLayout
    private val io = Executors.newSingleThreadExecutor(SafeThreads.factory("uv-settings"))
    private var afterNetwork: (() -> Unit)? = null
    private val networkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        services.applyVisibility()
        val next = afterNetwork; afterNetwork = null
        if (granted) next?.invoke() else build()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val vaultGate = VaultGate(this)

    private fun withNetwork(block: () -> Unit, otherwise: () -> Unit = {}) {
        if (LocalNetwork.granted(this)) block() else {
            LocalNetwork.ensure(this, { afterNetwork = block; networkPermission.launch(LocalNetwork.PERMISSION) }, block)
            otherwise()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ViewerUi.edgeToEdge(this)
        services = AppServices.get(this)
        val p = UvPalette.from(this)
        fun dp(v: Int) = ViewerUtils.dp(this, v)
        val back = ViewerUi.iconButton(this, R.drawable.ic_back, "Back") { BackPolicy.up(this) }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(back)
            addView(TextView(this@SettingsActivity).apply {
                text = "Settings"; textSize = 22f; setTextColor(p.foreground); typeface = com.personalserver.app.UvFont.medium
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        }
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(column) }
        WidthCap.install(scroll, column)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(header, LinearLayout.LayoutParams(-1, dp(56)))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        ViewerUi.padForSystemBars(root)
        BackPolicy.install(this)
    }

    override fun onResume() {
        super.onResume()
        build()
        // The hub opens the Keystore the first time, so it is created off the main thread; the screen is rebuilt when it is ready.
        if (services.hubOrNull == null) services.inBackground { services.ensureHub(); services.main.post { if (!isFinishing) build() } }
    }

    override fun onDestroy() { vaultGate.dismiss(); io.shutdownNow(); super.onDestroy() }

    // ---- Building the rows -------------------------------------------------------------------------------

    private fun build() {
        column.removeAllViews()
        val s = services.settings
        section("Appearance") {
            choiceRow("Theme", s.themeChoice.label) {
                ViewerUi.showChoiceDialog(
                    this@SettingsActivity, "Theme",
                    ThemeChoice.values().map { ViewerUi.ChoiceOption(it.label, detail = it.detail) },
                    s.themeChoice.ordinal
                ) { i ->
                    val choice = ThemeChoice.values()[i]
                    s.themeChoice = choice
                    // Every open screen is recreated in the new appearance; when nothing changes (Dark to System on a dark phone) the rows are only redrawn.
                    UvTheme.apply(applicationContext, choice)
                    build()
                }
            }
            choiceRow("Display size", s.displaySize.label) {
                ViewerUi.showChoiceDialog(
                    this@SettingsActivity, "Display size",
                    com.personalserver.app.storage.DisplaySize.values().map { ViewerUi.ChoiceOption(it.label, detail = it.detail) },
                    s.displaySize.ordinal
                ) { i ->
                    val choice = com.personalserver.app.storage.DisplaySize.values()[i]
                    s.displaySize = choice
                    // Every open screen is recreated at the new size, this one included.
                    com.personalserver.app.FontScale.choose(choice)
                    build()
                }
            }
        }
        section("Files") {
            switchRow("Show hidden files", null, s.showHidden) { s.showHidden = it }
            choiceRow("Default view", if (s.viewMode == ViewMode.GRID) "Grid" else "List") {
                ViewerUi.showChoiceDialog(this@SettingsActivity, "Default view", listOf(ViewerUi.ChoiceOption("List"), ViewerUi.ChoiceOption("Grid")), if (s.viewMode == ViewMode.GRID) 1 else 0) { i ->
                    s.viewMode = if (i == 1) ViewMode.GRID else ViewMode.LIST; build()
                }
            }
            choiceRow("Open files with", if (s.openWithSystemChoice) "Android's app chooser" else "Personal Server's own viewers") {
                ViewerUi.showChoiceDialog(
                    this@SettingsActivity, "Open files with",
                    listOf(
                        ViewerUi.ChoiceOption("Android's app chooser", detail = "Your default apps"),
                        ViewerUi.ChoiceOption("Personal Server's own viewers")
                    ),
                    if (s.openWithSystemChoice) 0 else 1
                ) { i -> s.openWithSystemChoice = i == 0; build() }
            }
            if (s.openWithSystemChoice) {
                choiceRow("Default apps", "Change in Android settings") {
                    try {
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                    } catch (_: Exception) { android.widget.Toast.makeText(this@SettingsActivity, "Open Android Settings, Apps, Personal Server", android.widget.Toast.LENGTH_LONG).show() }
                }
            }
            choiceRow("Sort by", FmDialogs.sortLabel(s.sort)) { FmDialogs.sort(this@SettingsActivity, s.sort) { spec -> s.sort = spec; build() } }
            switchRow("Search in all locations", null, s.searchAllLocations) { s.searchAllLocations = it }
        }
        section("Storage") {
            val detail = choiceRowView("Clear temporary files", "Calculating…") {
                io.execute {
                    OpenCache.clear(applicationContext)
                    runCatching { com.personalserver.app.TempFileManager.cleanup(applicationContext) }
                    runCatching { ShareCache.root(applicationContext).deleteRecursively() }
                    runCatching { services.thumbs.clearDisk() }
                    services.main.post { if (!isFinishing) build() }
                }
            }
            val saved = choiceRowView("Clear saved folder views", "Calculating…") {
                io.execute {
                    runCatching { services.listings.clear() }
                    runCatching { services.categoryIndex.clear() }
                    services.main.post { if (!isFinishing) build() }
                }
            }
            io.execute {
                val temp = OpenCache.size(applicationContext) + sizeOf(ShareCache.root(applicationContext)) + runCatching { services.thumbs.diskSize() }.getOrDefault(0L)
                val views = runCatching { services.listings.size() + services.categoryIndex.size() }.getOrDefault(0L)
                services.main.post {
                    if (isFinishing) return@post
                    detail.text = if (temp <= 0) "Nothing to clear" else PathUtil.formatSize(temp)
                    saved.text = if (views <= 0) "Nothing saved" else PathUtil.formatSize(views)
                }
            }
        }
        vaultSection()
        section("Home screen") {
            val count = PinStores.quickAccess(this@SettingsActivity).size
            choiceRow("Quick access widget", if (count == 0) "Nothing added yet" else if (count == 1) "1 item" else "$count items") {
                PinActions.manage(this@SettingsActivity); build()
            }
            choiceRow("Add widget to home screen", if (QuickAccessWidget.isPlaced(this@SettingsActivity)) "Already added" else null) {
                PinActions.offerWidget(this@SettingsActivity)
            }
        }
        devicesSection()
        syncSection()
        commonSection()
        driveSection()
        offlineSection()
        permissionsSection()
        section("About") {
            choiceRow("Diagnostics", null) { FmDialogs.report(this@SettingsActivity, "Diagnostics", DiagReport.build(this@SettingsActivity, services)) }
            choiceRow("Open-source licences", null) {
                val text = try { resources.openRawResource(R.raw.notices).bufferedReader().use { it.readText() } } catch (_: Exception) { "The licence text could not be read." }
                FmDialogs.report(this@SettingsActivity, "Open-source licences", text)
            }
        }
    }

    /** What Personal Server is allowed to do on the phone: all-files access, battery use while copying, installing apps. */
    private fun permissionsSection() {
        val mode = AccessProbe.mode(this)
        section("Permissions") {
            choiceRow("File access", AccessFlow.describe(mode)) {
                if (mode == AccessMode.FULL) AccessFlow.openAllFilesPage(this@SettingsActivity)
                else AccessFlow.explain(this@SettingsActivity, mode, { perms -> requestPermissions(perms, 7) })
            }
            val power = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val unrestricted = power.isIgnoringBatteryOptimizations(packageName)
            choiceRow("Battery use while copying", if (unrestricted) "Not restricted" else "Optimised") {
                try { startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                catch (_: Exception) { try { startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))) } catch (_: Exception) { } }
            }
            choiceRow("Install apps from files", if (ApkInstaller.canInstall(this@SettingsActivity)) "Allowed" else "Off") {
                try { startActivity(ApkInstaller.settingsIntent(this@SettingsActivity)) } catch (_: Exception) { }
            }
        }
    }

    // ---- Saved offline ---------------------------------------------------------------------------------------

    /** What the person kept on this phone from other devices and Google Drive: what it is, how big, and how to remove it. */
    private fun offlineSection() {
        section("Saved offline") {
            val store = services.offline
            val marks = store.marks()
            val list = choiceRowView("Saved offline", if (marks.isEmpty()) "Nothing yet" else "${marks.size} ${if (marks.size == 1) "item" else "items"} · calculating…") {
                if (marks.isEmpty()) return@choiceRowView
                val options = marks.map { m ->
                    val where = services.registry.get(m.storageId)?.label ?: "A removed storage"
                    ViewerUi.ChoiceOption(m.name, if (m.isDirectory) R.drawable.ic_folder else R.drawable.ic_file, where)
                }
                ViewerUi.showChoiceDialog(this@SettingsActivity, "Saved offline", options, -1) { i ->
                    val m = marks.getOrNull(i) ?: return@showChoiceDialog
                    FmDialogs.confirm(this@SettingsActivity, "Remove the offline copy?", "\"${m.name}\" will no longer open without a connection.", "Remove") {
                        io.execute {
                            store.forget(m.storageId, com.personalserver.app.storage.StorageItem(m.storageId, m.itemId, null, m.name, m.isDirectory))
                            services.main.post { if (!isFinishing) build() }
                        }
                    }
                }
            }
            if (marks.isNotEmpty()) {
                io.execute {
                    val bytes = runCatching { store.size() }.getOrDefault(0L)
                    services.main.post { if (!isFinishing) list.text = marks.size.toString() + (if (marks.size == 1) " item" else " items") + " · " + PathUtil.formatSize(bytes) + " on this phone" }
                }
                choiceRow("Remove all offline copies", null) {
                    FmDialogs.confirm(this@SettingsActivity, "Remove every offline copy?", "These files will need a connection to open again.", "Remove all") {
                        io.execute { store.clear(); services.main.post { if (!isFinishing) build() } }
                    }
                }
            }
        }
    }

    // ---- Devices, Common Storage, Google Drive -------------------------------------------------------------

    private fun devicesSection() {
        val hub = services.hubOrNull
        section("Devices") {
            if (hub == null) { note("Loading…"); return@section }
            choiceRow("Name of this device", hub.deviceName) {
                FmDialogs.prompt(this, "Name of this device", hub.deviceName, "Name", "Save", false, { if (it.isBlank()) "Enter a name" else null }) { n ->
                    io.execute { hub.deviceName = n; services.main.post { if (!isFinishing) build() } }
                }
            }
            switchRow("Make this device available", "Paired devices can browse this phone", hub.available) { on ->
                if (on) withNetwork({
                    io.execute { hub.available = true; services.main.post { HostService.sync(this, true); build() } }
                    if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                }, { build() }) else io.execute { hub.available = false; services.main.post { HostService.sync(this, hub.backgroundWanted) } }
            }
            for (d in hub.devices()) {
                val state = when (hub.linkState(d.deviceId)) {
                    com.personalserver.app.device.LinkState.CONNECTED -> "Connected"
                    com.personalserver.app.device.LinkState.UNREACHABLE -> "Not reachable now"
                    else -> "Paired"
                }
                choiceRow(d.name, state + if (d.commonStorage) " · shares Common Storage" else "") { DeviceDialogs.manage(this, services, d) { build() } }
            }
            choiceRow("Add device", null) { withNetwork({ startActivity(Intent(this, PairActivity::class.java)) }) }
        }
    }

    /**
     * How other devices are kept in step. "All the time": this phone listens in the background and a device that changed something tells it,
     * so it updates at once (no checking on a timer). "Only when I open a device": nothing runs in the background and a device is synced
     * when it is opened. Shown once there is a paired device.
     */
    private fun syncSection() {
        val hub = services.hubOrNull ?: return
        if (hub.devices().isEmpty()) return
        section("Sync") {
            val mode = services.syncMode
            choiceRow("Keep other devices in step", mode.label) {
                val all = com.personalserver.app.hub.SyncMode.values()
                ViewerUi.showChoiceDialog(this@SettingsActivity, "Keep other devices in step", all.map { ViewerUi.ChoiceOption(it.label, detail = it.detail) }, mode.ordinal) { i ->
                    services.setSyncMode(all[i]); build()
                }
            }
            note(mode.detail)
        }
    }

    private fun commonSection() {
        val hub = services.hubOrNull ?: return
        section("Common Storage") {
            switchRow("Common Storage", "A folder kept in sync on paired devices", hub.commonEnabled) { on ->
                if (on) CommonSetup.turnOn(this, services) { build() } else io.execute { hub.commonEnabled = false; services.main.post { build() } }
            }
            if (hub.commonEnabled) {
                val last = if (hub.lastSyncAt > 0) "Last synced " + if (SyncText.isJustNow(hub.lastSyncAt, System.currentTimeMillis())) "just now" else android.text.format.DateUtils.getRelativeTimeSpanString(hub.lastSyncAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS) else "Not synced yet"
                choiceRow("Sync now", last) {
                    withNetwork({
                        Toast.makeText(this, "Syncing…", Toast.LENGTH_SHORT).show()
                        io.execute { val r = hub.syncNow(); services.main.post { if (!isFinishing) { Toast.makeText(this, SyncText.of(r), Toast.LENGTH_LONG).show(); build() } } }
                    })
                }
                choiceRow("Remove Common Storage from this phone", null) {
                    FmDialogs.confirm(this, "Remove Common Storage from this phone?", "Its files are deleted from this phone only. Your other devices keep their copies.", "Remove") {
                        io.execute { services.removeCommonCopy(); services.main.post { if (!isFinishing) { Toast.makeText(this, "Removed from this phone", Toast.LENGTH_SHORT).show(); build() } } }
                    }
                }
            }
        }
    }

    private fun driveSection() {
        section("Google Drive") {
            val emails = services.drive.emails()
            for (e in emails) choiceRow(e, "Signed in") { DeviceDialogs.manageDrive(this, services, e) { build() } }
            choiceRow(if (emails.isEmpty()) "Add Google account" else "Add another Google account", null) { startActivity(Intent(this, DriveSignInActivity::class.java)) }
            switchRow("Use mobile data for Drive", null, services.settings.syncOnMobileData) { services.settings.syncOnMobileData = it }
        }
    }

    private fun sizeOf(f: java.io.File): Long = if (!f.exists()) 0L else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // ---- Row helpers -------------------------------------------------------------------------------------

    private fun dp(v: Int) = ViewerUtils.dp(this, v)

    /** The rounded card the rows of the current section live in; null between sections and after a note. */
    private var group: LinearLayout? = null

    /** The private vault: set up or unlock, lock now, how soon it locks by itself, a new recovery code, and deleting it. */
    private fun vaultSection() {
        val vault = services.vault
        val s = services.settings
        section("Private vault") {
            if (!vault.exists()) {
                choiceRow("Set up the private vault", null) { vaultGate.open { build() } }
            } else {
                if (vault.isUnlocked) {
                    choiceRow("Lock now", "Unlocked") { vault.lock(); vaultGate.applySecureFlag(); build() }
                } else {
                    choiceRow("Unlock", "Locked") { vaultGate.open { build() } }
                }
                choiceRow("Lock after", s.vaultLockAfter.label) {
                    ViewerUi.showChoiceDialog(
                        this@SettingsActivity, "Lock the vault",
                        com.personalserver.app.vault.LockAfter.values().map { ViewerUi.ChoiceOption(it.label) },
                        s.vaultLockAfter.ordinal
                    ) { i -> s.vaultLockAfter = com.personalserver.app.vault.LockAfter.values()[i]; build() }
                }
                choiceRow("New recovery code", null) { vaultGate.newRecoveryCode() }
                choiceRow("Delete the private vault", null) {
                    FmDialogs.confirm(
                        this@SettingsActivity, "Delete the private vault?",
                        "Every file in the vault is deleted for good, even the recovery code cannot bring them back. Move out anything you want to keep first.",
                        "Delete"
                    ) { vaultGate.open { io.execute { services.deleteVault(); runOnUiThread { vaultGate.applySecureFlag(); build() } } } }
                }
            }
        }
    }

    private fun section(title: String, body: () -> Unit) {
        val p = UvPalette.from(this)
        group = null
        column.addView(TextView(this).apply {
            text = title; textSize = 13f; setTextColor(p.accent); typeface = com.personalserver.app.UvFont.medium
            setPadding(dp(8), dp(20), 0, dp(8))
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        })
        body()
        group = null
    }

    private fun note(text: String) {
        val p = UvPalette.from(this)
        group = null
        column.addView(TextView(this).apply { this.text = text; textSize = 12.5f; setTextColor(p.secondary); setPadding(dp(8), dp(8), dp(8), 0) })
    }

    /** Adds a row to the section's card (creating it on the first row) with a hairline above every row but the first. */
    private fun addRow(row: View) {
        val p = UvPalette.from(this)
        val g = group ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ViewerUi.glass(this@SettingsActivity, 16, ViewerUi.Glass.PANEL)
            clipToOutline = true
        }.also { group = it; column.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        if (g.childCount > 0) g.addView(View(this).apply { setBackgroundColor(p.hairline) }, LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(16); marginEnd = dp(16) })
        g.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = ViewerUi.ripple(this@SettingsActivity, null)
            isClickable = true; isFocusable = true
        }
    }

    private fun texts(title: String, detail: String?): LinearLayout {
        val p = UvPalette.from(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@SettingsActivity).apply { text = title; textSize = 15.5f; setTextColor(p.foreground) })
            addView(TextView(this@SettingsActivity).apply {
                text = detail.orEmpty(); textSize = 13f; setTextColor(p.secondary); visibility = if (detail.isNullOrEmpty()) View.GONE else View.VISIBLE
            })
        }
    }

    /** A tappable row; returns its detail line so it can be updated once a value is known. */
    private fun choiceRowView(title: String, detail: String?, onClick: () -> Unit): TextView {
        val c = card().apply { setOnClickListener { onClick() } }
        val t = texts(title, detail)
        c.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        addRow(c)
        return t.getChildAt(1) as TextView
    }

    private fun choiceRow(title: String, detail: String?, onClick: () -> Unit) { choiceRowView(title, detail, onClick) }

    private fun switchRow(title: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
        val p = UvPalette.from(this)
        val sw = SwitchCompat(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.secondary))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf((p.accent and 0x00FFFFFF) or 0x66000000, getColor(R.color.uv_progress_track)))
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        val c = card().apply { setOnClickListener { sw.toggle() } }
        c.addView(texts(title, detail), LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(sw)
        addRow(c)
    }
}
