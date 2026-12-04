package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerMeshIds
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType

private val HOST_CONNECTED_DOT = Color(0xFF22C55E)
private val HOST_CONNECTING_DOT = Color(0xFFF59E0B)
private val HOST_OFFLINE_DOT = Color(0xFF777777)

/**
 * Resolves a sidebar [HostBadgeInfo] from any composite workspace/session ID (`<raw>__<hostId>`).
 * Uses live [hostBadges] when available (PeerMesh direct mode), and falls back to a clean humanized
 * label when viewing a single gateway's aggregated composite IDs.
 */
fun resolveHostBadge(
    compositeId: String?,
    hostBadges: Map<String, HostBadgeInfo>,
): HostBadgeInfo? {
    val hostId = PeerMeshIds.hostIdOf(compositeId) ?: return null
    if (hostId == "local") return null
    hostBadges[hostId]?.let { return it }
    val label = hostId.split('-', '_').filter { it.isNotBlank() }
        .joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
        .ifBlank { hostId }
    return HostBadgeInfo(hostId = hostId, label = label, state = PeerConnectionState.CONNECTED)
}

/**
 * Stable default host selector for multi-host pickers:
 * 1) [activeHostId] if currently [PeerConnectionState.CONNECTED]
 * 2) first [PeerConnectionState.CONNECTED] peer
 * 3) [activeHostId] if present in [orderedHosts]
 * 4) first peer in [orderedHosts]
 */
fun defaultTargetHostId(
    orderedHosts: List<HostBadgeInfo>,
    activeHostId: String?,
): String? =
    orderedHosts.firstOrNull { it.hostId == activeHostId && it.state == PeerConnectionState.CONNECTED }?.hostId
        ?: orderedHosts.firstOrNull { it.state == PeerConnectionState.CONNECTED }?.hostId
        ?: orderedHosts.firstOrNull { it.hostId == activeHostId }?.hostId
        ?: orderedHosts.firstOrNull()?.hostId

fun orderedHostBadges(hostBadges: Map<String, HostBadgeInfo>): List<HostBadgeInfo> =
    hostBadges.values.sortedWith(
        compareByDescending<HostBadgeInfo> { it.state == PeerConnectionState.CONNECTED }
            .thenBy { it.label.lowercase() },
    )

fun hostStateColor(state: PeerConnectionState): Color = when (state) {
    PeerConnectionState.CONNECTED -> HOST_CONNECTED_DOT
    PeerConnectionState.CONNECTING -> HOST_CONNECTING_DOT
    PeerConnectionState.OFFLINE -> HOST_OFFLINE_DOT
}

@Composable
fun HostStatusDot(
    state: PeerConnectionState,
    size: androidx.compose.ui.unit.Dp = 6.dp,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    val dotColor = when (state) {
        PeerConnectionState.CONNECTED -> colors.onlineStatus
        PeerConnectionState.CONNECTING -> colors.warn
        PeerConnectionState.OFFLINE -> colors.labelDimmed
    }
    Box(
        modifier = modifier
            .size(size)
            .rotate(45f)
            .background(dotColor, RectangleShape),
    )
}

/**
 * Compact host label + 7dp live status dot matching Desktop's sidebar (`Ubuntu Dell ●`).
 */
@Composable
fun DrawerHostBadge(
    badge: HostBadgeInfo,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = badge.displayLabel,
            style = DsType.caption11,
            color = colors.labelTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp),
        )
        HostStatusDot(state = badge.state)
    }
}

/**
 * Reusable horizontal target-host chip selector shared by dialogs and host-scoped management screens.
 * Hidden automatically when fewer than 2 hosts are configured.
 */
@Composable
fun HostTargetChipBar(
    hosts: List<HostBadgeInfo>,
    selectedHostId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (hosts.size <= 1) return
    val colors = DsTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        hosts.forEach { host ->
            val selected = host.hostId == selectedHostId
            Row(
                modifier = Modifier
                    .clip(com.labteto.dshmobile.ui.theme.DsShapes.control)
                    .background(if (selected) colors.bgLayer2 else colors.bgLayer1)
                    .border(
                        width = 1.dp,
                        color = if (selected) colors.accent else colors.borderL2,
                        shape = com.labteto.dshmobile.ui.theme.DsShapes.control,
                    )
                    .clickable(role = Role.RadioButton) { onSelect(host.hostId) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                HostStatusDot(state = host.state, size = 6.dp)
                Text(
                    text = host.displayLabel,
                    style = if (selected) DsType.std14Strong else DsType.small13,
                    color = if (selected) colors.labelPrimary else colors.labelSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}
