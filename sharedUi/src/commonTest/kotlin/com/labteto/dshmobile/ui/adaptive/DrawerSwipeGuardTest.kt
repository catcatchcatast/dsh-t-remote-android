package com.labteto.dshmobile.ui.adaptive

import kotlin.test.Test
import kotlin.test.assertEquals

class DrawerSwipeGuardTest {
    private val slop = 24f

    @Test
    fun tapJitterStaysUndecided() {
        assertEquals(DrawerSwipeDecision.UNDECIDED, classifyDrawerSwipe(totalDx = 8f, totalDy = -12f, rtl = false, touchSlop = slop))
        assertEquals(DrawerSwipeDecision.UNDECIDED, classifyDrawerSwipe(totalDx = 18f, totalDy = -20f, rtl = false, touchSlop = slop))
    }

    @Test
    fun upwardAndCurvedUpwardSwipesBlockDrawer() {
        // Pure upward scroll at bottom
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = 0f, totalDy = -25f, rtl = false, touchSlop = slop))
        // Right-handed thumb curving slightly right while swiping up at bottom
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = 22f, totalDy = -60f, rtl = false, touchSlop = slop))
        // Fast single-frame diagonal upward flick (dx exceeds slop, but vertical dominates)
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = 28f, totalDy = -30f, rtl = false, touchSlop = slop))
        // Shallow 35-degree diagonal still too vertical to be an intentional drawer swipe
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = 22f, totalDy = -15f, rtl = false, touchSlop = slop))
    }

    @Test
    fun leftwardSwipeBlocksDrawerInLtr() {
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = -24f, totalDy = 0f, rtl = false, touchSlop = slop))
    }

    @Test
    fun intentionalRightwardSwipeAllowsDrawerInLtr() {
        assertEquals(DrawerSwipeDecision.ALLOW_DRAWER, classifyDrawerSwipe(totalDx = 24f, totalDy = 0f, rtl = false, touchSlop = slop))
        assertEquals(DrawerSwipeDecision.ALLOW_DRAWER, classifyDrawerSwipe(totalDx = 30f, totalDy = -10f, rtl = false, touchSlop = slop))
    }

    @Test
    fun rtlMirrorsOpeningDirection() {
        assertEquals(DrawerSwipeDecision.ALLOW_DRAWER, classifyDrawerSwipe(totalDx = -26f, totalDy = 6f, rtl = true, touchSlop = slop))
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = 26f, totalDy = 0f, rtl = true, touchSlop = slop))
        assertEquals(DrawerSwipeDecision.BLOCK_DRAWER, classifyDrawerSwipe(totalDx = -24f, totalDy = -20f, rtl = true, touchSlop = slop))
    }
}
