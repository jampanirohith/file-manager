package com.filemanager.app.hub

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.filemanager.app.fm.AppServices
import com.filemanager.app.fm.LocalNetwork
import java.util.concurrent.TimeUnit

/**
 * Background Common Storage sync: every half hour, on Wi-Fi, with the paired devices that are reachable at that moment (the ones that are
 * "available" or have the app open). It never uses mobile data: paired phones can only be reached on a shared local network anyway.
 */
class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val services = AppServices.get(applicationContext)
        if (!LocalNetwork.granted(applicationContext)) return Result.success()
        val hub = services.ensureHub()
        if (!hub.commonEnabled || hub.syncPeers().isEmpty() || hub.commonStorage == null) return Result.success()
        val directory = services.directory
        directory?.acquire()
        try {
            Thread.sleep(4_000)    // let discovery see who is around
            hub.syncNow()
        } finally { directory?.release() }
        return Result.success()
    }
}

object SyncScheduler {
    private const val NAME = "common-storage-sync"

    /** Schedules the periodic sync when Common Storage is on and has at least one device to sync with; cancels it otherwise. */
    fun update(context: Context, hub: DeviceHub) {
        val work = WorkManager.getInstance(context)
        if (hub.commonEnabled && hub.syncPeers().isNotEmpty()) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        } else work.cancelUniqueWork(NAME)
    }
}
