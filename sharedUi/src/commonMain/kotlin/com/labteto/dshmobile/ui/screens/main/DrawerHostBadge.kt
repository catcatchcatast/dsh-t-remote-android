package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerMeshIds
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
internal fun resolveHostBadge(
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

internal fun hostStateColor(state: PeerConnectionState): Color = when (state) {
    PeerConnectionState.CONNECTED -> HOST_CONNECTED_DOT
    PeerConnectionState.CONNECTING -> HOST_CONNECTING_DOT
    PeerConnectionState.OFFLINE -> HOST_OFFLINE_DOT
}

@Composable
internal fun HostStatusDot(
    state: PeerConnectionState,
    size: androidx.compose.ui.unit.Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(hostStateColor(state)),
    )
}

/**
 * Compact host label + 7dp live status dot matching Desktop's sidebar (`Ubuntu Dell ●`).
 */
@Composable
internal fun DrawerHostBadge(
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
            text = badge.label,
            style = DsType.caption11,
            color = colors.labelTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp),
        )
        HostStatusDot(state = badge.state)
    }
}
