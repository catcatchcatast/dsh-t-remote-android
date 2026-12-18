package com.labteto.dshmobile.ui.screens.main

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.labteto.dshmobile.data.SessionRow
import com.labteto.dshmobile.data.SessionStore
import com.labteto.dshmobile.data.archiveStopDialogFor
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.archived_restore
import com.labteto.dshmobile.shared.resources.chat_status_idle
import com.labteto.dshmobile.shared.resources.chatlist_move_down
import com.labteto.dshmobile.shared.resources.chatlist_move_up
import com.labteto.dshmobile.shared.resources.chatlist_needs_action
import com.labteto.dshmobile.shared.resources.chatlist_restore_failed
import com.labteto.dshmobile.shared.resources.chatlist_session_archive
import com.labteto.dshmobile.shared.resources.chatlist_session_copy_id
import com.labteto.dshmobile.shared.resources.chatlist_session_fork
import com.labteto.dshmobile.shared.resources.chatlist_session_pin
import com.labteto.dshmobile.shared.resources.chatlist_session_rename
import com.labteto.dshmobile.shared.resources.chatlist_session_reorder
import com.labteto.dshmobile.shared.resources.chatlist_session_unpin
import com.labteto.dshmobile.shared.resources.chatlist_subagents
import com.labteto.dshmobile.shared.resources.common_archive
import com.labteto.dshmobile.shared.resources.hold_session_actions
import com.labteto.dshmobile.shared.resources.ink_chat_streaming
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.HoldAction
import com.labteto.dshmobile.ui.components.HoldMenu
import com.labteto.dshmobile.ui.components.PrtsWarnTag
import com.labteto.dshmobile.ui.components.StateDot
import com.labteto.dshmobile.ui.components.StateDotState
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.clickableWithHold
import com.labteto.dshmobile.ui.components.prtsCornerTriangle
import com.labteto.dshmobile.ui.components.relativeTime
import com.labteto.dshmobile.ui.components.rememberCopier
import com.labteto.dshmobile.ui.theme.DsAnimations
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import com.labteto.dshmobile.ui.theme.LocalDrawerCompactDensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * What a row needs to be moved: how to lift it, and the two TalkBack steps. Null on a row that cannot
 * move.
 *
 * [onPickUp] lifts the row where it stands, with no finger on it yet; the row's own drag then moves it.
 */
internal class RowDrag(
    val onPickUp: () -> Unit,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
    val onStep: (Int) -> Boolean,
)

/**
 * One session row: a leading slot, its title, a status line, and how long ago it changed.
 *
 * The leading slot is the mascot for a session that is running or needs the person, and a small idle
 * dot for every other row (see [SessionRowLead]); being [isCurrent] is shown by the row's highlight
 * alone. [depth] indents the row under whatever spawned it, and a row with [childCount] subagents
 * carries a disclosure chevron. [index] drives the cheap arrival stagger — the first few rows rise
 * in, the rest arrive with the list, so scrolling never waits on an animation.
 *
 * A row has no drag handle. One that can be reordered ([drag] non-null) offers "Move session" in its
 * hold menu, which lifts it ([reorder] draws the lift); while it is lifted a drag on the row moves it
 * and a tap on the row lets it go. The same moves are offered to a screen reader as "Move up" and
 * "Move down" custom actions on the row. [blockKey] is the block the row belongs to, which decides
 * whether it dims while something else is held. [archived] rows are the ones in the Archived filter,
 * where the hold menu offers Restore rather than Archive.
 */
@Composable
internal fun SessionRowItem(
    session: SessionRow,
    index: Int,
    isCurrent: Boolean,
    store: SessionStore,
    scope: CoroutineScope,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    reorder: ReorderState? = null,
    blockKey: String? = null,
    drag: RowDrag? = null,
    archived: Boolean = false,
    onNotice: (String) -> Unit = {},
    depth: Int = 0,
    childCount: Int = 0,
    childrenExpanded: Boolean = false,
    onToggleChildren: () -> Unit = {},
    /** Whether the session is pinned; null when the harness has no pinning to offer. */
    pinned: Boolean? = null,
    /** Workspace name shown in flat/recent views (matching Desktop flat-recent). */
    workspaceLabel: String? = null,
    /** Live host connection dot shown beside workspace name in flat/recent views. */
    hostStatusState: com.labteto.dshmobile.core.wire.PeerConnectionState? = null,
    /** True when rendered under a workspace header in By-Project tree mode (draws vertical guide rail + branch tick). */
    inProjectTree: Boolean = false,
    /** True when the session finished running while away and has not been opened yet. */
    unreadCompleted: Boolean = false,
) {
    val colors = DsTheme.colors
    val compactDensity = LocalDrawerCompactDensity.current
    val rowHeight = if (compactDensity) 36.dp else 41.dp
    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var archiveConfirmOpen by remember { mutableStateOf(false) }
    val copy = rememberCopier()
    val restoreFailed = stringResource(Res.string.chatlist_restore_failed)
    val moveUpLabel = stringResource(Res.string.chatlist_move_up)
    val moveDownLabel = stringResource(Res.string.chatlist_move_down)
    val held = reorder != null && drag != null && reorder.draggedId == session.sessionId
    var archiveBusy by remember { mutableStateOf<com.labteto.dshmobile.data.ArchiveOutcome.Busy?>(null) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (childrenExpanded) 90f else 0f,
        animationSpec = DsAnimations.chevron,
        label = "sessionChevron",
    )

    Box {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp)
                .padding(start = (depth * 14).dp)
                .then(if (inProjectTree) Modifier else Modifier.arrival(index))
                .then(
                    if (reorder != null) {
                        Modifier.reorderPresentation(reorder, if (drag != null) session.sessionId else null, blockKey)
                    } else {
                        Modifier
                    },
                )
                .clip(DsShapes.row)
                .then(
                    when {
                        held -> Modifier.background(colors.bgLayer2)
                        isCurrent -> Modifier.background(
                            brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                colors = if (DsTheme.isDark) {
                                    listOf(
                                        colors.accent.copy(alpha = 0.14f),
                                        Color.White.copy(alpha = 0.055f),
                                        Color.White.copy(alpha = 0.02f),
                                    )
                                } else {
                                    listOf(
                                        colors.accent.copy(alpha = 0.10f),
                                        colors.bgLayer1.copy(alpha = 0.92f),
                                        colors.bgLayer1.copy(alpha = 0.58f),
                                    )
                                },
                            ),
                        )
                        else -> Modifier
                    },
                )
                .then(
                    when {
                        held -> Modifier.border(1.dp, colors.borderL3, DsShapes.row)
                        isCurrent -> Modifier.border(1.dp, colors.borderL1, DsShapes.row)
                        else -> Modifier
                    },
                )
                .drawBehind {
                    // Tree guide rail + branch tick in By-Project mode
                    if (inProjectTree) {
                        val railX = 14.dp.toPx()
                        val tickEndX = 20.dp.toPx()
                        val midY = size.height / 2f
                        drawLine(
                            color = colors.borderL1,
                            start = Offset(railX, 0f),
                            end = Offset(railX, size.height),
                            strokeWidth = 1.dp.toPx(),
                        )
                        drawLine(
                            color = colors.borderL2,
                            start = Offset(railX, midY),
                            end = Offset(tickEndX, midY),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                    // Glowing 2dp left accent bar on selected row
                    if (isCurrent) {
                        val barW = 2.dp.toPx()
                        drawRect(
                            color = colors.accent,
                            topLeft = Offset(0f, 3.dp.toPx()),
                            size = Size(barW, (size.height - 6.dp.toPx()).coerceAtLeast(0f)),
                        )
                    }
                }
                .then(if (isCurrent) Modifier.prtsCornerTriangle(colors.accent, size = 6.dp) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(rowHeight)
                    .then(
                        if (held) {
                            Modifier
                                .clickable(role = Role.Button) { reorder.onGestureEnd() }
                                .reorderHandle(reorder) {}
                        } else {
                            Modifier.clickableWithHold(
                                holdLabel = stringResource(Res.string.hold_session_actions),
                                onHold = { menuOpen = true },
                                role = Role.Button,
                                onClick = onOpen,
                            )
                        },
                    )
                    .semantics {
                        if (drag != null) {
                            customActions = buildList {
                                if (drag.canMoveUp) add(CustomAccessibilityAction(moveUpLabel) { drag.onStep(-1) })
                                if (drag.canMoveDown) add(CustomAccessibilityAction(moveDownLabel) { drag.onStep(1) })
                            }
                        }
                    }
                    .padding(
                        start = if (inProjectTree) 24.dp else 10.dp,
                        end = 8.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                when {
                    session.running -> StateDot(StateDotState.Running, size = 14.dp)
                    session.pendingInteraction != null -> StateDot(StateDotState.Warning, size = 11.dp)
                    unreadCompleted -> {
                        val unreadGreen = if (DsTheme.isDark) Color(0xFF34D399) else Color(0xFF16A34A)
                        Box(
                            Modifier.size(14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(unreadGreen),
                            )
                        }
                    }
                    !inProjectTree -> {
                        Box(
                            Modifier
                                .size(14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(5.dp)
                                    .rotate(45f)
                                    .background(
                                        colors.labelDimmed.copy(alpha = 0.65f),
                                        RectangleShape,
                                    ),
                            )
                        }
                    }
                }
                Text(
                    text = displaySessionTitle(session),
                    style = DsType.small13.copy(
                        fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (isCurrent) colors.labelPrimary else colors.labelSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (session.pendingInteraction != null) {
                    PrtsWarnTag("待确认")
                }
                if (!inProjectTree && !workspaceLabel.isNullOrBlank()) {
                    Text(
                        text = workspaceLabel,
                        style = DsType.caption11,
                        color = colors.labelTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 74.dp),
                    )
                }
                Text(
                    text = relativeTime(session.updatedAt),
                    style = DsType.caption11.copy(fontFamily = FontFamily.Monospace),
                    color = colors.labelTertiary,
                    maxLines = 1,
                )
                if (childCount > 0) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(DsShapes.chip)
                            .clickable(role = Role.Button, onClick = onToggleChildren),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            DsIcons.ChevronRight,
                            contentDescription = stringResource(Res.string.chatlist_subagents),
                            tint = colors.labelTertiary,
                            modifier = Modifier
                                .size(15.dp)
                                .graphicsLayer { rotationZ = chevronRotation },
                        )
                    }
                }
            }
        }

        if (menuOpen) {
            HoldMenu(
                onDismiss = { menuOpen = false },
                preview = displaySessionTitle(session),
                actions = buildList {
                    // `session/rename` resolves the ordinary agent behind the session, and a child's
                    // is owned by subagent routing: the host refuses it. A child's title belongs to
                    // its creator.
                    if (session.origin != "subagent") {
                        add(HoldAction(stringResource(Res.string.chatlist_session_rename), DsIcons.Edit) { renameOpen = true })
                    }
                    add(
                        HoldAction(stringResource(Res.string.chatlist_session_fork), DsIcons.CallSplit) {
                            scope.launch { store.forkSession(session.sessionId) }
                        },
                    )
                    if (pinned != null) {
                        add(
                            HoldAction(
                                stringResource(if (pinned) Res.string.chatlist_session_unpin else Res.string.chatlist_session_pin),
                                DsIcons.PushPin,
                            ) { scope.launch { store.setPinned(session.sessionId, !pinned) } },
                        )
                    }
                    // The way to reorder: a hold is already the menu, so lifting the row is one of its
                    // actions. Only a row that has neighbours to move among carries a `drag`.
                    if (drag != null && reorder != null) {
                        add(HoldAction(stringResource(Res.string.chatlist_session_reorder), DsIcons.SwapVert) { drag.onPickUp() })
                    }
                    add(HoldAction(stringResource(Res.string.chatlist_session_copy_id), DsIcons.ContentCopy) { copy(session.sessionId) })
                    if (archived) {
                        // Already archived: the verb that makes sense here is the one that undoes it.
                        add(
                            HoldAction(stringResource(Res.string.archived_restore), DsIcons.Restore) {
                                scope.launch {
                                    if (!store.unarchiveSession(session.sessionId)) onNotice(restoreFailed)
                                }
                            },
                        )
                    } else {
                        add(
                            HoldAction(stringResource(Res.string.chatlist_session_archive), DsIcons.Archive) {
                                // Work this row is known to be running goes straight to "Stop and archive";
                                // otherwise the plain confirm, and the host's refusal still has its say.
                                val stop = archiveStopDialogFor(session.sessionId, store.knownActivityOf(session))
                                if (stop != null) archiveBusy = stop else archiveConfirmOpen = true
                            },
                        )
                    }
                },
            )
        }
    }

    // The action is gone for a child; the dialog is the same refused write reached another way,
    // so it stays closed there too.
    if (renameOpen && session.origin != "subagent") {
        RenameDialog(
            initial = session.title.orEmpty(),
            title = stringResource(Res.string.chatlist_session_rename),
            onDismiss = { renameOpen = false },
            onConfirm = {
                scope.launch { store.renameSession(session.sessionId, it) }
                renameOpen = false
            },
        )
    }

    if (archiveConfirmOpen) {
        ConfirmDialog(
            title = stringResource(Res.string.chatlist_session_archive),
            body = displaySessionTitle(session),
            confirmLabel = stringResource(Res.string.common_archive),
            onDismiss = { archiveConfirmOpen = false },
            onConfirm = {
                archiveConfirmOpen = false
                scope.launch {
                    (store.archiveSession(session.sessionId) as? com.labteto.dshmobile.data.ArchiveOutcome.Busy)
                        ?.let { archiveBusy = it }
                }
            },
        )
    }

    archiveBusy?.let { busy ->
        ArchiveBusyDialog(
            busy = busy,
            onDismiss = { archiveBusy = null },
            onConfirm = {
                archiveBusy = null
                scope.launch { store.archiveSession(busy.sessionId, stopActivity = true) }
            },
        )
    }
}

/** "Streaming · todos-api" / "Needs you" / "Idle · home". Real facts only. */
@Composable
private fun statusLine(session: SessionRow): String {
    val state = when {
        session.running -> stringResource(Res.string.ink_chat_streaming)
        session.pendingInteraction != null -> stringResource(Res.string.chatlist_needs_action)
        session.origin == "subagent" -> stringResource(Res.string.chatlist_subagents)
        else -> stringResource(Res.string.chat_status_idle)
    }
    val place = session.cwd?.takeIf { it.isNotBlank() }?.let { basename(it) }
    return listOfNotNull(state, place).joinToString(" · ")
}

/**
 * Cheap arrival stagger for the first rows of the list.
 *
 * A LazyColumn composes and recycles rows as it scrolls, so this only ever runs for the rows that
 * happen to be laid out first — which are also the only ones whose arrival anyone watches. Past
 * [DsAnimations.staggerDelay]'s cap the delay stops growing, so a long list still settles quickly.
 */
@Composable
internal fun Modifier.arrival(index: Int): Modifier {
    if (index > 7) return this
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(
            1f,
            tween(320, delayMillis = DsAnimations.staggerDelay(index), easing = DsAnimations.inkDecelerate),
        )
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 8.dp.toPx()
    }
}
