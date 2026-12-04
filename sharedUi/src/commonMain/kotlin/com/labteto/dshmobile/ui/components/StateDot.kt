package com.labteto.dshmobile.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DshTheme

/** Harness tool run states. */
enum class StateDotState { Idle, Running, Done, Warning, Error }

/**
 * PRTS / Rhine status indicator.
 * - [Running]: clear rotating sweep arc around a breathing diamond core so live sessions stand out
 *   unmistakably at a glance.
 * - [Warning]: pulsing amber diamond for pending approval/question.
 * - [Done]: [DsColors.onlineStatus] (electric cyan in Terminal Dark, cool lab-teal in Rhine Light).
 * - [Idle]: quiet neutral diamond (never accent/orange).
 */
@Composable
fun StateDot(
    state: StateDotState,
    size: Dp = 8.dp,
) {
    val colors = DsTheme.colors
    val color = when (state) {
        StateDotState.Idle -> colors.labelCaption
        StateDotState.Running -> colors.accent
        StateDotState.Done -> colors.onlineStatus
        StateDotState.Warning -> colors.warn
        StateDotState.Error -> colors.error
    }
    when (state) {
        StateDotState.Running -> {
            val transition = rememberInfiniteTransition(label = "stateRunning")
            val sweepAngle by transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1050, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "runningSweep",
            )
            val pulse by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "runningCorePulse",
            )
            Canvas(modifier = Modifier.size(size)) {
                val dim = this.size.minDimension
                val strokePx = (dim * 0.14f).coerceIn(1.3.dp.toPx(), 2.2.dp.toPx())
                val inset = strokePx / 2f + 0.5.dp.toPx()
                val arcSize = Size(dim - inset * 2f, dim - inset * 2f)
                // Soft background track ring
                drawArc(
                    color = color.copy(alpha = 0.22f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx),
                )
                // High-contrast rotating sweep arc
                drawArc(
                    color = color,
                    startAngle = sweepAngle,
                    sweepAngle = 210f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
                // Breathing diamond core in the center
                val coreSide = dim * (0.30f + pulse * 0.12f)
                rotate(45f) {
                    drawRect(
                        color = colors.accentHover.copy(alpha = 0.72f + pulse * 0.28f),
                        topLeft = Offset((this.size.width - coreSide) / 2f, (this.size.height - coreSide) / 2f),
                        size = Size(coreSide, coreSide),
                    )
                }
            }
        }
        StateDotState.Warning -> {
            val transition = rememberInfiniteTransition(label = "stateWarn")
            val pulse by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "warnPulse",
            )
            Canvas(modifier = Modifier.size(size)) {
                val coreSide = this.size.minDimension * (0.48f + pulse * 0.12f)
                drawHalo(color, alpha = 0.18f + pulse * 0.22f)
                rotate(45f) {
                    drawRect(
                        color = color,
                        topLeft = Offset((this.size.width - coreSide) / 2f, (this.size.height - coreSide) / 2f),
                        size = Size(coreSide, coreSide),
                    )
                }
            }
        }
        else -> {
            Canvas(modifier = Modifier.size(size)) {
                val coreSide = this.size.minDimension * 0.60f
                drawHalo(color, alpha = if (state == StateDotState.Idle) 0.08f else 0.18f)
                rotate(45f) {
                    drawRect(
                        color = color,
                        topLeft = Offset((this.size.width - coreSide) / 2f, (this.size.height - coreSide) / 2f),
                        size = Size(coreSide, coreSide),
                    )
                }
            }
        }
    }
}

/** Soft luminous halo behind the diamond core. */
private fun DrawScope.drawHalo(color: Color, alpha: Float = 0.16f) {
    drawCircle(color.copy(alpha = alpha), radius = this.size.minDimension * 0.56f)
}

@Preview
@Composable
private fun StateDotPreview() {
    DshTheme {
        Row(
            Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StateDot(StateDotState.Idle)
            StateDot(StateDotState.Running, size = 10.dp)
            StateDot(StateDotState.Done)
            StateDot(StateDotState.Warning)
            StateDot(StateDotState.Error)
        }
    }
}
