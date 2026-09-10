package com.dsh.t.remote.ui.conversation

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.connectbot.R

private const val CLOCK_REVEAL_MILLIS = 15_000L
private const val SHIMMER_DURATION_MILLIS = 1_800

/** Stable turn-level activity shown from authoritative running state until the turn settles. */
@Composable
fun TurnRunningStatus(
    startedAtMillis: Long?,
    highlightColor: Color,
    modifier: Modifier = Modifier,
) {
    val mountedAt = remember { System.currentTimeMillis() }
    val anchor = startedAtMillis ?: mountedAt
    val elapsedMillis by produceState(
        initialValue = elapsedSince(anchor),
        key1 = anchor,
    ) {
        while (true) {
            value = elapsedSince(anchor)
            delay(1_000L)
        }
    }
    val transition = rememberInfiniteTransition(label = "turn-running")
    val sweep by transition.animateFloat(
        initialValue = -0.6f,
        targetValue = 1.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(SHIMMER_DURATION_MILLIS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "turn-running-sweep",
    )
    var labelWidth by remember { mutableIntStateOf(1) }
    val center = labelWidth * sweep
    val shimmerBrush = Brush.linearGradient(
        colors = listOf(
            highlightColor,
            highlightColor,
            Color(0xFFFFF19A),
            highlightColor,
            highlightColor,
        ),
        start = Offset(center - labelWidth * 0.55f, 0f),
        end = Offset(center + labelWidth * 0.55f, 0f),
        tileMode = TileMode.Clamp,
    )
    Row(
        modifier = modifier
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            text = stringResource(R.string.dsh_turn_running),
            modifier = Modifier.onSizeChanged { labelWidth = it.width.coerceAtLeast(1) },
            style = MaterialTheme.typography.labelLarge.copy(
                brush = shimmerBrush,
                fontWeight = FontWeight.SemiBold,
            ),
        )
        if (elapsedMillis >= CLOCK_REVEAL_MILLIS) {
            Text(
                text = turnDurationLabel(elapsedMillis),
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clearAndSetSemantics { },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun turnDurationLabel(elapsedMillis: Long): String {
    val totalSeconds = elapsedMillis.coerceAtLeast(0L) / 1_000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return if (minutes > 0L) {
        stringResource(R.string.dsh_turn_running_minutes, minutes, seconds)
    } else {
        stringResource(R.string.dsh_turn_running_seconds, seconds)
    }
}

private fun elapsedSince(anchorMillis: Long): Long = (System.currentTimeMillis() - anchorMillis).coerceAtLeast(0L)
