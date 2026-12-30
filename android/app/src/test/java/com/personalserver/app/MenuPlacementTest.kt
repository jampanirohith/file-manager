package com.personalserver.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPlacementTest {
    private val density = 3 // an xxhdpi phone: 1 dp = 3 px

    private fun dp(v: Int) = v * density

    @Test
    fun theCardStartsBelowTheWholeToolbarNotOverItsIcons() {
        // Status bar 24 dp, toolbar 56 dp tall, button 48 dp tall centred in it (4 dp spare under it).
        val barBottom = dp(24 + 56)
        val anchorBottom = dp(24 + 4 + 48)
        val r = MenuPlacement.place(anchorBottom, barBottom, visibleBottom = dp(780), measuredHeight = dp(400), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        assertTrue("card top ${r.cardTop} must be under the bar bottom $barBottom", r.cardTop >= barBottom)
        assertEquals(barBottom + dp(4), r.cardTop)
        assertEquals(dp(400), r.popupHeight)
    }

    @Test
    fun theOffsetPlacesThePopupSoItsCardLandsOnTheComputedTop() {
        val anchorBottom = dp(100)
        val r = MenuPlacement.place(anchorBottom, dp(110), dp(780), dp(300), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        // popup top (anchor bottom + offset) plus the shadow room above the card is the card top.
        assertEquals(r.cardTop, anchorBottom + r.yOffsetFromAnchorBottom + dp(5))
    }

    @Test
    fun aButtonOutsideAnyToolbarDropsStraightBelowItself() {
        val r = MenuPlacement.place(anchorBottom = dp(200), barBottom = dp(200), visibleBottom = dp(780), measuredHeight = dp(300), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        assertEquals(dp(204), r.cardTop)
    }

    @Test
    fun aShortWindowCapsTheMenuAndNeverFlipsAboveTheButton() {
        // Landscape phone: 360 dp tall, toolbar bottom at 80 dp, tall menu.
        val r = MenuPlacement.place(dp(76), dp(80), visibleBottom = dp(360), measuredHeight = dp(420), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        assertTrue("never above the bar", r.cardTop >= dp(80))
        assertTrue("fits inside the window", dp(76) + r.yOffsetFromAnchorBottom + r.popupHeight <= dp(360) - dp(8))
        assertTrue("scrolls: shorter than its natural height", r.popupHeight < dp(420))
    }

    @Test
    fun aTinyWindowStillShowsAFewRows() {
        val r = MenuPlacement.place(dp(60), dp(64), visibleBottom = dp(200), measuredHeight = dp(420), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        assertEquals(dp(160), r.popupHeight)
    }

    @Test
    fun aMenuThatFitsKeepsItsNaturalHeight() {
        val r = MenuPlacement.place(dp(60), dp(64), dp(800), dp(250), topPad = dp(5), gap = dp(4), margin = dp(8), minHeight = dp(160))
        assertEquals(dp(250), r.popupHeight)
    }
}
