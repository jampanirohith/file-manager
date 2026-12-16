package com.example.universalviewer

import java.util.concurrent.atomic.AtomicInteger

/**
 * Guards asynchronous work against stale results. Every new request takes the next number; work started for an earlier number
 * (a previous Intent, a screen that has since been destroyed) finds that it is no longer current and drops its result instead of
 * starting a viewer the user no longer expects.
 */
class GenerationToken {
    private val value = AtomicInteger()

    /** Starts a new generation and returns its number. */
    fun next(): Int = value.incrementAndGet()

    fun isCurrent(token: Int): Boolean = value.get() == token

    /** Makes every outstanding number stale (the owner is going away). */
    fun invalidate() { value.incrementAndGet() }
}

/** The short notices shown after a multi-file share. Pure so the wording and limits are tested. */
object RouteNotes {

    /** [total] files arrived, [opened] viewers were started, at most [max] are ever opened at once. Null when nothing needs saying. */
    fun forFiles(total: Int, opened: Int, max: Int): String? = when {
        opened <= 0 -> null
        total > max -> "Opened the first $max of $total files"
        opened > 1 -> "Opened $opened files, each in its own window"
        else -> null
    }

    fun forCollection(shown: Int, total: Int): String? =
        if (total > shown) "Opened the first $shown of $total files" else null
}
