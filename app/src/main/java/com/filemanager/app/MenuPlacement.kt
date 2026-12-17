package com.filemanager.app

/**
 * Where the overflow menu goes, as plain arithmetic (all values in pixels, screen coordinates, y down).
 *
 * The rule is simple and is the whole point of this class: the menu card starts *below the toolbar that holds the button*, never over it,
 * so the icons beside the three dots stay visible and tappable while it is open. If the room below is short the card is capped
 * and scrolls; it never flips above the button and never reaches into the system bars.
 */
internal object MenuPlacement {
    class Result(
        /** Vertical offset of the popup window from the bottom edge of the anchor (for showAsDropDown). */
        val yOffsetFromAnchorBottom: Int,
        /** Height of the popup window (card plus the room for its shadow). */
        val popupHeight: Int,
        /** Top of the visible card on screen. */
        val cardTop: Int
    )

    /**
     * @param anchorBottom bottom edge of the three-dot button.
     * @param barBottom bottom edge of the toolbar that holds it (equal to [anchorBottom] when the button is not in a toolbar).
     * @param visibleBottom bottom edge of the usable window (above the gesture / navigation bar).
     * @param measuredHeight the popup's natural height, shadow room included.
     * @param topPad room above the card inside the popup (for the shadow).
     * @param gap space between the toolbar and the card.
     * @param margin room kept free at the bottom of the window.
     * @param minHeight the smallest the popup is ever made, so a tiny window still shows a few rows.
     */
    fun place(
        anchorBottom: Int,
        barBottom: Int,
        visibleBottom: Int,
        measuredHeight: Int,
        topPad: Int,
        gap: Int,
        margin: Int,
        minHeight: Int
    ): Result {
        val belowBar = maxOf(barBottom, anchorBottom)
        val cardTop = belowBar + gap
        val popupTop = cardTop - topPad
        val room = visibleBottom - popupTop - margin
        val height = minOf(measuredHeight, maxOf(room, minHeight))
        return Result(popupTop - anchorBottom, height, cardTop)
    }
}
