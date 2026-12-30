package com.personalserver.app.util

/**
 * A song that cannot be played (a damaged file, one that was deleted) must not stop the music: the player goes on to the next song. After
 * [limit] failures in a row nothing is playing at all, so it stops trying instead of looping through a queue of broken files. Pure; unit tested.
 */
class ErrorSkips(private val limit: Int = 8) {
    private var failures = 0

    /** Records a failure; true when the player should move on to the next song. */
    fun shouldSkip(hasNext: Boolean): Boolean {
        if (!hasNext) { failures = 0; return false }
        failures++
        return failures <= limit
    }

    /** A song played, or a new queue was started: the count begins again. */
    fun reset() { failures = 0 }
}
