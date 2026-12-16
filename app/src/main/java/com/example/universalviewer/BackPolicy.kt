package com.example.universalviewer

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/**
 * One transient layer that Back dismisses before the viewer itself closes (a bottom sheet, the search bar, a selection ...).
 * [isActive] is evaluated every time Back is pressed, so layers may refer to views that are created lazily.
 */
class BackLayer(val name: String, val isActive: () -> Boolean, val dismiss: () -> Unit)

/** How a viewer leaves the screen. */
enum class CloseMode {
    /** The viewer is the only activity of its task: finish it and drop the task so no empty document card stays in Recents. */
    FINISH_AND_REMOVE_TASK,

    /** The viewer sits on top of another activity of the same task: just finish it and reveal what is below. */
    FINISH
}

/**
 * The single Back / Close contract shared by every viewer.
 *
 * Priority, top first: dialogs (the platform dismisses them before the Activity sees Back) → bottom sheet / menu →
 * search bar → selection → in-viewer navigation (archive folder, PDF link history, web history) → close the viewer.
 *
 * Callers pass their layers in exactly that order. Back is *always* consumed here (the callback is never toggled off), so
 * the system can never fall through to its default behaviour half way through a gesture, and the toolbar's arrow goes
 * through the same dispatcher ([up]) so it behaves identically to the system Back gesture.
 */
object BackPolicy {

    /** The first (top-most) active layer, or null when Back should close the viewer. Pure; unit tested. */
    fun resolve(layers: List<BackLayer>): BackLayer? = layers.firstOrNull { it.isActive() }

    /** Pure: which way a viewer leaves, given whether it is the root of its task. */
    fun closeMode(isTaskRoot: Boolean): CloseMode =
        if (isTaskRoot) CloseMode.FINISH_AND_REMOVE_TASK else CloseMode.FINISH

    /** Registers the one Back callback for [activity]. Call once, in onCreate, after the views the layers refer to exist or can be null-checked. */
    fun install(activity: ComponentActivity, vararg layers: BackLayer) {
        val ordered = layers.toList()
        activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val layer = resolve(ordered)
                if (layer != null) layer.dismiss() else close(activity)
            }
        })
    }

    /** What the toolbar's navigation arrow does: exactly what the system Back gesture does. */
    fun up(activity: ComponentActivity) {
        activity.onBackPressedDispatcher.onBackPressed()
    }

    /** Close the viewer deterministically (see [CloseMode]). */
    fun close(activity: Activity) {
        when (closeMode(activity.isTaskRoot)) {
            CloseMode.FINISH_AND_REMOVE_TASK -> activity.finishAndRemoveTask()
            CloseMode.FINISH -> activity.finish()
        }
    }
}
