package com.personalserver.app.hub

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.personalserver.app.fm.AppServices
import com.personalserver.app.fm.LocalNetwork
import java.util.concurrent.TimeUnit

/**
 * Background Common Storage safety net: every 15 minutes (the least Android allows), on Wi-Fi, with the paired devices that are reachable at
 * that moment. Changes are normally passed on at once by a notice from the device that made them (see [Notice]); this only catches what
 * a notice missed, such as a device that was off. It runs only when Sync is set to "All the time". It never uses mobile data: paired phones
 * can only be reached on a shared local network anyway.
 */
class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val services = AppServices.get(applicationContext)
        if (!LocalNetwork.granted(applicationContext)) return Result.success()
        val hub = services.ensureHub()
        if (!hub.keepsSyncing || hub.commonStorage == null) return Result.success()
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

    /** Schedules the periodic safety net when Common Storage is on, has a device to sync with and Sync is "All the time"; cancels it otherwise. */
    fun update(context: Context, hub: DeviceHub) {
        val work = WorkManager.getInstance(context)
        if (hub.keepsSyncing) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        } else work.cancelUniqueWork(NAME)
    }
}
