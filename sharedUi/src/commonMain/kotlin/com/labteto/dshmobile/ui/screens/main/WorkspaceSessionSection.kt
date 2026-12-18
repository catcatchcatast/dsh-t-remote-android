package com.labteto.dshmobile.ui.screens.main

import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.data.SessionRow
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chatlist_sessions_collapse
import com.labteto.dshmobile.shared.resources.chatlist_sessions_more
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.localizedCount
import com.labteto.dshmobile.ui.theme.DsAnimations
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource

/** Expansion is presentation only, independent of the harness's whole-project collapse preference. */
class WorkspaceExpansion(initial: Map<String, Int> = emptyMap()) {
    private val counts = mutableStateMapOf<String, Int>().apply { putAll(initial) }
    private fun key(host: String?, workspace: String) = "${host.orEmpty().length}:${host.orEmpty()}$workspace"
    fun requested(host: String?, workspace: String): Int = counts[key(host, workspace)] ?: 0
    private fun attentionKey(host: String?, workspace: String) = "attention:${key(host, workspace)}"
    fun attention(host: String?, workspace: String): Int = counts[attentionKey(host, workspace)] ?: 0
    fun observeAttention(host: String?, workspace: String, baseline: Int, total: Int = Int.MAX_VALUE) {
        val next = maxOf(attention(host, workspace), baseline).coerceAtMost(total)
        if (next != attention(host, workspace)) counts[attentionKey(host, workspace)] = next
    }
    fun showMore(host: String?, workspace: String, visible: Int) {
        counts[key(host, workspace)] = visible + WORKSPACE_PREVIEW_LIMIT
    }
    fun collapse(host: String?, workspace: String) {
        counts.remove(key(host, workspace))
        counts.remove(attentionKey(host, workspace))
    }
    fun retainForDrag(host: String?, workspace: String, visible: Int) {
        counts[key(host, workspace)] = maxOf(requested(host, workspace), visible)
    }

    companion object {
        val saver = Saver<WorkspaceExpansion, HashMap<String, Int>>(
            save = { HashMap(it.counts) },
            restore = { WorkspaceExpansion(it) },
        )
    }
}

@Composable
fun rememberWorkspaceExpansion(): WorkspaceExpansion = rememberSaveable(saver = WorkspaceExpansion.saver) {
    WorkspaceExpansion()
}

/** Production lazy section: keeps row/subagent rendering owned by the drawer, never copies it. */
fun LazyListScope.workspaceSessionItems(
    key: String,
    window: WorkspaceWindow,
    onMore: () -> Unit,
    onCollapse: () -> Unit,
    controlsEnabled: Boolean = true,
    reorderActive: Boolean = false,
    renderRoot: LazyListScope.(SessionRow) -> Unit,
) {
    window.rows.forEach { renderRoot(it) }
    if (window.remaining > 0 || window.canCollapse) {
        item(key = workspaceControlsKey(key)) {
            val colors = DsTheme.colors
            val itemAnim = if (reorderActive) {
                Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
            } else {
                Modifier.animateItem(
                    fadeInSpec = tween(140, easing = DsAnimations.inkStandard),
                    placementSpec = null,
                    fadeOutSpec = null,
                )
            }
            Column(
                itemAnim
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
                    .drawBehind {
                        val railX = 14.dp.toPx()
                        drawLine(
                            color = colors.borderL1,
                            start = Offset(railX, 0f),
                            end = Offset(railX, size.height * 0.5f),
                            strokeWidth = 1.dp.toPx(),
                        )
                    },
            ) {
                if (window.remaining > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(30.dp)
                            .clip(DsShapes.row)
                            .clickable(role = Role.Button, enabled = controlsEnabled, onClick = onMore)
                            .testTag("workspace-more-$key")
                            .padding(start = 24.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(Res.string.chatlist_sessions_more, localizedCount(window.remaining)),
                            style = DsType.caption11,
                            color = colors.accent,
                        )
                    }
                }
                if (window.canCollapse) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(30.dp)
                            .clip(DsShapes.row)
                            .clickable(role = Role.Button, enabled = controlsEnabled, onClick = onCollapse)
                            .testTag("workspace-collapse-$key")
                            .padding(start = 24.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(Res.string.chatlist_sessions_collapse),
                            style = DsType.caption11,
                            color = colors.labelTertiary,
                        )
                    }
                }
            }
        }
    }
}
