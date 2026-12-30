package com.personalserver.app.device

import java.util.concurrent.ThreadFactory

/**
 * Threads that serve other devices. Whatever a peer sends (a damaged frame, a connection that drops half way), an error on one of these
 * threads ends that one connection and nothing else; it must never end the app, so the uncaught-exception handler here is silent.
 */
internal object Daemons {
    fun factory(name: String): ThreadFactory = ThreadFactory { r ->
        Thread(r, name).apply { isDaemon = true; setUncaughtExceptionHandler { _, _ -> } }
    }

    fun thread(name: String, body: () -> Unit): Thread = Thread({ try { body() } catch (_: Throwable) { } }, name).apply { isDaemon = true }
}
