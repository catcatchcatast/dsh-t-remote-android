package com.dsh.t.remote.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationOverlayStyleTest {
    @Test
    fun backToLatestButtonUsesOpaqueContainer() {
        assertEquals(1f, BackToLatestContainerColor.alpha)
        assertEquals(Color(0xFFF2F2F2), BackToLatestContentColor)
        assertEquals(36.dp, BackToLatestVisualSize)
        assertEquals(48.dp, BackToLatestTouchSize)
        assertEquals(22.dp, BackToLatestIconSize)
    }

    @Test
    fun composerPrimaryActionsUseOpaqueYellow() {
        assertEquals(Color(0xFFFFD400), ComposerActionYellow)
        assertEquals(1f, ComposerActionYellow.alpha)
        assertEquals(32.dp, ComposerPrimaryActionSize)
        assertEquals(48.dp, ComposerPrimaryActionTouchSize)
    }
}
