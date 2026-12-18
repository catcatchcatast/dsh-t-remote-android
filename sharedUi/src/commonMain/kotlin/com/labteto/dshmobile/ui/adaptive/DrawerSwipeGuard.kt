package com.labteto.dshmobile.ui.adaptive

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs

internal enum class DrawerSwipeDecision {
    UNDECIDED,
    ALLOW_DRAWER,
    BLOCK_DRAWER,
}

/**
 * Horizontal dominance ratio required for a drag to pass up to [ModalNavigationDrawer]:
 * `openingDx >= |dy| * 2.0` restricts drawer-open drags to within ~26.6° of pure horizontal,
 * preventing curved upward thumb scrolls (especially at the bottom of a chat or over the composer)
 * from accidentally pulling the sidebar out.
 */
internal const val DRAWER_HORIZONTAL_DOMINANCE = 2.0f

/**
 * Evaluate horizontal movement slightly before `ModalNavigationDrawer`'s `1.0 * touchSlop` locks,
 * while waiting for full `1.0 * touchSlop` vertically so slight vertical jitter on taps is ignored.
 */
internal const val DRAWER_HORIZONTAL_DECISION_FRACTION = 0.85f

internal fun classifyDrawerSwipe(
    totalDx: Float,
    totalDy: Float,
    rtl: Boolean,
    touchSlop: Float,
): DrawerSwipeDecision {
    val openingDx = if (rtl) -totalDx else totalDx
    val absDx = abs(totalDx)
    val absDy = abs(totalDy)
    val horizontalDecisionSlop = touchSlop * DRAWER_HORIZONTAL_DECISION_FRACTION
    if (absDx < horizontalDecisionSlop && absDy < touchSlop) {
        return DrawerSwipeDecision.UNDECIDED
    }
    return if (openingDx >= horizontalDecisionSlop && openingDx >= absDy * DRAWER_HORIZONTAL_DOMINANCE) {
        DrawerSwipeDecision.ALLOW_DRAWER
    } else {
        DrawerSwipeDecision.BLOCK_DRAWER
    }
}

/**
 * Placed on the content wrapper directly inside [androidx.compose.material3.ModalNavigationDrawer].
 *
 * Runs on [PointerEventPass.Main] *after* child scrollables (`LazyColumn`, `Composer`, horizontal
 * code blocks, right-edge Details overlay) and *before* the enclosing drawer's full-screen
 * `anchoredDraggable(Horizontal)`. Any vertical, diagonal-vertical, or wrong-way drag that reaches
 * here unconsumed (such as swiping up after hitting the bottom of the transcript or starting over
 * the composer/status strip) is consumed before it can open the sidebar, while intentional
 * horizontal drags in the opening direction pass through untouched with full finger-tracking.
 */
internal fun Modifier.guardModalDrawerVerticalSwipes(
    drawerClosed: Boolean,
    rtl: Boolean,
): Modifier = composed {
    val isClosed by rememberUpdatedState(drawerClosed)
    pointerInput(rtl) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!isClosed) return@awaitEachGesture

            var totalDx = 0f
            var totalDy = 0f
            var decision = DrawerSwipeDecision.UNDECIDED

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.changedToUpIgnoreConsumed() || !change.pressed) break

                if (change.isConsumed) {
                    // A deeper child (e.g. LazyColumn vertical scroll or Details edge swipe)
                    // claimed this gesture; keep blocking any late unconsumed tail events so the
                    // drawer never wakes up mid-scroll when hitting the bottom edge.
                    if (decision == DrawerSwipeDecision.UNDECIDED) {
                        decision = DrawerSwipeDecision.BLOCK_DRAWER
                    }
                    continue
                }

                val delta = change.positionChange()
                totalDx += delta.x
                totalDy += delta.y

                if (decision == DrawerSwipeDecision.UNDECIDED) {
                    decision = classifyDrawerSwipe(totalDx, totalDy, rtl, slop)
                }

                if (decision == DrawerSwipeDecision.BLOCK_DRAWER) {
                    change.consume()
                }
            }
        }
    }
}
