package com.personalserver.app.fm

import android.util.Log
import java.util.concurrent.ThreadFactory

/**
 * Thread factory for the file manager's background workers (browsing, thumbnails, Home counts, hub work).
 *
 * An exception that escapes a plain worker thread ends the whole app, with no message. These workers touch storage, MediaStore, the
 * network and other apps' providers, all of which can fail in ways that differ from phone to phone. A job that fails is logged here and
 * its worker carries on; the places that matter also catch their own errors and show the reason (see BrowseScreen.runOp).
 */
object SafeThreads {
    private const val TAG = "PersonalServer"

    fun factory(name: String, priority: Int = Thread.NORM_PRIORITY): ThreadFactory = ThreadFactory { r ->
        Thread(r, name).apply {
            isDaemon = true
            this.priority = priority
            setUncaughtExceptionHandler { t, e -> Log.e(TAG, "Background job failed on ${t.name}", e) }
        }
    }
}
