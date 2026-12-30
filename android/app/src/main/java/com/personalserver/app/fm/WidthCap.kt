package com.personalserver.app.fm

import android.view.View
import com.personalserver.app.ViewerUtils

/**
 * Keeps a screen's content a readable width on a tablet or a landscape phone. The content is centred in the window and gets side
 * padding instead of stretching edge to edge (a list row 1,100 dp wide is hard to read, and Home's cards looked like banners).
 * Phones are narrower than the cap, so nothing changes there.
 */
object WidthCap {
    const val MAX_DP = 720

    /** The padding to add on each side of content that may be at most [maxPx] wide in a window [windowPx] wide. */
    fun side(windowPx: Int, maxPx: Int): Int = ((windowPx - maxPx) / 2).coerceAtLeast(0)

    /** Applies [side] as extra left and right padding of [content] whenever [host] changes width. */
    fun install(host: View, content: View, maxDp: Int = MAX_DP) {
        val baseLeft = content.paddingLeft
        val baseRight = content.paddingRight
        host.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val side = side(right - left, ViewerUtils.dp(v.context, maxDp))
            if (content.paddingLeft != baseLeft + side || content.paddingRight != baseRight + side) {
                content.setPadding(baseLeft + side, content.paddingTop, baseRight + side, content.paddingBottom)
            }
        }
    }
}
