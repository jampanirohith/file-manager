package com.personalserver.app.fm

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
import com.personalserver.app.storage.TransferManager
import com.personalserver.app.storage.TransferState
import com.personalserver.app.storage.TransferStatus
import com.personalserver.app.storage.TransferText

/**
 * Keeps a copy, move or delete alive while the app is in the background. It exists only while a job is queued or running and shows
 * one notification with the progress and a Cancel action. It is a data-sync foreground service: Android 15 may time it out after a
 * long run, in which case [onTimeout] stops it and the journal-less queue simply ends (a job is never half-applied: files are
 * written to a temporary name and renamed only when complete).
 */
class TransferService : Service() {

    private lateinit var services: AppServices
    private lateinit var manager: NotificationManager
    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val listener = object : TransferManager.Listener {
        override fun onTransferChanged(status: TransferStatus) = refresh()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        services = AppServices.get(this)
        manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Progress of copying, moving and deleting files"
            setShowBadge(false)
        })
        services.transfers.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) services.transfers.snapshot().filter { !it.isFinished }.forEach { services.transfers.cancel(it.id) }
        val active = services.transfers.snapshot().filter { !it.isFinished }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(active), if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        } catch (_: Exception) {
            // Android refused a foreground service right now. The job keeps running while the app lives; this service is not needed.
            stopSelf(); return START_NOT_STICKY
        }
        holdLocks()
        refresh()
        return START_NOT_STICKY
    }

    /**
     * A long copy over Wi-Fi was cut when the screen went off: the phone let the CPU sleep and the Wi-Fi radio drop to its power-saving
     * mode. A CPU lock and a Wi-Fi lock are held while a job is queued or running and let go the moment it ends. (Android's Doze mode can
     * still pause the network of an app that is not exempt from battery optimisation; Settings has a row that opens that screen.)
     */
    private fun holdLocks() {
        try {
            if (cpuLock == null) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                cpuLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PersonalServer:transfer").apply { setReferenceCounted(false) }
            }
            if (cpuLock?.isHeld != true) cpuLock?.acquire(3L * 60 * 60 * 1000)
        } catch (_: Exception) { }
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                val mode = if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "PersonalServer:transfer").apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (_: Exception) { }
    }

    private fun releaseLocks() {
        try { if (cpuLock?.isHeld == true) cpuLock?.release() } catch (_: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) { }
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        releaseLocks()
        services.transfers.removeListener(listener)
        super.onDestroy()
    }

    private fun refresh() {
        val all = services.transfers.snapshot()
        val active = all.filter { !it.isFinished }
        if (active.isEmpty()) {
            releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            // The result of the last job stays visible as an ordinary notification until the user swipes it away.
            all.lastOrNull { it.state == TransferState.DONE || it.state == TransferState.FAILED }?.let { manager.notify(RESULT_ID, result(it)) }
            stopSelf()
        } else manager.notify(NOTIFICATION_ID, build(active))
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, PersonalServerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun build(active: List<TransferStatus>): Notification {
        val first = active.firstOrNull()
        val text = if (first == null) "Working…" else TransferText.describe(first) + if (active.size > 1) " (+${active.size - 1} more)" else ""
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_files)
            .setContentTitle("Personal Server")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(contentIntent())
            .addAction(0, "Cancel", PendingIntent.getService(this, 1, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        if (first != null && first.totalBytes > 0) b.setProgress(100, (first.fraction * 100).toInt(), false) else b.setProgress(0, 0, true)
        return b.build()
    }

    private fun result(s: TransferStatus): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_files)
        .setContentTitle("Personal Server")
        .setContentText(TransferText.describe(s))
        .setContentIntent(contentIntent())
        .setAutoCancel(true)
        .build()

    companion object {
        private const val CHANNEL = "transfers"
        private const val NOTIFICATION_ID = 41
        private const val RESULT_ID = 42
        private const val ACTION_CANCEL = "com.personalserver.app.action.CANCEL_TRANSFERS"

        /** Call right after a job was submitted, while the app is visible (Android 14 and newer only allow starting it then). */
        fun start(context: Context) {
            try { ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java)) } catch (_: Exception) {
                // Not allowed to start now (for example the app went to the background): the job still runs while the process lives.
            }
        }
    }
}
