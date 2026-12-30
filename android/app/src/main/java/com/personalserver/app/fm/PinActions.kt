package com.personalserver.app.fm

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.graphics.drawable.IconCompat
import com.personalserver.app.R
import com.personalserver.app.ViewerUi
import com.personalserver.app.hub.Diag
import com.personalserver.app.storage.StorageItem

/** The two small stores behind pins, shared by the screens and the widget (which may run before any screen has been opened). */
object PinStores {
    @Volatile private var quick: QuickAccess? = null
    @Volatile private var signer: PinSigner? = null

    private fun prefs(context: Context) = PrefsStore(context.applicationContext.getSharedPreferences("quick_access", Context.MODE_PRIVATE))

    fun quickAccess(context: Context): QuickAccess = quick ?: synchronized(this) { quick ?: QuickAccess(prefs(context)).also { quick = it } }
    fun signer(context: Context): PinSigner = signer ?: synchronized(this) { signer ?: PinSigner.forStore(prefs(context)).also { signer = it } }
}

/**
 * Pinning a file, a folder or a storage: a shortcut icon on the launcher's home screen, or an entry of the Quick access widget. Both open
 * Personal Server at exactly that place through one signed intent (see [PinSigner]), so the same code answers the icon and the widget.
 *
 * What can be pinned: any storage, any folder (of this phone, an SD card, Common Storage, another device or Drive), and a file that is on
 * this phone. A file on another device or in Drive is only a listing until it is downloaded, so it is not offered here.
 */
object PinActions {

    const val ACTION_OPEN_PIN = "com.personalserver.app.action.OPEN_PIN"
    const val EXTRA_PIN = "com.personalserver.app.extra.PIN"
    const val EXTRA_SIG = "com.personalserver.app.extra.PIN_SIG"
    const val OPEN_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    private const val ACCENT = 0xFF0DDC96.toInt()
    private const val TILE = 0xFF1F1F1F.toInt()

    // ---- What can be pinned ---------------------------------------------------------------------------------

    fun storagePin(storageId: String, label: String) = Pin(PinKind.STORAGE, storageId, "", label)

    /**
     * The pin for [item]; null only when it can't be one (the storage is not there). A file of Google Drive or of a paired phone can be pinned
     * too: opening the shortcut uses the offline copy when there is one and otherwise fetches the file first.
     */
    fun pinFor(services: AppServices, item: StorageItem): Pin? {
        val provider = services.registry.get(item.storageId) ?: return null
        return when {
            item.isDirectory && item.itemId == provider.rootId -> storagePin(provider.id, provider.label)
            item.isDirectory -> Pin(PinKind.FOLDER, item.storageId, item.itemId, item.name)
            provider.localFile(item.itemId) != null -> Pin(PinKind.FILE, item.storageId, item.itemId, item.name)
            provider.kind == com.personalserver.app.storage.LocationKind.DRIVE || provider.kind == com.personalserver.app.storage.LocationKind.DEVICE ->
                Pin(PinKind.FILE, item.storageId, item.itemId, item.name)
            else -> null
        }
    }

    // ---- Intents --------------------------------------------------------------------------------------------

    /** A pinned file of this phone starts the small step that opens it straight in its viewer; everything else starts Personal Server at that place. */
    fun launchIntent(context: Context, pin: Pin): Intent =
        Intent(context, if (PinOpen.opensDirectly(pin)) PinOpenActivity::class.java else PersonalServerActivity::class.java).setAction(ACTION_OPEN_PIN).addFlags(OPEN_FLAGS)
            .putExtra(EXTRA_PIN, pin.encode()).putExtra(EXTRA_SIG, PinStores.signer(context).sign(pin))

    /** The pin carried by [intent], only when this app signed it; null for anything else (another app's forgery, an old or damaged icon). */
    fun verified(context: Context, intent: Intent?): Pin? {
        if (intent?.action != ACTION_OPEN_PIN) return null
        val pin = Pin.decode(intent.getStringExtra(EXTRA_PIN)) ?: return null
        return if (PinStores.signer(context).verify(pin, intent.getStringExtra(EXTRA_SIG))) pin else null
    }

    fun isPinIntent(intent: Intent?) = intent?.action == ACTION_OPEN_PIN

    // ---- Home screen ----------------------------------------------------------------------------------------

    fun addToHomeScreen(activity: Activity, pin: Pin) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(activity)) {
            Toast.makeText(activity, "Your home screen app can't add shortcuts. Use Add to widget instead.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val info = ShortcutInfoCompat.Builder(activity, pin.shortcutId)
                .setShortLabel(PinText.shortLabel(pin.name))
                .setLongLabel(pin.name.trim().ifEmpty { "Personal Server" }.take(80))
                .setIcon(IconCompat.createWithAdaptiveBitmap(iconBitmap(activity, pin, 432, 0.46f, TILE)))
                .setIntent(launchIntent(activity, pin))
                .build()
            // Android asks the person to confirm (and lets them place the icon); this returns whether the request could be made.
            if (!ShortcutManagerCompat.requestPinShortcut(activity, info, null)) Toast.makeText(activity, "Couldn't add it to the home screen", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Diag.log("pin", "adding a home screen shortcut failed", e)
            Toast.makeText(activity, "Couldn't add it to the home screen", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Widget ---------------------------------------------------------------------------------------------

    /** Puts [pins] into the widget's list, then helps the person place the widget if it isn't on a home screen yet. */
    fun addToWidget(activity: Activity, pins: List<Pin>) {
        if (pins.isEmpty()) return
        val store = PinStores.quickAccess(activity)
        val added = store.addAll(pins)
        QuickAccessWidget.refresh(activity)
        val message = when {
            added == 0 -> "The Quick access widget is full (${QuickAccess.MAX} items). Remove one in Settings first."
            added < pins.size -> "Added $added of ${pins.size}: the widget holds ${QuickAccess.MAX} items"
            pins.size == 1 -> "Added to the Quick access widget"
            else -> "Added ${pins.size} items to the Quick access widget"
        }
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        if (added > 0 && !QuickAccessWidget.isPlaced(activity)) offerWidget(activity)
    }

    /** The widget is in the list but not on a home screen: ask Android to place it (Android 8 and newer, where the launcher agrees), otherwise say where to find it. */
    fun offerWidget(activity: Activity) {
        val manager = AppWidgetManager.getInstance(activity)
        if (manager.isRequestPinAppWidgetSupported) {
            FmDialogs.confirm(activity, "Show the widget on your home screen?", "The Quick access widget isn't on a home screen yet. Android will ask where to put it.", "Add widget") {
                try { manager.requestPinAppWidget(ComponentName(activity, QuickAccessWidget::class.java), null, null) }
                catch (e: Exception) { Toast.makeText(activity, "Add the Quick access widget from your home screen's widget list", Toast.LENGTH_LONG).show() }
            }
        } else {
            Toast.makeText(activity, "Now add the Quick access widget from your home screen's widget list", Toast.LENGTH_LONG).show()
        }
    }

    /** The list of everything in the widget, each removable. */
    fun manage(activity: Activity) {
        val store = PinStores.quickAccess(activity)
        val pins = store.all()
        if (pins.isEmpty()) {
            FmDialogs.notice(activity, "Quick access", "Nothing here yet. Select a file or folder, then More, Add to widget.")
            return
        }
        val rows = pins.map { pin ->
            ViewerUi.OptionRow(pin.name.ifBlank { PinText.kindLabel(pin.kind) }, PinText.subtitle(pin, PinText.where(pin.storageId)), iconFor(pin)) {
                FmDialogs.confirm(activity, "Remove from Quick access?", "\"${pin.name}\" is taken out of the widget.", "Remove") {
                    store.remove(pin.key); QuickAccessWidget.refresh(activity)
                    Toast.makeText(activity, "Removed", Toast.LENGTH_SHORT).show()
                }
            }
        }
        ViewerUi.showOptionsDialog(activity, "Quick access", rows)
    }

    private fun iconFor(pin: Pin): Int = when (pin.kind) {
        PinKind.FOLDER -> R.drawable.ic_folder
        PinKind.FILE -> R.drawable.ic_file
        PinKind.STORAGE -> storageDrawable(pin.storageId)
    }

    private fun storageDrawable(storageId: String): Int = when (storageGlyphOf(storageId)) {
        StorageGlyph.PHONE -> R.drawable.ic_phone
        StorageGlyph.SD_CARD -> R.drawable.ic_sd_card
        StorageGlyph.COMMON -> R.drawable.ic_common
        StorageGlyph.DRIVE -> R.drawable.ic_cloud
        StorageGlyph.DEVICE -> R.drawable.ic_devices
        StorageGlyph.GENERIC -> R.drawable.ic_storage
    }

    // ---- Menus ----------------------------------------------------------------------------------------------

    /** "Add to home screen" and "Add to widget" rows for what is selected: the home screen takes one thing at a time, the widget any number. */
    fun menuRows(activity: Activity, services: AppServices, items: List<StorageItem>, done: () -> Unit): List<com.personalserver.app.MenuAction> {
        val pins = items.mapNotNull { pinFor(services, it) }
        if (pins.isEmpty()) return emptyList()
        val rows = ArrayList<com.personalserver.app.MenuAction>()
        if (items.size == 1) rows += com.personalserver.app.MenuAction("pin_home", "Add to home screen", R.drawable.ic_pin_home, com.personalserver.app.MenuGroup.FILE) { addToHomeScreen(activity, pins[0]); done() }
        rows += com.personalserver.app.MenuAction("pin_widget", "Add to widget", R.drawable.ic_widgets, com.personalserver.app.MenuGroup.FILE,
            subtitle = if (pins.size < items.size) "${pins.size} of ${items.size} can be added" else null) { addToWidget(activity, pins); done() }
        return rows
    }

    /** What a long press on a storage offers: open it, put it on the home screen or in the widget, and whatever else [extra] adds. */
    fun storageOptions(activity: Activity, storageId: String, label: String, open: () -> Unit, extra: List<ViewerUi.OptionRow> = emptyList()) {
        val pin = storagePin(storageId, label)
        val rows = ArrayList<ViewerUi.OptionRow>()
        rows += ViewerUi.OptionRow("Open", null, R.drawable.ic_folder_open) { open() }
        rows += ViewerUi.OptionRow("Add to home screen", null, R.drawable.ic_pin_home) { addToHomeScreen(activity, pin) }
        rows += ViewerUi.OptionRow("Add to widget", null, R.drawable.ic_widgets) { addToWidget(activity, listOf(pin)) }
        rows += extra
        ViewerUi.showOptionsDialog(activity, label, rows)
    }

    // ---- Icons ----------------------------------------------------------------------------------------------

    /**
     * The picture for a pin: a coloured page for a file, a folder, or the storage's own glyph. [fraction] is how much of the square the picture
     * fills (an adaptive icon shows only its middle two thirds, so a home screen icon uses less than a widget row does); [background] paints the
     * whole square first, or leaves it clear.
     */
    fun iconBitmap(context: Context, pin: Pin, size: Int, fraction: Float, background: Int?): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (background != null) canvas.drawColor(background)
        val box = size * fraction
        val left = (size - box) / 2f
        val top = (size - box) / 2f
        when (pin.kind) {
            PinKind.FILE -> drawFit(canvas, FileIcons.page(context, pin.name), left, top, box, box)
            PinKind.FOLDER -> drawFit(canvas, FileIcons.folder(context, pin.name), left, top, box, box)
            PinKind.STORAGE -> {
                if (background == null) {
                    // On a clear square the storage sits on its own small tile, so it reads as an icon and not a loose glyph.
                    val tile = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TILE }
                    canvas.drawRoundRect(RectF(left, top, left + box, top + box), box * 0.22f, box * 0.22f, tile)
                }
                val glyph = ContextCompat.getDrawable(context, storageDrawable(pin.storageId))?.mutate()
                if (glyph != null) {
                    DrawableCompat.setTint(glyph, ACCENT)
                    val inner = box * 0.62f
                    drawFit(canvas, glyph, left + (box - inner) / 2f, top + (box - inner) / 2f, inner, inner)
                }
            }
        }
        return bitmap
    }

    /** Draws [d] as large as fits in the rectangle, keeping its proportions. */
    private fun drawFit(canvas: Canvas, d: Drawable, left: Float, top: Float, w: Float, h: Float) {
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: w.toInt()
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: h.toInt()
        val scale = minOf(w / iw, h / ih)
        val dw = iw * scale; val dh = ih * scale
        val l = left + (w - dw) / 2f; val t = top + (h - dh) / 2f
        d.setBounds(l.toInt(), t.toInt(), (l + dw).toInt(), (t + dh).toInt())
        d.draw(canvas)
    }

}
