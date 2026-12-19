package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import com.labteto.dshmobile.ui.components.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.labteto.dshmobile.core.session.*
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.PrtsInvertedTag
import com.labteto.dshmobile.ui.components.PrtsLaserProgressBar
import com.labteto.dshmobile.ui.components.StateDot
import com.labteto.dshmobile.ui.components.StateDotState
import com.labteto.dshmobile.ui.components.formatDurationMs
import com.labteto.dshmobile.ui.components.localizedCount
import com.labteto.dshmobile.ui.components.prtsCornerTriangle
import com.labteto.dshmobile.ui.components.prtsTopCatchlight
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chat_context_title
import com.labteto.dshmobile.shared.resources.chat_process_title
import com.labteto.dshmobile.shared.resources.chat_tool_group_count
import com.labteto.dshmobile.shared.resources.chat_tool_group_failed
import com.labteto.dshmobile.shared.resources.jobs_running
import com.labteto.dshmobile.shared.resources.trajectory_step_count

sealed interface TranscriptRow {
    val seq: Long
    data class Message(val node: ChatNode) : TranscriptRow { override val seq get() = node.seq }
    /**
     * Adjacent tool calls. [grouped] false is one call shown as its own row rather than behind a
     * "Tool calls" header, which is what the Detailed and Fully expanded levels do (see
     * [applyStepGrouping]).
     */
    data class Tools(val calls: List<ToolCallNode>, val grouped: Boolean = true) : TranscriptRow {
        override val seq get() = calls.first().seq
    }
    data class Context(val nodes: List<ChatNode>) : TranscriptRow { override val seq get() = nodes.first().seq }

    /**
     * What a turn did before it answered, folded into one row.
     *
     * The prompt stays visible above this and the reply below it; the reasoning panels and tool
     * groups in between are one tap away instead of a wall of collapsed headers. See
     * [foldProcessRows] for exactly what gets folded.
     */
    data class Process(val rows: List<TranscriptRow>, val steps: Int) : TranscriptRow {
        override val seq get() = rows.first().seq
    }

    /** A promoted `dsh-genui-a2ui` surface card rendered inline or at the tail of its turn. */
    data class A2ui(val payload: A2uiSurfacePayload, val autoExpand: Boolean = false) : TranscriptRow {
        override val seq get() = payload.seq
    }

    /**
     * Consecutive tool/work rows between two text outputs, capped to half the transcript viewport
     * inside a scrollable [WorkScrollBox]. Never absorbs [A2ui] rows.
     */
    data class WorkWindow(val rows: List<TranscriptRow>) : TranscriptRow {
        override val seq get() = rows.first().seq
    }
}

/** Group only adjacent renderable calls; a visible message/disclosure is a boundary. */
fun groupToolRows(nodes: List<ChatNode>): List<TranscriptRow> {
    val rows = mutableListOf<TranscriptRow>()
    val calls = mutableListOf<ToolCallNode>()
    fun flush() { if (calls.isNotEmpty()) { rows.add(TranscriptRow.Tools(calls.toList())); calls.clear() } }
    val contexts = mutableListOf<ChatNode>()
    fun flushContext() { if (contexts.isNotEmpty()) { rows.add(TranscriptRow.Context(contexts.toList())); contexts.clear() } }
    nodes.forEach {
        val isContext = (it is UserMessageNode && it.isInjectedContext && it.sourceKind != REWIND_SOURCE_KIND) ||
            (it is OtherNode && it.type in setOf("system/message", "request/context"))
        when {
            it is ToolCallNode -> { flushContext(); calls.add(it) }
            isContext -> { flush(); contexts.add(it) }
            else -> { flush(); flushContext(); rows.add(TranscriptRow.Message(it)) }
        }
    }
    flushContext()
    flush()
    return rows
}

/**
 * Take tool calls out of their groups where the level says they are not grouped.
 *
 * [StepGrouping.Collapsed] keeps every group. [StepGrouping.None] shows every call as its own row.
 * [StepGrouping.History] ungroups only the turn that is still running, the way the web client
 * keeps the live turn flat and folds it into a group once it is over.
 *
 * Each call becomes its own list row, which is also what keeps a long flat turn lazy: a group is a
 * single list item that composes all its calls at once.
 */
fun applyStepGrouping(
    rows: List<TranscriptRow>,
    grouping: StepGrouping,
    turnStarts: List<Long>,
    running: Boolean,
): List<TranscriptRow> {
    if (grouping == StepGrouping.Collapsed || rows.isEmpty()) return rows
    val liveTurn = if (grouping == StepGrouping.History && running) turnIndexOf(rows.last().seq, turnStarts) else -1
    if (grouping == StepGrouping.History && liveTurn < 0) return rows
    return rows.flatMap { row ->
        val flat = row is TranscriptRow.Tools && row.grouped &&
            (grouping == StepGrouping.None || turnIndexOf(row.seq, turnStarts) == liveTurn)
        if (flat) (row as TranscriptRow.Tools).calls.map { TranscriptRow.Tools(listOf(it), grouped = false) } else listOf(row)
    }
}

/**
 * What a running group is on, for the header: the verb and subject of its newest call that has no
 * result yet, the way a row names it (`Bash · npm test`). Null when every call has settled.
 */
fun liveGroupDetail(calls: List<ToolCallNode>, settledCallIds: Set<String>, cwd: String?): String? {
    val call = calls.lastOrNull { it.callId !in settledCallIds } ?: return null
    val row = toolRowModel(call.name, call.arguments, cwd)
    return listOfNotNull(row.title, row.summary).joinToString(" · ")
}

/**
 * Fold the work a turn did before it answered into one [TranscriptRow.Process].
 *
 * Collapsed, a step still costs a row. A turn that thinks, reads four files, thinks again and then
 * answers therefore leaves a stack of collapsed headers between the prompt and the reply — folded
 * ones, but on a phone that stack still fills the screen. Everything between the turn's prompt and
 * the message the turn settled on belongs to one row instead: prompt, folded process, answer.
 *
 * [turnStarts] is the session's `turn/start` sequences, ascending. They are read from the unfiltered
 * nodes because a turn start draws no row of its own, so the rows alone cannot say where a turn
 * begins.
 *
 * Two turns are left alone on purpose. A turn with no settled reply has nothing to fold against. And
 * the last turn is skipped while [running], because its steps are happening in front of the reader
 * rather than behind an answer.
 */
fun foldProcessRows(
    rows: List<TranscriptRow>,
    turnStarts: List<Long>,
    running: Boolean = false,
): List<TranscriptRow> {
    if (rows.isEmpty() || turnStarts.isEmpty()) return rows
    val folded = mutableListOf<TranscriptRow>()
    var index = 0
    while (index < rows.size) {
        val turn = turnIndexOf(rows[index].seq, turnStarts)
        var end = index + 1
        while (end < rows.size && turnIndexOf(rows[end].seq, turnStarts) == turn) end++
        val slice = rows.subList(index, end)
        val isLast = end >= rows.size
        folded += if (turn < 0 || (running && isLast)) slice else foldTurnProcess(slice)
        index = end
    }
    return folded
}

/** Which turn a sequence belongs to, or -1 for events before the first `turn/start`. */
private fun turnIndexOf(seq: Long, turnStarts: List<Long>): Int {
    var low = 0
    var high = turnStarts.size - 1
    var found = -1
    while (low <= high) {
        val mid = (low + high) / 2
        if (turnStarts[mid] <= seq) { found = mid; low = mid + 1 } else high = mid - 1
    }
    return found
}

/** One turn's rows, with the stretch between its prompt and its answer folded. */
private fun foldTurnProcess(rows: List<TranscriptRow>): List<TranscriptRow> {
    val promptIndex = rows.indexOfFirst { row ->
        val node = (row as? TranscriptRow.Message)?.node
        node is UserMessageNode && !node.isInjectedContext && !node.isRewindMarker
    }
    if (promptIndex < 0) return rows
    // The last message with text is the answer; anything the turn wrote earlier was narration on the
    // way to it, which is exactly what the fold is for.
    val answerIndex = rows.indexOfLast { row ->
        val node = (row as? TranscriptRow.Message)?.node
        node is AssistantMessageNode && !node.streaming && node.plainText.isNotBlank()
    }
    if (answerIndex <= promptIndex) return rows
    val folded = mutableListOf<TranscriptRow>()
    folded += rows.subList(0, promptIndex + 1)
    var run = mutableListOf<TranscriptRow>()
    fun flush() {
        if (run.isEmpty()) return
        folded += if (run.size > 1) {
            val steps = run.sumOf { if (it is TranscriptRow.Tools) it.calls.size else 1 }
            TranscriptRow.Process(run.toList(), steps)
        } else {
            run.first()
        }
        run = mutableListOf()
    }
    for (index in promptIndex + 1 until answerIndex) {
        val row = rows[index]
        // Injected context is its own disclosure with its own header. Burying it inside the fold
        // would hide a control the reader may want on its own.
        //
        // A user message is never a step either. Steering lands inside the running turn, not in a
        // turn of its own, so a reader who corrected the agent halfway would find their own words
        // folded away, and the history sheet's jump to them would land on nothing. The fold splits
        // around it instead: what led up to the correction, the correction, what followed it.
        //
        // Nor is a command the reader ran. It is their action, told as its own line; folded into
        // the process it would sit among the agent's steps, which is what the line is there to
        // tell apart. Picking a permission while a turn runs lands it inside that turn.
        val keep = row is TranscriptRow.Context ||
            (row as? TranscriptRow.Message)?.node.let { it is UserMessageNode || (it is CommandNode && it.isRun) }
        if (keep) { flush(); folded += row } else run += row
    }
    flush()
    folded += rows[answerIndex]
    // Also fold any trailing contiguous work steps after an intermediate narration/answer
    // (for example, a turn that emitted text then ran several thinking+tool steps before stopping).
    for (index in answerIndex + 1 until rows.size) {
        val row = rows[index]
        val isWork = row is TranscriptRow.Tools ||
            ((row as? TranscriptRow.Message)?.node as? AssistantMessageNode)?.let { !it.streaming && it.plainText.isBlank() } == true
        if (isWork) {
            run += row
        } else {
            flush()
            folded += row
        }
    }
    flush()
    return folded
}

/** A [TranscriptRow.Tools]: behind its group header, or, when the level ungroups it, the bare call. */
@Composable
internal fun ToolsRowContent(row: TranscriptRow.Tools, context: ChatNodeContext) {
    if (row.grouped) {
        ToolGroupRow(row.calls, context)
    } else {
        WorkScrollBox(
            autoFollowBottom = false,
            framedWhenScrollable = true,
            fadeColor = DsTheme.colors.bgLayer1,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                row.calls.forEach { call ->
                    key(call.callId) { ToolCallRow(call, context) }
                }
            }
        }
    }
}

@Composable
internal fun ToolGroupRow(calls: List<ToolCallNode>, context: ChatNodeContext) {
    var expanded by remember(calls.first().callId) { mutableStateOf(false) }
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val results = context.nodes.filterIsInstance<ToolResultNode>().associateBy { it.callId }
    val failed = calls.count { callFailed(it, results[it.callId]) }
    val running = context.running && calls.any { it.callId !in results }
    val starts = calls.mapNotNull { context.eventTimes[it.seq] }
    val ends = calls.mapNotNull { results[it.callId]?.let { r -> context.eventTimes[r.seq] } }
    val elapsed = if (starts.isNotEmpty() && ends.isNotEmpty()) (ends.max() - starts.min()).coerceAtLeast(0) else null
    Column(
        Modifier
            .fillMaxWidth()
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, if (running) colors.accentBorder else colors.borderL1, DsShapes.block),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 24.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                FeatherIcons.ChevronRight,
                null,
                Modifier.size(12.dp).graphicsLayer { rotationZ = if (expanded) 90f else 0f },
                tint = if (running) colors.accent else colors.labelTertiary,
            )
            if (running) {
                StateDot(StateDotState.Running, size = 5.dp)
            } else {
                Icon(
                    FeatherIcons.Terminal,
                    null,
                    Modifier.size(13.dp),
                    tint = colors.labelTertiary,
                )
            }
            Text(
                stringResource(Res.string.chat_tool_group_count, localizedCount(calls.size)),
                style = DsType.caption11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                color = colors.labelSecondary,
            )
            if (failed > 0) {
                Text(
                    stringResource(Res.string.chat_tool_group_failed, localizedCount(failed)),
                    style = DsType.caption11,
                    color = colors.error,
                )
            }
            val detail = if (running && context.presentation.policy.liveProcessDetail) {
                liveGroupDetail(calls, results.keys, context.cwd)
            } else null
            if (detail != null) {
                Text(
                    technicalDisplay(detail),
                    Modifier.weight(1f),
                    style = DsType.caption11.copy(fontFamily = FontFamily.Monospace),
                    color = colors.labelTertiary,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Text(
                if (running) stringResource(Res.string.jobs_running) else elapsed?.let(::formatDurationMs).orEmpty(),
                style = DsType.caption11.copy(fontFamily = FontFamily.Monospace),
                color = if (running) colors.accent else colors.labelCaption,
            )
        }
        if (running) {
            PrtsLaserProgressBar()
        }
        if (expanded) {
            WorkScrollBox(
                autoFollowBottom = running,
                framedWhenScrollable = false,
                fadeColor = colors.bgLayer1,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            drawLine(colors.borderL1, Offset(12.dp.toPx(), 0f), Offset(12.dp.toPx(), size.height), strokeWidth = 1.dp.toPx())
                        }
                        .padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    calls.forEach { call -> key(call.callId) { ToolCallRow(call, context, compact = true) } }
                }
            }
        }
    }
}

@Composable
fun ContextGroupRow(nodes: List<ChatNode>, context: ChatNodeContext) {
    var expanded by remember(nodes.first().seq) { mutableStateOf(false) }
    val colors = DsTheme.colors
    Column(Modifier.fillMaxWidth().clip(DsShapes.block).background(colors.bgLayer1)
        .border(1.dp, colors.borderL1, DsShapes.block)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 24.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                FeatherIcons.ChevronRight,
                null,
                Modifier.size(12.dp).graphicsLayer { rotationZ = if (expanded) 90f else 0f },
                tint = colors.labelTertiary,
            )
            Icon(FeatherIcons.Layers, null, Modifier.size(13.dp), tint = colors.labelTertiary)
            Text(
                stringResource(Res.string.chat_context_title) + " · " + nodes.size,
                style = DsType.caption11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                color = colors.labelSecondary,
            )
            Spacer(Modifier.weight(1f))
        }
        if (expanded) {
            WorkScrollBox(
                autoFollowBottom = false,
                framedWhenScrollable = false,
                fadeColor = colors.bgLayer1,
            ) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    nodes.forEach { key(it.seq) { ChatNodeItem(it, context) } }
                }
            }
        }
    }
}

/**
 * The folded steps of one turn.
 *
 * Deliberately the same shape as the two disclosures above — a 36dp header on `bgLayer1` with a
 * chevron — because it is the same gesture at a larger granularity: expand to see what happened.
 */
@Composable
internal fun ProcessRow(row: TranscriptRow.Process, context: ChatNodeContext) {
    var expanded by remember(row.seq) { mutableStateOf(false) }
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    Column(
        Modifier
            .fillMaxWidth()
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, colors.borderL2, DsShapes.block)
            .prtsTopCatchlight(isDark)
            .prtsCornerTriangle(colors.accent.copy(alpha = 0.7f), size = 5.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 26.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                FeatherIcons.ChevronRight,
                null,
                Modifier.size(12.dp).graphicsLayer { rotationZ = if (expanded) 90f else 0f },
                tint = colors.accent,
            )
            PrtsInvertedTag("TRACE")
            Text(
                stringResource(Res.string.chat_process_title) + " · " +
                    pluralStringResource(Res.plurals.trajectory_step_count, row.steps, localizedCount(row.steps)),
                style = DsType.caption11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                color = colors.labelPrimary,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = row.steps.toString().padStart(2, '0'),
                style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp),
                color = colors.labelDimmed,
            )
        }
        if (expanded) {
            WorkScrollBox(
                autoFollowBottom = false,
                framedWhenScrollable = false,
                fadeColor = colors.bgLayer1,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            drawLine(colors.borderL2, Offset(14.dp.toPx(), 0f), Offset(14.dp.toPx(), size.height), strokeWidth = 1.dp.toPx())
                        }
                        .padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    row.rows.forEachIndexed { idx, step ->
                        key(step.seq) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = (idx + 1).toString().padStart(2, '0'),
                                    style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                                    color = colors.labelDimmed,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                                Box(Modifier.weight(1f)) {
                                    when (step) {
                                        is TranscriptRow.Message -> ChatNodeItem(node = step.node, context = context)
                                        is TranscriptRow.Tools -> ToolsRowContent(step, context)
                                        is TranscriptRow.Context -> ContextGroupRow(nodes = step.nodes, context = context)
                                        is TranscriptRow.Process -> Unit
                                        is TranscriptRow.A2ui -> A2uiRowContent(step)
                                        is TranscriptRow.WorkWindow -> WorkWindowRow(step, context)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
