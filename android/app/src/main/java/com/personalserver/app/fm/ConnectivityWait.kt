package com.personalserver.app.fm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.personalserver.app.storage.CancelToken
import com.personalserver.app.storage.NetworkWait
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's real answer to "is the internet back?": a validated default network (Android has checked that it really reaches the internet,
 * not just a Wi-Fi sign with no connection behind it). [await] sleeps until the system reports one, so a copy that lost its connection
 * continues the moment Wi-Fi or mobile data returns instead of polling.
 */
class ConnectivityWait(context: Context) : NetworkWait {
    private val app = context.applicationContext
    private val cm: ConnectivityManager? = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    fun isOnline(): Boolean = try {
        val c = cm?.getNetworkCapabilities(cm.activeNetwork)
        c != null && usable(c)
    } catch (_: Exception) { true }   // if the question itself fails, do not hold a transfer back: let it try

    /** True on a connection that may cost money or is limited (mobile data, a hotspot). False when that cannot be told. */
    fun isMetered(): Boolean = try { cm?.isActiveNetworkMetered == true } catch (_: Exception) { false }

    override fun await(maxMs: Long, cancel: CancelToken?): Boolean {
        if (isOnline()) return true
        val manager = cm ?: return true
        val latch = CountDownLatch(1)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { if (usable(caps)) latch.countDown() }
        }
        val registered = try { manager.registerDefaultNetworkCallback(callback); true } catch (_: Exception) { false }
        try {
            val end = SystemClock.elapsedRealtime() + maxMs
            while (true) {
                if (cancel?.cancelled == true) return false
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0) return isOnline()
                if (registered) { if (latch.await(minOf(left, 500L), TimeUnit.MILLISECONDS)) return true }
                else { Thread.sleep(minOf(left, 500L)); if (isOnline()) return true }
            }
        } finally {
            if (registered) try { manager.unregisterNetworkCallback(callback) } catch (_: Exception) { }
        }
    }

    private fun usable(c: NetworkCapabilities) =
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
