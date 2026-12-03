package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerMeshIds
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.data.SessionStore
import com.labteto.dshmobile.data.WorkspaceRow
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chatlist_home_directory
import com.labteto.dshmobile.shared.resources.chatlist_new_session_in
import com.labteto.dshmobile.shared.resources.chatlist_new_workspace
import com.labteto.dshmobile.shared.resources.chatlist_no_workspaces
import com.labteto.dshmobile.shared.resources.chatlist_workspace_delete
import com.labteto.dshmobile.shared.resources.chatlist_workspace_delete_confirm
import com.labteto.dshmobile.shared.resources.chatlist_workspace_path
import com.labteto.dshmobile.shared.resources.chatlist_workspace_rename
import com.labteto.dshmobile.shared.resources.common_cancel
import com.labteto.dshmobile.shared.resources.common_remove
import com.labteto.dshmobile.shared.resources.common_save
import com.labteto.dshmobile.shared.resources.ink_chat_workspaces
import com.labteto.dshmobile.ui.components.DsButton
import com.labteto.dshmobile.ui.components.DsButtonVariant
import com.labteto.dshmobile.ui.components.DsDialog
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.inkFieldFrame
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * What a platform adds to the workspace list while it is open: actions at the end of each row, and the
 * dialogs those actions open. Android's built-in harness adds Files, zip and copy for a project.
 */
class WorkspaceListExtras(
    val rowActions: @Composable (WorkspaceRow) -> Unit,
    val dialogs: @Composable () -> Unit,
)

@Composable
private fun HostTargetChips(
    hosts: List<HostBadgeInfo>,
    selectedHostId: String?,
    onSelect: (String) -> Unit,
) {
    if (hosts.size <= 1) return
    val colors = DsTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        hosts.forEach { host ->
            val selected = host.hostId == selectedHostId
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) colors.bgLayer2 else colors.bgLayer1)
                    .border(
                        width = 1.dp,
                        color = if (selected) colors.accent else colors.borderL2,
                        shape = RoundedCornerShape(10.dp),
                    )
                    .clickable(role = Role.RadioButton) { onSelect(host.hostId) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                HostStatusDot(state = host.state, size = 6.dp)
                Text(
                    text = host.label,
                    style = if (selected) DsType.std14Strong else DsType.small13,
                    color = if (selected) colors.labelPrimary else colors.labelSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Where a new session starts: a workspace, or the harness's home directory. */
@Composable
internal fun NewSessionDialog(
    workspaces: List<WorkspaceRow>,
    homeCwd: String?,
    onPick: (workspaceId: String?, targetHostId: String?) -> Unit,
    onDismiss: () -> Unit,
    hostBadges: Map<String, HostBadgeInfo> = emptyMap(),
    activeHostId: String? = null,
    peerHomes: Map<String, String> = emptyMap(),
    /** Rows after the home directory; on Android's built-in harness, the ways to start a project there. */
    extraRows: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = DsTheme.colors
    val orderedHosts = remember(hostBadges) {
        hostBadges.values.sortedWith(
            compareByDescending<HostBadgeInfo> { it.state == PeerConnectionState.CONNECTED }
                .thenBy { it.label.lowercase() },
        )
    }
    var selectedHostId by remember(orderedHosts, activeHostId) {
        mutableStateOf(
            orderedHosts.firstOrNull { it.hostId == activeHostId }?.hostId
                ?: orderedHosts.firstOrNull { it.state == PeerConnectionState.CONNECTED }?.hostId
                ?: orderedHosts.firstOrNull()?.hostId,
        )
    }
    val visibleWorkspaces = remember(workspaces, selectedHostId, orderedHosts) {
        if (orderedHosts.size <= 1 || selectedHostId == null) workspaces
        else workspaces.filter { PeerMeshIds.hostIdOf(it.workspaceId) == selectedHostId }
    }
    val effectiveHome = selectedHostId?.let { peerHomes[it] } ?: homeCwd
    DsDialog(title = stringResource(Res.string.chatlist_new_session_in), onDismiss = onDismiss) {
        HostTargetChips(
            hosts = orderedHosts,
            selectedHostId = selectedHostId,
            onSelect = { selectedHostId = it },
        )
        if (visibleWorkspaces.isEmpty()) {
            Text(
                stringResource(Res.string.chatlist_no_workspaces),
                style = DsType.std14,
                color = colors.labelSecondary,
            )
        }
        visibleWorkspaces.forEach { workspace ->
            SheetRow(
                title = workspace.title.ifBlank { basename(workspace.path) },
                subtitle = workspace.path,
                onClick = { onPick(workspace.workspaceId, PeerMeshIds.hostIdOf(workspace.workspaceId) ?: selectedHostId) },
            )
        }
        SheetRow(
            title = stringResource(Res.string.chatlist_home_directory),
            subtitle = effectiveHome,
            onClick = { onPick(null, selectedHostId) },
        )
        extraRows?.invoke(this)
    }
}

@Composable
internal fun NewWorkspaceDialog(
    onDismiss: () -> Unit,
    onCreate: (path: String, targetHostId: String?) -> Unit,
    hostBadges: Map<String, HostBadgeInfo> = emptyMap(),
    activeHostId: String? = null,
) {
    val orderedHosts = remember(hostBadges) {
        hostBadges.values.sortedWith(
            compareByDescending<HostBadgeInfo> { it.state == PeerConnectionState.CONNECTED }
                .thenBy { it.label.lowercase() },
        )
    }
    var selectedHostId by remember(orderedHosts, activeHostId) {
        mutableStateOf(
            orderedHosts.firstOrNull { it.hostId == activeHostId }?.hostId
                ?: orderedHosts.firstOrNull { it.state == PeerConnectionState.CONNECTED }?.hostId
                ?: orderedHosts.firstOrNull()?.hostId,
        )
    }
    var pathText by remember { mutableStateOf("") }
    DsDialog(title = stringResource(Res.string.chatlist_new_workspace), onDismiss = onDismiss) {
        HostTargetChips(
            hosts = orderedHosts,
            selectedHostId = selectedHostId,
            onSelect = { selectedHostId = it },
        )
        TextField(
            value = pathText,
            onValueChange = { pathText = it },
            modifier = Modifier.fillMaxWidth().inkFieldFrame(),
            placeholder = { Text(stringResource(Res.string.chatlist_workspace_path), style = DsType.std14) },
            singleLine = true,
            colors = dialogTextFieldColors(),
            shape = DsShapes.control,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DsButton(
                text = stringResource(Res.string.common_cancel),
                onClick = onDismiss,
                variant = DsButtonVariant.Ghost,
            )
            Spacer(Modifier.width(DsSpacing.small))
            DsButton(
                text = stringResource(Res.string.common_save),
                onClick = { onCreate(pathText.trim(), selectedHostId) },
                variant = DsButtonVariant.Info,
                enabled = pathText.isNotBlank(),
            )
        }
    }
}

/**
 * Workspace rename and removal, the two verbs the old drawer had on a workspace header.
 *
 * The mock's flat session list has no header to hold them, so they live behind the overflow menu
 * instead of disappearing: a workspace is still a thing with a name and a registration.
 */
@Composable
internal fun WorkspacesDialog(
    workspaces: List<WorkspaceRow>,
    store: SessionStore,
    scope: CoroutineScope,
    /** What the platform adds to the list (see [WorkspaceListExtras]); given this dialog's dismiss. */
    extras: (@Composable (onDismiss: () -> Unit) -> WorkspaceListExtras)? = null,
    onDismiss: () -> Unit,
) {
    val colors = DsTheme.colors
    var renaming by remember { mutableStateOf<WorkspaceRow?>(null) }
    val added = extras?.invoke(onDismiss)
    var deleting by remember { mutableStateOf<WorkspaceRow?>(null) }
    DsDialog(title = stringResource(Res.string.ink_chat_workspaces), onDismiss = onDismiss) {
        if (workspaces.isEmpty()) {
            Text(
                stringResource(Res.string.chatlist_no_workspaces),
                style = DsType.std14,
                color = colors.labelSecondary,
            )
        }
        workspaces.forEach { workspace ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        workspace.title.ifBlank { basename(workspace.path) },
                        style = DsType.std14Strong,
                        color = colors.labelPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        technicalDisplay(workspace.path),
                        style = DsType.mono12,
                        color = colors.labelTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                added?.rowActions?.invoke(workspace)
                DsIconButton(
                    icon = DsIcons.Edit,
                    contentDescription = stringResource(Res.string.chatlist_workspace_rename),
                    onClick = { renaming = workspace },
                    tint = colors.labelSecondary,
                    iconSize = 18.dp,
                )
                DsIconButton(
                    icon = DsIcons.Delete,
                    contentDescription = stringResource(Res.string.chatlist_workspace_delete),
                    onClick = { deleting = workspace },
                    tint = colors.error,
                    iconSize = 18.dp,
                )
            }
        }
    }
    added?.dialogs?.invoke()
    renaming?.let { workspace ->
        RenameDialog(
            initial = workspace.title,
            title = stringResource(Res.string.chatlist_workspace_rename),
            onDismiss = { renaming = null },
            onConfirm = {
                scope.launch { store.renameWorkspace(workspace.workspaceId, it) }
                renaming = null
            },
        )
    }
    deleting?.let { workspace ->
        ConfirmDialog(
            title = stringResource(Res.string.chatlist_workspace_delete),
            body = stringResource(Res.string.chatlist_workspace_delete_confirm),
            confirmLabel = stringResource(Res.string.common_remove),
            onDismiss = { deleting = null },
            onConfirm = {
                scope.launch { store.deleteWorkspace(workspace.workspaceId) }
                deleting = null
            },
        )
    }
}
