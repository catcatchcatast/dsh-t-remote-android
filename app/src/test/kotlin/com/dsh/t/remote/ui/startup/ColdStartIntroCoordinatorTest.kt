/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.ui.startup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColdStartIntroCoordinatorTest {
    @Test
    fun activityRecreationResumesTheSameProcessIntro() {
        val coordinator = ColdStartIntroCoordinator()

        assertTrue(coordinator.shouldShow())
        assertEquals(1_000L, coordinator.startOrResume(1_000L))
        assertEquals(1_000L, coordinator.startOrResume(1_500L))
    }

    @Test
    fun completedIntroDoesNotReplayInTheSameProcess() {
        val coordinator = ColdStartIntroCoordinator()

        coordinator.startOrResume(1_000L)
        coordinator.finish()

        assertFalse(coordinator.shouldShow())
        assertEquals(1_000L, coordinator.startOrResume(5_000L))
    }

    @Test
    fun progressUsesElapsedWallClockTime() {
        assertEquals(0f, introProgress(startedAtMillis = 1_000L, nowMillis = 900L))
        assertEquals(0.5f, introProgress(startedAtMillis = 1_000L, nowMillis = 2_100L))
        assertEquals(1f, introProgress(startedAtMillis = 1_000L, nowMillis = 3_200L))
        assertEquals(1f, introProgress(startedAtMillis = 1_000L, nowMillis = 4_000L))
    }

    @Test
    fun percentageMatchesTheDisplayedProgress() {
        assertEquals(0, introPercent(-0.1f))
        assertEquals(41, introPercent(0.414f))
        assertEquals(92, introPercent(0.916f))
        assertEquals(100, introPercent(1.2f))
    }

    @Test
    fun percentageFollowsTheRailWhileStayingInsideSafeBounds() {
        assertEquals(80f, introRailAnchorY(0f, 1_000f, 80f, 100f))
        assertEquals(410f, introRailAnchorY(0.41f, 1_000f, 80f, 100f))
        assertEquals(900f, introRailAnchorY(0.92f, 1_000f, 80f, 100f))
        assertEquals(900f, introRailAnchorY(1f, 1_000f, 80f, 100f))
    }

    @Test
    fun loadingFinishesBeforeTheYellowWipeStarts() {
        val loading = introVisualState(atMillis(625))
        assertEquals(0.5f, loading.loadingProgress, 0.001f)
        assertEquals(0f, loading.yellowWipeProgress, 0.001f)

        val completedHold = introVisualState(atMillis(1_300))
        assertEquals(1f, completedHold.loadingProgress, 0.001f)
        assertEquals(0f, completedHold.yellowWipeProgress, 0.001f)
        assertEquals(1f, completedHold.loadingLayerAlpha, 0.001f)
    }

    @Test
    fun yellowWipeExpandsFromLeftToRightAfterLoading() {
        val halfWipe = introVisualState(atMillis(1_600))

        assertEquals(1f, halfWipe.loadingProgress, 0.001f)
        assertEquals(0.5f, halfWipe.yellowWipeProgress, 0.001f)
        assertEquals(1f, halfWipe.yellowAlpha, 0.001f)
        assertEquals(1f, halfWipe.loadingLayerAlpha, 0.001f)
    }

    @Test
    fun fullYellowScreenFadesToTheAlreadyRunningApp() {
        val fullYellow = introVisualState(atMillis(1_900))
        assertEquals(1f, fullYellow.yellowWipeProgress, 0.001f)
        assertEquals(1f, fullYellow.yellowAlpha, 0.001f)

        val halfReveal = introVisualState(atMillis(2_075))
        assertEquals(1f, halfReveal.yellowWipeProgress, 0.001f)
        assertEquals(0.5f, halfReveal.yellowAlpha, 0.001f)
        assertEquals(0f, halfReveal.loadingLayerAlpha, 0.001f)

        val finished = introVisualState(atMillis(2_200))
        assertEquals(1f, finished.yellowWipeProgress, 0.001f)
        assertEquals(0f, finished.yellowAlpha, 0.001f)
        assertEquals(0f, finished.loadingLayerAlpha, 0.001f)
    }

    private fun atMillis(elapsedMillis: Int): Float = elapsedMillis.toFloat() / ColdStartIntroCoordinator.DURATION_MILLIS
}
