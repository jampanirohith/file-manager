package com.personalserver.app.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.personalserver.app.R
import com.personalserver.app.fm.AppServices
import com.personalserver.app.fm.PersonalServerActivity

/**
 * Keeps this phone reachable for its paired devices, and keeps Common Storage in sync, while either is wanted: "Make this device
 * available" is on, or Common Storage is on with a device to sync with. While it runs there is one ongoing notification saying which,
 * so nothing is shared or synced silently. It does not start by itself after a restart of the phone; opening the app brings it back.
 */
class HostService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val services = AppServices.get(this)
        if (intent?.action == ACTION_OFF) {
            // "Turn off": stops sharing. If Common Storage still has devices to sync with the service stays, and says so.
            services.inBackground {
                services.ensureHub().available = false
                services.main.post { refresh(services) }
            }
            return START_NOT_STICKY
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Devices and sync", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while this phone can be browsed by the devices you paired, or keeps Common Storage in sync"
            setShowBadge(false)
        })
        try {
            // Shown at once (a foreground service must be), then replaced by the right text as soon as the settings are read.
            ServiceCompat.startForeground(this, ID, notification(Mode.AVAILABLE), if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        services.inBackground { services.ensureHub(); services.applyVisibility(); services.main.post { refresh(services) } }
        return START_STICKY
    }

    /** Matches the notification to what is on now, or ends the service when nothing needs it any more. */
    private fun refresh(services: AppServices) {
        val hub = services.hubOrNull
        val mode = when {
            hub == null -> Mode.AVAILABLE
            hub.available -> Mode.AVAILABLE
            hub.keepsSyncing -> Mode.SYNC
            else -> Mode.NONE
        }
        if (mode == Mode.NONE) { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf(); return }
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID, notification(mode))
        } catch (_: Exception) {}
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    private enum class Mode { AVAILABLE, SYNC, NONE }

    private fun notification(mode: Mode): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, PersonalServerActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_devices)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE).setContentIntent(open)
        if (mode == Mode.SYNC) {
            val settings = PendingIntent.getActivity(this, 2, Intent(this, com.personalserver.app.fm.SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.setContentTitle("Keeping your devices in sync")
                .setContentText("Common Storage updates by itself while you are on Wi-Fi.")
                .addAction(0, "Settings", settings)
        } else {
            val off = PendingIntent.getService(this, 1, Intent(this, HostService::class.java).setAction(ACTION_OFF), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.setContentTitle("Available to your paired devices")
                .setContentText("Paired phones on this Wi-Fi can browse and copy files from here.")
                .addAction(0, "Turn off", off)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL = "hosting"
        private const val ID = 43
        private const val ACTION_OFF = "com.personalserver.app.HOST_OFF"

        /** Starts or stops the service to match what is wanted (sharing on, or Common Storage syncing). Call from the foreground (a screen of the app). */
        fun sync(context: Context, wanted: Boolean) {
            val intent = Intent(context, HostService::class.java)
            if (wanted) ContextCompat.startForegroundService(context, intent) else context.stopService(intent)
        }
    }
}
