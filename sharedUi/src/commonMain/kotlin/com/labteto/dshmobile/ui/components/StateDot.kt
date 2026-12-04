package com.labteto.dshmobile.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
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
 * PRTS / Rhine angular rotated-diamond status core.
 * [Running] pulses an expanding concentric diamond ring; [Done] uses [DsColors.onlineStatus]
 * (electric cyan in Terminal Dark, cool lab-teal in Rhine Archive Light).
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
    if (state == StateDotState.Running) {
        val transition = rememberInfiniteTransition(label = "stateDiamond")
        val pulse by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "diamondPulse",
        )
        Canvas(modifier = Modifier.size(size)) {
            val coreSide = this.size.minDimension * 0.56f
            val ringScale = 0.72f + pulse * 0.95f
            val ringAlpha = (1f - pulse).coerceIn(0f, 1f) * 0.88f
            drawHalo(color, alpha = 0.20f)
            rotate(45f) {
                val ringSide = coreSide * ringScale
                drawRect(
                    color = color.copy(alpha = ringAlpha),
                    topLeft = Offset((this.size.width - ringSide) / 2f, (this.size.height - ringSide) / 2f),
                    size = Size(ringSide, ringSide),
                    style = Stroke(width = 1.dp.toPx()),
                )
                drawRect(
                    color = colors.accentHover,
                    topLeft = Offset((this.size.width - coreSide) / 2f, (this.size.height - coreSide) / 2f),
                    size = Size(coreSide, coreSide),
                )
            }
        }
    } else {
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
