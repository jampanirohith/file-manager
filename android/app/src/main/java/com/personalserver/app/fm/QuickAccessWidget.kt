package com.personalserver.app.fm

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.personalserver.app.R
import com.personalserver.app.hub.Diag

/**
 * The Quick access widget: a list of the files, folders and storages the person added (see [PinActions.addToWidget]). A tap opens File
 * Manager at that place. The list itself is drawn by [QuickAccessService]; this class only wires it up and is the target the system updates.
 *
 * There is no timer: [refresh] is called whenever the list changes, so the widget never wakes the phone by itself.
 */
class QuickAccessWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) {
            try { manager.updateAppWidget(id, build(context, id)) } catch (e: Exception) { Diag.log("widget", "drawing the Quick access widget failed", e) }
        }
        if (ids.isNotEmpty()) manager.notifyAppWidgetViewDataChanged(ids, R.id.pins)
    }

    companion object {
        private fun build(context: Context, id: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_quick_access)
            val adapter = Intent(context, QuickAccessService::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            adapter.data = Uri.parse(adapter.toUri(Intent.URI_INTENT_SCHEME))   // one adapter per widget, so two widgets are never mixed up
            @Suppress("DEPRECATION") views.setRemoteAdapter(R.id.pins, adapter)
            views.setEmptyView(R.id.pins, R.id.empty)

            // Every row shares one template; the row adds the pin and its signature (see QuickAccessService).
            val template = Intent(context, PersonalServerActivity::class.java).setAction(PinActions.ACTION_OPEN_PIN).addFlags(PinActions.OPEN_FLAGS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            views.setPendingIntentTemplate(R.id.pins, PendingIntent.getActivity(context, 0, template, flags))

            // The title opens the app on its Home screen.
            val open = Intent(context, PersonalServerActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            views.setOnClickPendingIntent(R.id.title, PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            return views
        }

        private fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, QuickAccessWidget::class.java))

        /** True when the widget is on at least one home screen. */
        fun isPlaced(context: Context): Boolean = try { ids(context).isNotEmpty() } catch (e: Exception) { false }

        /** The list changed: every placed widget reads it again. */
        fun refresh(context: Context) {
            try {
                val found = ids(context)
                if (found.isNotEmpty()) AppWidgetManager.getInstance(context).notifyAppWidgetViewDataChanged(found, R.id.pins)
            } catch (e: Exception) { Diag.log("widget", "refreshing the Quick access widget failed", e) }
        }
    }
}

/** Supplies the rows of the Quick access widget. The system binds it for the widget host, so it is not exported. */
class QuickAccessService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = Rows(applicationContext)

    private class Rows(private val context: Context) : RemoteViewsFactory {
        private var pins: List<Pin> = emptyList()
        private val icons = HashMap<String, Bitmap>()

        override fun onCreate() { onDataSetChanged() }

        // Runs on a binder thread, so reading the list and drawing the icons here never blocks the widget.
        override fun onDataSetChanged() {
            pins = try { PinStores.quickAccess(context).all() } catch (e: Exception) { emptyList() }
            icons.keys.retainAll(pins.map { it.key }.toSet())
        }

        override fun onDestroy() { icons.clear() }
        override fun getCount() = pins.size
        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount() = 1
        override fun getItemId(position: Int) = pins.getOrNull(position)?.key?.hashCode()?.toLong() ?: position.toLong()
        override fun hasStableIds() = true

        override fun getViewAt(position: Int): RemoteViews {
            val row = RemoteViews(context.packageName, R.layout.widget_quick_item)
            val pin = pins.getOrNull(position) ?: return row
            row.setTextViewText(R.id.name, pin.name.ifBlank { PinText.kindLabel(pin.kind) })
            row.setTextViewText(R.id.detail, PinText.subtitle(pin, PinText.where(pin.storageId)))
            val px = (ICON_DP * context.resources.displayMetrics.density).toInt()
            val icon = icons.getOrPut(pin.key) { PinActions.iconBitmap(context, pin, px, 0.92f, null) }
            row.setImageViewBitmap(R.id.icon, icon)
            val fill = Intent().putExtra(PinActions.EXTRA_PIN, pin.encode()).putExtra(PinActions.EXTRA_SIG, PinStores.signer(context).sign(pin))
            row.setOnClickFillInIntent(R.id.row, fill)
            return row
        }

        private companion object { const val ICON_DP = 40 }
    }
}
