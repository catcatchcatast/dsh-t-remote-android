package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.core.session.AssistantMessageNode
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme

/**
 * Maximum height of any tool/work block between two text outputs: roughly half of the transcript
 * viewport so two text outputs stay separated by at most half a screen. Provided by [ChatTranscript]
 * from the measured viewport height.
 */
internal val LocalWorkScrollMaxHeight = compositionLocalOf<Dp> { 300.dp }

/**
 * True while rendering inside an enclosing [WorkScrollBox]. Nested tool groups or process rows
 * skip adding a second inner scroll container so the entire work span shares one smooth scrollbox
 * and a single right-edge scrollbar.
 */
internal val LocalInsideWorkScrollBox = compositionLocalOf { false }

/**
 * Whether [row] is an intermediate tool/work step that belongs in a capped [TranscriptRow.WorkWindow]
 * between text outputs.
 *
 * Explicitly excludes [TranscriptRow.A2ui] so A2UI cards always stay top-level transcript items
 * with their own untouched layout and act as hard boundaries around work windows.
 */
internal fun isWorkWindowMember(row: TranscriptRow): Boolean = when (row) {
    is TranscriptRow.Tools -> true
    is TranscriptRow.Process -> true
    is TranscriptRow.Message -> (row.node as? AssistantMessageNode)?.plainText?.isBlank() == true
    is TranscriptRow.A2ui -> false
    is TranscriptRow.Context -> false
    is TranscriptRow.WorkWindow -> true
}

/**
 * Coalesces runs of 2+ consecutive work rows (tool calls, tool groups, folded process blocks, and
 * reasoning-only assistant steps) between text outputs into a single [TranscriptRow.WorkWindow].
 *
 * Runs of length 1 are left unwrapped so single collapsed disclosures keep their exact row type
 * (while their own expanded bodies still cap via [WorkScrollBox]). [TranscriptRow.A2ui] and any
 * user/assistant text message always break a run and stay untouched at the top level.
 */
internal fun coalesceWorkWindows(rows: List<TranscriptRow>): List<TranscriptRow> {
    if (rows.size < 2) return rows
    val out = ArrayList<TranscriptRow>(rows.size)
    val run = ArrayList<TranscriptRow>()
    fun flush() {
        when (run.size) {
            0 -> Unit
            1 -> out.add(run[0])
            else -> out.add(TranscriptRow.WorkWindow(run.toList()))
        }
        run.clear()
    }
    for (row in rows) {
        if (isWorkWindowMember(row)) {
            if (row is TranscriptRow.WorkWindow) {
                run.addAll(row.rows)
            } else {
                run.add(row)
            }
        } else {
            flush()
            out.add(row)
        }
    }
    flush()
    return out
}

/**
 * Bounded vertical scroll container for tool/work blocks.
 *
 * - When content fits within [maxHeight] (`scrollState.maxValue == 0`), renders at natural height
 *   with no extra chrome and leaves vertical scroll gestures disabled so outer [LazyColumn] drags
 *   never stall.
 * - Once content exceeds [maxHeight] (`scrollState.maxValue > 0`), caps height at [maxHeight],
 *   activates vertical scrolling, draws a right-edge scrollbar track + thumb with subtle top/bottom
 *   fade edges, and optionally frames the container ([framedWhenScrollable]).
 */
@Composable
internal fun WorkScrollBox(
    modifier: Modifier = Modifier,
    maxHeight: Dp = LocalWorkScrollMaxHeight.current,
    autoFollowBottom: Boolean = false,
    framedWhenScrollable: Boolean = false,
    fadeColor: Color = DsTheme.colors.bgLayer1,
    content: @Composable () -> Unit,
) {
    // Avoid double nested scrollboxes when a WorkWindow already wraps child ToolGroup/Process rows.
    if (LocalInsideWorkScrollBox.current) {
        Box(modifier = modifier.fillMaxWidth()) {
            content()
        }
        return
    }

    val colors = DsTheme.colors
    val scrollState = rememberScrollState()
    val isScrollable = scrollState.maxValue > 0

    var pinnedToBottom by remember { mutableStateOf(autoFollowBottom) }
    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.isScrollInProgress }.collect { inProgress ->
            if (!inProgress) {
                pinnedToBottom = scrollState.maxValue == 0 || (scrollState.maxValue - scrollState.value) <= 36
            }
        }
    }
    LaunchedEffect(scrollState.maxValue, autoFollowBottom) {
        if (autoFollowBottom && pinnedToBottom && !scrollState.isScrollInProgress && scrollState.maxValue > 0) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    val frameModifier = if (framedWhenScrollable && isScrollable) {
        Modifier
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, colors.borderL1, DsShapes.block)
            .padding(start = 6.dp, top = 4.dp, bottom = 4.dp)
    } else {
        Modifier
    }

    val trackColor = colors.borderL1.copy(alpha = 0.55f)
    val thumbColor = if (scrollState.isScrollInProgress) {
        colors.accent.copy(alpha = 0.9f)
    } else {
        colors.labelTertiary.copy(alpha = 0.72f)
    }

    CompositionLocalProvider(LocalInsideWorkScrollBox provides true) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .then(frameModifier)
                .workScrollbarOverlay(
                    scrollState = scrollState,
                    trackColor = trackColor,
                    thumbColor = thumbColor,
                    fadeColor = fadeColor,
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .verticalScroll(scrollState, enabled = isScrollable)
                    .padding(end = if (isScrollable) 10.dp else 0.dp),
            ) {
                content()
            }
        }
    }
}

private fun Modifier.workScrollbarOverlay(
    scrollState: ScrollState,
    trackColor: Color,
    thumbColor: Color,
    fadeColor: Color,
): Modifier = drawWithContent {
    drawContent()
    val maxVal = scrollState.maxValue
    if (maxVal <= 0 || size.height <= 0f) return@drawWithContent

    // Subtle top/bottom fade masks hint that more work steps lie above or below.
    val fadeHeight = 12.dp.toPx().coerceAtMost(size.height * 0.2f)
    if (scrollState.value > 0) {
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(fadeColor.copy(alpha = 0.85f), Color.Transparent),
                startY = 0f,
                endY = fadeHeight,
            ),
            topLeft = Offset.Zero,
            size = Size(size.width, fadeHeight),
        )
    }
    if (scrollState.value < maxVal) {
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, fadeColor.copy(alpha = 0.85f)),
                startY = size.height - fadeHeight,
                endY = size.height,
            ),
            topLeft = Offset(0f, size.height - fadeHeight),
            size = Size(size.width, fadeHeight),
        )
    }

    // Right-edge scrollbar track and proportional thumb.
    val barWidth = 3.dp.toPx()
    val rightInset = 3.dp.toPx()
    val verticalInset = 6.dp.toPx()
    val trackHeight = (size.height - verticalInset * 2f).coerceAtLeast(0f)
    if (trackHeight <= 0f) return@drawWithContent

    val barLeft = size.width - rightInset - barWidth
    val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

    drawRoundRect(
        color = trackColor,
        topLeft = Offset(barLeft, verticalInset),
        size = Size(barWidth, trackHeight),
        cornerRadius = corner,
    )

    val viewportHeight = size.height
    val contentHeight = viewportHeight + maxVal.toFloat()
    val minThumb = 24.dp.toPx().coerceAtMost(trackHeight)
    val thumbHeight = ((viewportHeight / contentHeight) * trackHeight).coerceIn(minThumb, trackHeight)
    val fraction = (scrollState.value.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
    val thumbTop = verticalInset + fraction * (trackHeight - thumbHeight)

    drawRoundRect(
        color = thumbColor,
        topLeft = Offset(barLeft, thumbTop),
        size = Size(barWidth, thumbHeight),
        cornerRadius = corner,
    )
}

@Composable
internal fun WorkWindowRow(
    row: TranscriptRow.WorkWindow,
    context: ChatNodeContext,
    isLiveTail: Boolean = false,
) {
    WorkScrollBox(
        autoFollowBottom = context.running && isLiveTail,
        framedWhenScrollable = true,
        fadeColor = DsTheme.colors.bgLayer1,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            row.rows.forEach { child ->
                key(child.seq) {
                    when (child) {
                        is TranscriptRow.Message -> ChatNodeItem(node = child.node, context = context)
                        is TranscriptRow.Tools -> ToolsRowContent(child, context)
                        is TranscriptRow.Process -> ProcessRow(child, context)
                        is TranscriptRow.Context -> ContextGroupRow(child.nodes, context)
                        is TranscriptRow.A2ui -> A2uiRowContent(child)
                        is TranscriptRow.WorkWindow -> WorkWindowRow(child, context, isLiveTail = isLiveTail)
                    }
                }
            }
        }
    }
}
