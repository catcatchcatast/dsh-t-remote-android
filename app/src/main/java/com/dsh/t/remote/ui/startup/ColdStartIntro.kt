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

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.connectbot.R
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

private val IntroBlack = Color(0xFF090B0B)
private val IntroWhite = Color(0xFFF2F0E8)
private val SignalYellow = Color(0xFFF3E928)

private const val LOADING_DURATION_MILLIS = 1_250f
private const val COMPLETED_HOLD_DURATION_MILLIS = 100f
private const val YELLOW_WIPE_DURATION_MILLIS = 500f
private const val FULL_YELLOW_HOLD_DURATION_MILLIS = 100f
private const val REVEAL_DURATION_MILLIS = 250f

internal data class IntroVisualState(
    val loadingProgress: Float,
    val yellowWipeProgress: Float,
    val yellowAlpha: Float,
    val loadingLayerAlpha: Float,
)

@Singleton
class ColdStartIntroCoordinator @Inject constructor() {
    private var startedAtMillis: Long? = null
    private var finished = false

    @Synchronized
    fun startOrResume(nowMillis: Long): Long {
        val existing = startedAtMillis
        if (existing != null) return existing
        startedAtMillis = nowMillis
        return nowMillis
    }

    @Synchronized
    fun shouldShow(): Boolean = !finished

    @Synchronized
    fun finish() {
        finished = true
    }

    companion object {
        const val DURATION_MILLIS = 2_200
    }
}

@Composable
fun ColdStartIntroHost(
    coordinator: ColdStartIntroCoordinator,
    modifier: Modifier = Modifier,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    val currentNowMillis by rememberUpdatedState(nowMillis)
    var visible by remember { mutableStateOf(coordinator.shouldShow()) }
    if (!visible) return

    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        // Start the process-scoped timeline only after Compose has produced its first frame.
        // This keeps the Android launch preview from consuming the custom intro duration.
        withFrameNanos { }
        val startedAt = coordinator.startOrResume(currentNowMillis())
        do {
            progress = introProgress(
                startedAtMillis = startedAt,
                nowMillis = currentNowMillis(),
            )
            if (progress < 1f) withFrameNanos { }
        } while (progress < 1f)

        if (coordinator.shouldShow()) {
            coordinator.finish()
        }
        visible = false
    }

    BackHandler(enabled = true) {}
    ColdStartIntro(
        progress = progress,
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent()
                }
            }
            .clearAndSetSemantics {},
    )
}

internal fun introProgress(startedAtMillis: Long, nowMillis: Long): Float = ((nowMillis - startedAtMillis).coerceAtLeast(0L).toFloat() / ColdStartIntroCoordinator.DURATION_MILLIS)
    .coerceIn(0f, 1f)

internal fun introVisualState(progress: Float): IntroVisualState {
    val elapsedMillis = progress.coerceIn(0f, 1f) * ColdStartIntroCoordinator.DURATION_MILLIS
    val wipeStartsAt = LOADING_DURATION_MILLIS + COMPLETED_HOLD_DURATION_MILLIS
    val wipeEndsAt = wipeStartsAt + YELLOW_WIPE_DURATION_MILLIS
    val revealStartsAt = wipeEndsAt + FULL_YELLOW_HOLD_DURATION_MILLIS

    val loadingProgress = phaseProgress(
        elapsedMillis = elapsedMillis,
        startsAtMillis = 0f,
        durationMillis = LOADING_DURATION_MILLIS,
    )
    val yellowWipeProgress = smoothStep(
        phaseProgress(
            elapsedMillis = elapsedMillis,
            startsAtMillis = wipeStartsAt,
            durationMillis = YELLOW_WIPE_DURATION_MILLIS,
        ),
    )
    val yellowAlpha = when {
        elapsedMillis < wipeStartsAt -> 0f

        elapsedMillis < revealStartsAt -> 1f

        else -> 1f - smoothStep(
            phaseProgress(
                elapsedMillis = elapsedMillis,
                startsAtMillis = revealStartsAt,
                durationMillis = REVEAL_DURATION_MILLIS,
            ),
        )
    }

    return IntroVisualState(
        loadingProgress = loadingProgress,
        yellowWipeProgress = yellowWipeProgress,
        yellowAlpha = yellowAlpha.coerceIn(0f, 1f),
        // The loading artwork is removed only once the opaque yellow screen fully covers it.
        // Its removal therefore cannot flash, and the final yellow fade reveals the live app.
        loadingLayerAlpha = if (elapsedMillis < revealStartsAt) 1f else 0f,
    )
}

private fun phaseProgress(
    elapsedMillis: Float,
    startsAtMillis: Float,
    durationMillis: Float,
): Float = ((elapsedMillis - startsAtMillis) / durationMillis).coerceIn(0f, 1f)

private fun smoothStep(progress: Float): Float {
    val clamped = progress.coerceIn(0f, 1f)
    return clamped * clamped * (3f - 2f * clamped)
}

@Composable
internal fun ColdStartIntro(progress: Float, modifier: Modifier = Modifier) {
    val visualState = introVisualState(progress)
    val markAlpha = ((visualState.loadingProgress - 0.22f) / 0.18f).coerceIn(0f, 0.68f)

    Box(modifier) {
        if (visualState.loadingLayerAlpha > 0f) {
            Box(Modifier.fillMaxSize().background(IntroBlack).alpha(visualState.loadingLayerAlpha)) {
                Canvas(Modifier.fillMaxSize()) {
                    val grid = IntroWhite.copy(alpha = 0.055f)
                    val step = size.minDimension / 9f
                    var x = step
                    while (x < size.width) {
                        drawLine(grid, start = Offset(x, 0f), end = Offset(x, size.height), strokeWidth = 1f)
                        x += step
                    }
                    var y = step
                    while (y < size.height) {
                        drawLine(grid, start = Offset(0f, y), end = Offset(size.width, y), strokeWidth = 1f)
                        y += step
                    }
                    drawRect(
                        color = SignalYellow,
                        topLeft = Offset.Zero,
                        size = Size(6.dp.toPx(), size.height * visualState.loadingProgress),
                    )
                    val railAnchorY = introRailAnchorY(
                        progress = visualState.loadingProgress,
                        heightPx = size.height,
                        topInsetPx = 78.dp.toPx(),
                        bottomInsetPx = 72.dp.toPx(),
                    )
                    drawLine(
                        color = SignalYellow,
                        start = Offset(20.dp.toPx(), railAnchorY - 30.dp.toPx()),
                        end = Offset(20.dp.toPx(), railAnchorY - 20.dp.toPx()),
                        strokeWidth = 2.dp.toPx(),
                    )
                    drawLine(
                        color = IntroWhite.copy(alpha = 0.42f),
                        start = Offset(size.width * 0.22f, size.height * 0.68f),
                        end = Offset(size.width * 0.78f, size.height * 0.68f),
                        strokeWidth = 1.dp.toPx(),
                    )
                    drawIntoCanvas { canvas ->
                        val paint = android.graphics.Paint().apply {
                            color = android.graphics.Color.argb(135, 242, 240, 232)
                            textSize = 9.sp.toPx()
                            typeface = android.graphics.Typeface.MONOSPACE
                            letterSpacing = 0.12f
                        }
                        canvas.nativeCanvas.drawText("REMOTE RUNTIME // MOBILE NODE", 18.dp.toPx(), size.height - 26.dp.toPx(), paint)

                        val percentPaint = android.graphics.Paint().apply {
                            color = android.graphics.Color.argb(255, 243, 233, 40)
                            textSize = 28.sp.toPx()
                            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                        }
                        canvas.nativeCanvas.drawText(
                            "${introPercent(visualState.loadingProgress)}%",
                            20.dp.toPx(),
                            railAnchorY - 2.dp.toPx(),
                            percentPaint,
                        )

                        val updatingPaint = android.graphics.Paint().apply {
                            color = android.graphics.Color.argb(118, 242, 240, 232)
                            textSize = 6.sp.toPx()
                            typeface = android.graphics.Typeface.MONOSPACE
                            letterSpacing = 0.08f
                        }
                        canvas.nativeCanvas.drawText(
                            "Updating...",
                            20.dp.toPx(),
                            railAnchorY + 13.dp.toPx(),
                            updatingPaint,
                        )
                    }
                }

                Column(
                    modifier = Modifier.align(Alignment.Center).offset(y = (-12).dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = ">_",
                        color = IntroWhite,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Black,
                        fontSize = 76.sp,
                        letterSpacing = (-8).sp,
                    )
                    Text(
                        text = stringResource(R.string.dsh_startup_system_label),
                        color = IntroWhite,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        letterSpacing = 2.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.dsh_startup_channel_label),
                        color = IntroWhite.copy(alpha = 0.56f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 8.sp,
                        letterSpacing = 0.8.sp,
                    )
                }

                OrbitCatMark(
                    modifier = Modifier.align(Alignment.Center).offset(y = 108.dp).size(48.dp),
                    alpha = markAlpha,
                )
            }
        }

        if (visualState.yellowWipeProgress > 0f && visualState.yellowAlpha > 0f) {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(
                    color = SignalYellow.copy(alpha = visualState.yellowAlpha),
                    topLeft = Offset.Zero,
                    size = Size(size.width * visualState.yellowWipeProgress, size.height),
                )
            }
        }
    }
}

internal fun introPercent(progress: Float): Int = (progress.coerceIn(0f, 1f) * 100f).roundToInt()

internal fun introRailAnchorY(
    progress: Float,
    heightPx: Float,
    topInsetPx: Float,
    bottomInsetPx: Float,
): Float {
    val safeTop = topInsetPx.coerceAtLeast(0f)
    val safeBottom = (heightPx - bottomInsetPx.coerceAtLeast(0f)).coerceAtLeast(safeTop)
    return (heightPx.coerceAtLeast(0f) * progress.coerceIn(0f, 1f)).coerceIn(safeTop, safeBottom)
}

@Composable
fun OrbitCatMark(
    modifier: Modifier = Modifier,
    alpha: Float = 1f,
) {
    val image = ImageBitmap.imageResource(R.drawable.dsh_orbit_cat_source)
    val warmFilter = remember { ColorFilter.colorMatrix(markColorMatrix(0xF2, 0xF0, 0xE8)) }
    val yellowFilter = remember { ColorFilter.colorMatrix(markColorMatrix(0xF3, 0xE9, 0x28)) }
    Canvas(modifier.alpha(alpha.coerceIn(0f, 1f))) {
        val destination = IntSize(size.width.roundToInt(), size.height.roundToInt())
        drawImage(image, dstSize = destination, colorFilter = warmFilter)
        clipRect(
            left = size.width * 0.56f,
            top = size.height * 0.34f,
            right = size.width * 0.82f,
            bottom = size.height * 0.62f,
        ) {
            drawImage(image, dstSize = destination, colorFilter = yellowFilter)
        }
    }
}

private fun markColorMatrix(red: Int, green: Int, blue: Int): ColorMatrix = ColorMatrix(
    floatArrayOf(
        0f, 0f, 0f, 0f, red.toFloat(),
        0f, 0f, 0f, 0f, green.toFloat(),
        0f, 0f, 0f, 0f, blue.toFloat(),
        -0.39f, -0.39f, -0.39f, 0f, 292f,
    ),
)
