package com.labteto.dshmobile.ui.screens.main

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chatlist_move_down
import com.labteto.dshmobile.shared.resources.chatlist_move_up
import com.labteto.dshmobile.shared.resources.chatlist_project_collapse
import com.labteto.dshmobile.shared.resources.chatlist_project_expand
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.rememberDsHaptics
import com.labteto.dshmobile.ui.theme.DsAnimations
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource

/**
 * The "By project" list: projects in the harness's workspace order, each under a header that folds,
 * with its own sessions in the workspace's manual order. The sessions that belong to no workspace are
 * the last group.
 *
 * [blocks] are live while a unit is held. A group with no row that [passes] the filter is left out.
 * A workspace in [compactWindows] shows only its window, with Show more and Show less
 * ([onShowMore] gets how many rows are shown now). [rows] lays out one top-level session and whatever
 * is open under it. [onStep] is the screen reader's "Move up" and "Move down" for a project.
 */
internal fun LazyListScope.workspaceGroups(
    blocks: List<SessionBlock>,
    passes: (SessionRow) -> Boolean,
    otherName: String,
    isCollapsed: (blockKey: String) -> Boolean,
    onCollapse: (blockKey: String, collapsed: Boolean) -> Unit,
    reorder: ReorderState,
    projectsDraggable: Boolean,
    onStep: (group: String, order: List<String>, id: String, step: Int) -> Boolean,
    compactWindows: Map<String, WorkspaceWindow>,
    onShowMore: (blockKey: String, shown: Int) -> Unit,
    onShowLess: (blockKey: String) -> Unit,
    hostBadges: Map<String, com.labteto.dshmobile.core.wire.HostBadgeInfo> = emptyMap(),
    onNewSessionInWorkspace: ((com.labteto.dshmobile.data.WorkspaceRow) -> Unit)? = null,
    rows: LazyListScope.(root: SessionRow, block: SessionBlock) -> Unit,
) {
    var visibleGroupIdx = 0
    blocks.forEach { block ->
        val passing = block.roots.filter(passes)
        if (passing.isEmpty()) return@forEach
        val groupIdx = visibleGroupIdx++
        val title = block.workspace?.let { it.title.ifBlank { basename(it.path) } } ?: otherName
        val collapsed = isCollapsed(block.key)
        val heldProject = reorder.groupKey == PROJECTS_GROUP && reorder.draggedId == block.key
        val badge = if (block.isOther) null else resolveHostBadge(block.workspace?.workspaceId ?: passing.firstOrNull()?.sessionId, hostBadges)
        val workspaceRow = block.workspace
        item(key = projectKey(block.key)) {
            val workspaceBlocks = blocks.filter { !it.isOther }
            val order = workspaceBlocks.map { it.key }
            val at = order.indexOf(block.key)
            ProjectHeader(
                title = title,
                count = passing.size,
                collapsed = collapsed,
                onToggle = { onCollapse(block.key, !collapsed) },
                reorder = reorder,
                blockKey = block.key,
                groupIndex = groupIdx,
                hostBadge = badge,
                onNewSession = if (workspaceRow != null && onNewSessionInWorkspace != null) {
                    { onNewSessionInWorkspace(workspaceRow) }
                } else {
                    null
                },
                modifier = if (reorder.active && !heldProject) {
                    Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                } else {
                    Modifier
                },
                drag = if (projectsDraggable && !block.isOther && at >= 0) {
                    RowDrag(
                        onPickUp = { reorder.start(block.key, PROJECTS_GROUP, order) },
                        canMoveUp = at > 0,
                        canMoveDown = at < order.lastIndex,
                        onStep = { step -> onStep(PROJECTS_GROUP, order, block.key, step) },
                    )
                } else {
                    null
                },
            )
        }
        if (!collapsed && !heldProject) {
            val window = compactWindows[block.key]
            if (window == null) {
                passing.forEach { root -> rows(root, block) }
            } else {
                workspaceSessionItems(
                    key = block.key,
                    window = window,
                    onMore = { onShowMore(block.key, window.rows.size) },
                    onCollapse = { onShowLess(block.key) },
                    controlsEnabled = !reorder.active,
                    reorderActive = reorder.active,
                ) { root -> rows(root, block) }
            }
        }
    }
}

/**
 * A project header in the "By project" list: a fold chevron, the project's name and how many sessions
 * it shows. A tap folds it. When projects can be reordered ([drag] non-null) a hold lifts it and the
 * same touch drags it; a header has no menu, so there is nothing else for a hold to do. A screen
 * reader gets "Move up" and "Move down" on the header.
 */
@Composable
internal fun ProjectHeader(
    title: String,
    count: Int,
    collapsed: Boolean,
    onToggle: () -> Unit,
    reorder: ReorderState,
    blockKey: String,
    drag: RowDrag?,
    hostBadge: com.labteto.dshmobile.core.wire.HostBadgeInfo? = null,
    onNewSession: (() -> Unit)? = null,
    groupIndex: Int = 0,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    val haptics = rememberDsHaptics()
    val chevron by animateFloatAsState(
        targetValue = if (collapsed) 0f else 90f,
        animationSpec = DsAnimations.chevron,
        label = "projectChevron",
    )
    val moveUp = stringResource(Res.string.chatlist_move_up)
    val moveDown = stringResource(Res.string.chatlist_move_down)
    val toggleLabel = stringResource(if (collapsed) Res.string.chatlist_project_expand else Res.string.chatlist_project_collapse, title)
    val held = drag != null && reorder.draggedId == blockKey && reorder.groupKey == PROJECTS_GROUP
    val indexText = (groupIndex + 1).toString().padStart(2, '0')
    Column(modifier = modifier.fillMaxWidth().background(colors.sidebar)) {
        if (groupIndex > 0) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 6.dp)
                    .height(1.dp)
                    .background(colors.borderL1),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = if (groupIndex == 0) 4.dp else 0.dp)
                .reorderPresentation(reorder, if (drag != null) blockKey else null, blockKey)
                .clip(DsShapes.row)
                .background(if (held) colors.bgLayer2 else Color.Transparent)
                .then(if (held) Modifier.border(1.dp, colors.borderL3, DsShapes.row) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clickable(role = Role.Button, onClickLabel = toggleLabel) {
                        haptics.tap()
                        onToggle()
                    }
                    .then(if (drag != null) Modifier.reorderOnLongPress(reorder, drag.onPickUp) else Modifier)
                    .semantics {
                        if (drag != null) {
                            customActions = buildList {
                                if (drag.canMoveUp) add(CustomAccessibilityAction(moveUp) { drag.onStep(-1) })
                                if (drag.canMoveDown) add(CustomAccessibilityAction(moveDown) { drag.onStep(1) })
                            }
                        }
                    }
                    .padding(start = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    DsIcons.ChevronRight,
                    contentDescription = null,
                    tint = colors.labelTertiary,
                    modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = chevron },
                )
                Text(
                    text = indexText,
                    style = DsType.caption11.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    ),
                    color = colors.labelDimmed,
                    maxLines = 1,
                )
                Icon(
                    FeatherIcons.Folder,
                    contentDescription = null,
                    tint = colors.labelTertiary,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    title,
                    style = DsType.small13Strong.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.labelPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hostBadge != null) {
                    DrawerHostBadge(badge = hostBadge)
                } else {
                    Text(
                        text = count.toString(),
                        style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                        color = colors.labelDimmed,
                    )
                }
            }
            if (onNewSession != null) {
                Box(
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .size(26.dp)
                        .clip(DsShapes.chip)
                        .clickable(role = Role.Button, onClickLabel = "New session in $title") {
                            haptics.tap()
                            onNewSession()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        DsIcons.Add,
                        contentDescription = "New session in $title",
                        tint = colors.labelSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

/** A Desktop-DSH-style date group heading ("今天", "一天前", "两天前", ...). */
@Composable
internal fun DateHeading(
    text: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    showTopDivider: Boolean = false,
) {
    val colors = DsTheme.colors
    Column(modifier = modifier.fillMaxWidth().background(colors.sidebar)) {
        if (showTopDivider) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 4.dp)
                    .height(1.dp)
                    .background(colors.borderL1),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text,
                style = DsType.label12.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = colors.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                Text(
                    count.toString(),
                    style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                    color = colors.labelDimmed,
                    maxLines = 1,
                )
            }
        }
    }
}
