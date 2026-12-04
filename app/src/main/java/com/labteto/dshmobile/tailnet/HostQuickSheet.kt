package com.labteto.dshmobile.tailnet

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerEndpoint
import com.labteto.dshmobile.ui.components.DsBottomSheet
import com.labteto.dshmobile.ui.components.DsButton
import com.labteto.dshmobile.ui.components.DsButtonSize
import com.labteto.dshmobile.ui.components.DsButtonVariant
import com.labteto.dshmobile.ui.components.DsDialog
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.PrtsInvertedTag
import com.labteto.dshmobile.ui.components.PrtsStripeBand
import com.labteto.dshmobile.ui.components.PrtsWarnTag
import com.labteto.dshmobile.ui.components.QrScanIcon
import com.labteto.dshmobile.ui.components.RestartIcon
import com.labteto.dshmobile.ui.components.StateDot
import com.labteto.dshmobile.ui.components.StateDotState
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.prtsCornerTriangle
import com.labteto.dshmobile.ui.components.prtsHalftone
import com.labteto.dshmobile.ui.components.prtsTopCatchlight
import com.labteto.dshmobile.ui.components.prtsTopSpecularBeam
import com.labteto.dshmobile.ui.screens.pair.QrScanSheet
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType

/**
 * 1-tap frosted PRTS / Rhine bottom sheet for inspecting paired hosts, restarting a host gateway,
 * and jumping straight into QR pairing without burying host management inside Settings.
 */
@Composable
fun HostQuickSheet(
    open: Boolean,
    onDismiss: () -> Unit,
    onOpenQrScan: () -> Unit,
    onOpenFullTailnet: () -> Unit,
    currentHostName: String? = null,
    viewModel: EmbeddedTailnetViewModel = hiltViewModel(),
) {
    if (!open) return

    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val context = LocalContext.current
    val meshPeers by viewModel.meshPeers.collectAsStateWithLifecycle()
    val meshBadges by viewModel.meshBadges.collectAsStateWithLifecycle()

    var restartTarget by remember { mutableStateOf<PeerEndpoint?>(null) }
    var aliasTarget by remember { mutableStateOf<PeerEndpoint?>(null) }
    var restartingPeerId by remember { mutableStateOf<String?>(null) }

    val onlineCount = meshPeers.count { peer ->
        meshBadges[peer.id]?.state == PeerConnectionState.CONNECTED
    }

    DsBottomSheet(
        title = null,
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .prtsTopSpecularBeam(colors.accent),
        ) {
            // Halftone PRTS sheet header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .prtsHalftone(isDark)
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrtsInvertedTag("NODES")
                Text(
                    text = "远程主机",
                    style = DsType.std14Strong,
                    color = colors.labelPrimary,
                )
                if (meshPeers.isNotEmpty()) {
                    Text(
                        text = "$onlineCount/${meshPeers.size} 在线",
                        style = DsType.mono12,
                        color = colors.onlineStatus,
                    )
                }
                Spacer(Modifier.weight(1f))
                DsIconButton(
                    icon = DsIcons.Close,
                    contentDescription = "关闭",
                    onClick = onDismiss,
                    tint = colors.labelTertiary,
                    iconSize = 18.dp,
                )
            }
            PrtsStripeBand()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (meshPeers.isEmpty()) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .prtsTopCatchlight(isDark),
                        shape = DsShapes.block,
                        color = colors.bgLayer2,
                        border = BorderStroke(1.dp, colors.borderL2),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            StateDot(
                                state = if (!currentHostName.isNullOrBlank()) StateDotState.Done else StateDotState.Idle,
                                size = 7.dp,
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = currentHostName?.takeIf { it.isNotBlank() } ?: "尚未配对多台电脑",
                                    style = DsType.std14Strong,
                                    color = colors.labelPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "点击下方「扫码添加新电脑」即可直连并聚合多机工作区",
                                    style = DsType.caption11,
                                    color = colors.labelTertiary,
                                )
                            }
                        }
                    }
                } else {
                    meshPeers.forEach { peer ->
                        val state = meshBadges[peer.id]?.state ?: PeerConnectionState.OFFLINE
                        val dotState = when (state) {
                            PeerConnectionState.CONNECTED -> StateDotState.Done
                            PeerConnectionState.CONNECTING -> StateDotState.Warning
                            PeerConnectionState.OFFLINE -> StateDotState.Idle
                        }
                        val statusText = when (state) {
                            PeerConnectionState.CONNECTED -> "在线"
                            PeerConnectionState.CONNECTING -> "连接中"
                            PeerConnectionState.OFFLINE -> "离线"
                        }
                        val cleanAddr = peer.baseUrl.removePrefix("http://").removePrefix("https://")
                        val busy = restartingPeerId == peer.id

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .prtsTopCatchlight(isDark)
                                .then(
                                    if (state == PeerConnectionState.CONNECTED) {
                                        Modifier.prtsCornerTriangle(colors.onlineStatus.copy(alpha = 0.7f), size = 5.dp)
                                    } else {
                                        Modifier
                                    },
                                ),
                            shape = DsShapes.block,
                            color = colors.bgLayer2,
                            border = BorderStroke(
                                1.dp,
                                if (state == PeerConnectionState.CONNECTED) colors.borderL2 else colors.borderL1,
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                StateDot(state = dotState, size = 7.dp)
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = peer.label,
                                            style = DsType.std14Strong,
                                            color = colors.labelPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        if (peer.shortName.isNotBlank()) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(DsShapes.chip)
                                                    .background(colors.accent.copy(alpha = 0.14f))
                                                    .border(1.dp, colors.accentBorder, DsShapes.chip)
                                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                                            ) {
                                                Text(
                                                    text = peer.shortName,
                                                    style = DsType.mono12.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                                    color = colors.accent,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                        Text(
                                            text = statusText,
                                            style = DsType.caption11,
                                            color = when (state) {
                                                PeerConnectionState.CONNECTED -> colors.onlineStatus
                                                PeerConnectionState.CONNECTING -> colors.warnLabel
                                                PeerConnectionState.OFFLINE -> colors.labelTertiary
                                            },
                                        )
                                    }
                                    Text(
                                        text = cleanAddr,
                                        style = DsType.mono12.copy(fontSize = 11.sp),
                                        color = colors.labelTertiary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                // Compact PRTS alias/codename edit button
                                Row(
                                    modifier = Modifier
                                        .clip(DsShapes.chip)
                                        .background(colors.bgLayer1)
                                        .border(1.dp, colors.borderL2, DsShapes.chip)
                                        .clickable(role = Role.Button) {
                                            aliasTarget = peer
                                        }
                                        .padding(horizontal = 7.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        DsIcons.Edit,
                                        contentDescription = "设置代号",
                                        tint = colors.labelSecondary,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = "代号",
                                        style = DsType.caption11.copy(fontWeight = FontWeight.Medium),
                                        color = colors.labelSecondary,
                                    )
                                }
                                // Compact PRTS restart button
                                Row(
                                    modifier = Modifier
                                        .clip(DsShapes.chip)
                                        .background(colors.bgLayer1)
                                        .border(1.dp, colors.borderL2, DsShapes.chip)
                                        .clickable(role = Role.Button, enabled = !busy) {
                                            restartTarget = peer
                                        }
                                        .padding(horizontal = 7.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    RestartIcon(tint = colors.labelSecondary, modifier = Modifier.size(12.dp))
                                    Text(
                                        text = if (busy) "重启中" else "重启",
                                        style = DsType.caption11.copy(fontWeight = FontWeight.Medium),
                                        color = colors.labelSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Bottom CTA block
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.bgLayer1)
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(DsShapes.ctaChamfer)
                        .background(colors.accent)
                        .clickable(role = Role.Button) {
                            onDismiss()
                            onOpenQrScan()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    QrScanIcon(tint = colors.onAccent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "扫码添加新电脑",
                        style = DsType.std14Strong,
                        color = colors.onAccent,
                    )
                }
                DsButton(
                    text = "高级 Tailscale 与手动主机管理",
                    onClick = {
                        onDismiss()
                        onOpenFullTailnet()
                    },
                    variant = DsButtonVariant.Ghost,
                    size = DsButtonSize.Small,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    aliasTarget?.let { target ->
        PeerAliasDialog(
            peer = target,
            onDismiss = { aliasTarget = null },
            onSave = { newLabel, newShort ->
                aliasTarget = null
                viewModel.updatePeerAlias(target.id, newLabel, newShort)
                val shown = newShort.trim().ifBlank { newLabel.trim().ifBlank { target.label } }
                Toast.makeText(context, "已更新主机显示为 $shown", Toast.LENGTH_SHORT).show()
            },
        )
    }

    restartTarget?.let { target ->
        DsDialog(
            onDismiss = { restartTarget = null },
            title = "重启远程主机",
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrtsWarnTag("WARN")
                Text(
                    text = target.label,
                    style = DsType.std14Strong.copy(fontFamily = FontFamily.Monospace),
                    color = colors.labelPrimary,
                )
            }
            Spacer(Modifier.height(DsSpacing.small))
            Text(
                text = "将重启 ${target.label} 上的 DSH 网关服务，正在进行的流式回复会短暂重连（约 3~5 秒）。",
                style = DsType.std14,
                color = colors.labelSecondary,
            )
            Spacer(Modifier.height(DsSpacing.medium))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DsSpacing.small, Alignment.End),
            ) {
                DsButton(
                    text = "取消",
                    onClick = { restartTarget = null },
                    variant = DsButtonVariant.Outline,
                    size = DsButtonSize.Small,
                )
                DsButton(
                    text = "确认重启",
                    onClick = {
                        val peer = target
                        restartTarget = null
                        restartingPeerId = peer.id
                        viewModel.restartPeer(peer.id) { res ->
                            restartingPeerId = null
                            res.onSuccess {
                                Toast.makeText(context, "已向 ${peer.label} 发送重启指令", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "重启请求失败", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    variant = DsButtonVariant.Attention,
                    size = DsButtonSize.Small,
                )
            }
        }
    }
}

/**
 * Reusable PRTS / Rhine dialog for customizing a paired host's full name and short abbreviation/codename.
 * The short codename is shown in sidebar host filter tabs, workspace host badges, and the "+ 新会话" dock.
 */
@Composable
fun PeerAliasDialog(
    peer: PeerEndpoint,
    onDismiss: () -> Unit,
    onSave: (label: String, shortName: String) -> Unit,
) {
    val colors = DsTheme.colors
    var labelText by remember(peer.id, peer.label) { mutableStateOf(peer.label) }
    var shortText by remember(peer.id, peer.shortName) { mutableStateOf(peer.shortName) }

    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = colors.bgLayer2,
        unfocusedContainerColor = colors.bgLayer2,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        focusedTextColor = colors.labelPrimary,
        unfocusedTextColor = colors.labelPrimary,
        cursorColor = colors.accent,
    )

    DsDialog(
        onDismiss = onDismiss,
        title = "编辑主机名称与代号",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(DsSpacing.small)) {
            Text(
                text = "完整名称",
                style = DsType.caption11.copy(fontWeight = FontWeight.Medium),
                color = colors.labelSecondary,
            )
            TextField(
                value = labelText,
                onValueChange = { labelText = it.take(32) },
                singleLine = true,
                placeholder = { Text(peer.label, style = DsType.std14, color = colors.labelTertiary) },
                textStyle = DsType.std14,
                colors = fieldColors,
                shape = DsShapes.control,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors.borderL2, DsShapes.control),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "缩写 / 代号（侧栏标签与工作区徽标优先显示，留空则显示完整名称）",
                style = DsType.caption11,
                color = colors.labelTertiary,
            )
            TextField(
                value = shortText,
                onValueChange = { shortText = it.take(12) },
                singleLine = true,
                placeholder = { Text("例如：Dell / Ubu / 家 / Lpt", style = DsType.std14, color = colors.labelTertiary) },
                textStyle = DsType.mono12.copy(fontSize = 14.sp),
                colors = fieldColors,
                shape = DsShapes.control,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors.borderL2, DsShapes.control),
            )
            Spacer(Modifier.height(DsSpacing.tiny))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DsSpacing.small, Alignment.End),
            ) {
                DsButton(
                    text = "取消",
                    onClick = onDismiss,
                    variant = DsButtonVariant.Outline,
                    size = DsButtonSize.Small,
                )
                DsButton(
                    text = "保存",
                    onClick = { onSave(labelText.trim().ifBlank { peer.label }, shortText.trim()) },
                    variant = DsButtonVariant.Info,
                    size = DsButtonSize.Small,
                )
            }
        }
    }
}

/**
 * Full-screen 1-tap QR scanner host that pairs directly into PeerMesh and reconnects.
 */
@Composable
fun DirectQrScanOverlay(
    open: Boolean,
    onDismiss: () -> Unit,
    onFallbackManual: () -> Unit,
    viewModel: EmbeddedTailnetViewModel = hiltViewModel(),
) {
    if (!open) return
    val context = LocalContext.current
    BackHandler(onBack = onDismiss)
    QrScanSheet(
        onClose = onDismiss,
        onTypeCode = {
            onDismiss()
            onFallbackManual()
        },
        onDecoded = { raw ->
            onDismiss()
            viewModel.pairFromQr(raw) { res ->
                res.onSuccess { peer ->
                    Toast.makeText(context, "已配对并连接 ${peer.label}", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "配对失败", Toast.LENGTH_LONG).show()
                }
            }
        },
    )
}
