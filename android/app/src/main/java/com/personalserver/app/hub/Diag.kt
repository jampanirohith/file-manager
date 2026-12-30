package com.personalserver.app.hub

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small in-memory notebook of what the Google Drive and paired-device code did and why it failed, shown under Settings → Diagnostics
 * so a person without a computer can copy the real reason. It keeps the last [MAX] lines, holds no file names or file contents, and
 * leaves the phone only if the person shares it. Failures that used to be swallowed (a background task that threw, a sign-in that
 * answered with an error code) are written here.
 */
object Diag {
    private const val MAX = 250
    private val lines = ArrayDeque<String>()
    private val clock = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    /** One line: time, area, text and, when there is one, what was thrown (class and message only, never a stack trace). */
    fun log(area: String, text: String, error: Throwable? = null) {
        val line = buildString {
            append(clock.get()!!.format(Date())).append(' ').append(area).append(": ").append(text)
            if (error != null) append("  [").append(describe(error)).append(']')
        }
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        runCatching { android.util.Log.w("PersonalServer", line) }
    }

    fun lines(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() { synchronized(lines) { lines.clear() } }

    /** "ClassName: message" for the error and, one level down, its cause. */
    fun describe(e: Throwable): String {
        val top = e.javaClass.simpleName + (e.message?.takeIf { it.isNotBlank() }?.let { ": " + it.take(300) } ?: "")
        val cause = e.cause
        return if (cause != null && cause !== e) top + " <- " + cause.javaClass.simpleName + (cause.message?.takeIf { it.isNotBlank() }?.let { ": " + it.take(200) } ?: "") else top
    }
}
