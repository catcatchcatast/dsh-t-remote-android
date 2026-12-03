package com.labteto.dshmobile.tailnet

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.labteto.dshmobile.connection.ConnectMode
import com.labteto.dshmobile.connection.ConnectionManager
import com.labteto.dshmobile.connection.HostsStore
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerEndpoint
import com.labteto.dshmobile.ui.components.DsButton
import com.labteto.dshmobile.ui.components.DsButtonSize
import com.labteto.dshmobile.ui.components.DsButtonVariant
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.screens.pair.QrScanSheet
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltViewModel
class EmbeddedTailnetViewModel @Inject constructor(
    private val manager: TailnetManager,
    private val peerMeshManager: PeerMeshManager,
    private val connectionManager: ConnectionManager,
    private val hostsStore: HostsStore,
    private val okHttpClient: OkHttpClient,
) : ViewModel() {
    val state = manager.uiState
    val meshPeers = peerMeshManager.peers
    val meshBadges = peerMeshManager.peerBadges

    fun connectMesh(onStarted: () -> Unit = {}) {
        if (peerMeshManager.peers.value.none { it.enabled }) return
        viewModelScope.launch {
            val cfg = peerMeshManager.meshHostConfig().copy(lastConnectedAt = System.currentTimeMillis())
            hostsStore.upsertHost(cfg)
            hostsStore.setSetting { it.copy(connectMode = ConnectMode.LAN) }
            connectionManager.connect(cfg)
            onStarted()
        }
    }

    fun pairFromQr(
        rawQr: String,
        onResult: (Result<PeerEndpoint>) -> Unit,
    ) {
        viewModelScope.launch {
            val res = peerMeshManager.pairFromQr(rawQr, okHttpClient)
            if (res.isSuccess) {
                connectMesh()
            }
            onResult(res)
        }
    }

    fun addManualPeer(
        id: String,
        label: String,
        baseUrl: String,
        token: String,
        onDone: () -> Unit,
    ) {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanId = id.trim().ifBlank {
            cleanUrl.substringAfter("://").substringBefore('/').substringBefore(':').substringBefore('.')
                .lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_').ifBlank { "peer" }
        }
        peerMeshManager.upsertPeer(
            PeerEndpoint(
                id = cleanId,
                label = label.trim().ifBlank { PeerMeshManager.humanizeHostId(cleanId) },
                baseUrl = cleanUrl,
                bearerToken = token.trim(),
                enabled = true,
            ),
        )
        connectMesh(onDone)
    }

    fun removePeer(peerId: String, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            peerMeshManager.removePeer(peerId)
            val remaining = peerMeshManager.peers.value.filter { it.enabled }
            if (remaining.isNotEmpty()) {
                val cfg = peerMeshManager.meshHostConfig().copy(lastConnectedAt = System.currentTimeMillis())
                hostsStore.upsertHost(cfg)
                connectionManager.connect(cfg)
            } else {
                connectionManager.disconnect()
            }
            onDone()
        }
    }

    fun restartPeer(peerId: String, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            onResult(peerMeshManager.restartPeer(peerId, okHttpClient))
        }
    }

    fun start() { viewModelScope.launch { manager.start() } }
    fun refresh() { viewModelScope.launch { manager.refresh() } }
    fun stop() { viewModelScope.launch { manager.stop() } }
    fun logout() { viewModelScope.launch { manager.logout() } }
    fun setAutoStart(enabled: Boolean) { manager.setAutoStart(enabled) }
}

@Composable
fun EmbeddedTailnetSettingsRow(
    onOpen: () -> Unit,
    viewModel: EmbeddedTailnetViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val meshPeers by viewModel.meshPeers.collectAsStateWithLifecycle()
    val meshBadges by viewModel.meshBadges.collectAsStateWithLifecycle()
    val colors = DsTheme.colors
    val onlineHosts = meshBadges.values.count { it.state == PeerConnectionState.CONNECTED }
    val summary = when {
        meshPeers.isNotEmpty() -> "已配对 ${meshPeers.size} 台电脑 · $onlineHosts 台在线"
        state.state == "running" && state.proxyReady ->
            "Tailnet 已就绪 · ${state.ips.firstOrNull() ?: "已连接"}"
        state.state == "needs_login" -> "需要登录 Tailscale"
        state.busy || state.state == "starting" -> "正在启动…"
        else -> "扫码添加电脑直连"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onOpen)
            .padding(vertical = DsSpacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (onlineHosts > 0 || (state.state == "running" && state.proxyReady)) Color(0xFF22C55E) else colors.labelTertiary),
        )
        Spacer(Modifier.width(DsSpacing.medium))
        Column(modifier = Modifier.weight(1f)) {
            Text("电脑直连 (Tailscale)", style = DsType.std14Strong, color = colors.labelPrimary)
            Text(summary, style = DsType.caption11, color = colors.labelSecondary)
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = colors.labelTertiary,
        )
    }
}

@Composable
fun EmbeddedTailnetScreen(
    onClose: () -> Unit,
    viewModel: EmbeddedTailnetViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val meshPeers by viewModel.meshPeers.collectAsStateWithLifecycle()
    val meshBadges by viewModel.meshBadges.collectAsStateWithLifecycle()
    val colors = DsTheme.colors
    val context = LocalContext.current

    var scannerOpen by remember { mutableStateOf(false) }
    var manualExpanded by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }
    var restartingId by remember { mutableStateOf<String?>(null) }
    var confirmDeletePeer by remember { mutableStateOf<PeerEndpoint?>(null) }
    var confirmRestartPeer by remember { mutableStateOf<PeerEndpoint?>(null) }

    // Collapsible manual/debug fields
    var debugUri by remember { mutableStateOf("") }
    var manualId by remember { mutableStateOf("") }
    var manualLabel by remember { mutableStateOf("") }
    var manualUrl by remember { mutableStateOf("") }
    var manualToken by remember { mutableStateOf("") }

    BackHandler(onBack = {
        if (scannerOpen) scannerOpen = false else onClose()
    })

    LaunchedEffect(state.state) {
        if (state.state == "starting" || state.state == "needs_login" || state.state == "needs_machine_auth") {
            while (true) {
                delay(2000)
                viewModel.refresh()
            }
        }
    }

    if (scannerOpen) {
        QrScanSheet(
            onClose = { scannerOpen = false },
            onTypeCode = {
                scannerOpen = false
                manualExpanded = true
            },
            onDecoded = { raw ->
                scannerOpen = false
                pairingBusy = true
                viewModel.pairFromQr(raw) { res ->
                    pairingBusy = false
                    res.onSuccess { peer ->
                        Toast.makeText(context, "已配对并连接 ${peer.label}", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "配对失败", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
        return
    }

    Surface(modifier = Modifier.fillMaxSize(), color = colors.bgBase) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = DsSpacing.comfortable, vertical = DsSpacing.medium),
            verticalArrangement = Arrangement.spacedBy(DsSpacing.medium),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DsIconButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    onClick = onClose,
                    tint = colors.labelPrimary,
                )
                Spacer(Modifier.width(DsSpacing.small))
                Text(
                    "电脑直连",
                    style = DsType.display24,
                    color = colors.labelPrimary,
                    modifier = Modifier.weight(1f),
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(DsSpacing.medium),
            ) {
                // 1. Primary card: Paired computers (scan to add, one-tap restart/delete with confirm)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.bgLayer1,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(DsSpacing.comfortable),
                        verticalArrangement = Arrangement.spacedBy(DsSpacing.small),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "已配对电脑",
                                style = DsType.std14Strong,
                                color = colors.labelPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            DsButton(
                                text = if (pairingBusy) "配对中…" else "扫码添加",
                                onClick = { scannerOpen = true },
                                enabled = !pairingBusy,
                                icon = Icons.Default.QrCodeScanner,
                                size = DsButtonSize.Small,
                            )
                        }

                        if (meshPeers.isEmpty()) {
                            Text(
                                "在电脑端 DSH 设置 → 远程主机点击“手机扫码配对”，扫码即可自动完成配置，无需手动输入。",
                                style = DsType.small13,
                                color = colors.labelSecondary,
                            )
                        } else {
                            meshPeers.forEachIndexed { idx, peer ->
                                if (idx > 0) HorizontalDivider(color = colors.borderL1)
                                val badgeState = meshBadges[peer.id]?.state ?: PeerConnectionState.OFFLINE
                                val dotColor = when (badgeState) {
                                    PeerConnectionState.CONNECTED -> Color(0xFF22C55E)
                                    PeerConnectionState.CONNECTING -> Color(0xFFF59E0B)
                                    PeerConnectionState.OFFLINE -> colors.labelTertiary
                                }
                                val isRestarting = restartingId == peer.id
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(dotColor),
                                    )
                                    Text(
                                        text = peer.label,
                                        style = DsType.std14,
                                        color = colors.labelPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    DsButton(
                                        text = if (isRestarting) "重启中" else "重启",
                                        onClick = { confirmRestartPeer = peer },
                                        enabled = !isRestarting,
                                        variant = DsButtonVariant.Outline,
                                        size = DsButtonSize.Small,
                                        icon = Icons.Default.Refresh,
                                    )
                                    DsIconButton(
                                        icon = Icons.Default.DeleteOutline,
                                        contentDescription = "删除 ${peer.label}",
                                        onClick = { confirmDeletePeer = peer },
                                        tint = colors.error,
                                        iconSize = 18.dp,
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(DsSpacing.small)) {
                                DsButton(
                                    text = "连接全部电脑",
                                    onClick = { viewModel.connectMesh(onStarted = onClose) },
                                    size = DsButtonSize.Small,
                                )
                            }
                        }
                    }
                }

                // 2. Compact Embedded Tailnet status card
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.bgLayer1,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(DsSpacing.comfortable),
                        verticalArrangement = Arrangement.spacedBy(DsSpacing.small),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (state.proxyReady) Color(0xFF22C55E) else colors.labelTertiary),
                            )
                            Text(
                                "内置 Tailscale",
                                style = DsType.std14Strong,
                                color = colors.labelPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (state.proxyReady) "运行中" else state.state,
                                style = DsType.caption11,
                                color = if (state.proxyReady) Color(0xFF22C55E) else colors.labelTertiary,
                            )
                        }
                        if (state.ips.isNotEmpty()) {
                            Text(state.ips.first(), style = DsType.caption11, color = colors.labelTertiary)
                        }
                        state.error?.let { err ->
                            Text(err, style = DsType.small13, color = colors.warnLabel)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(DsSpacing.small)) {
                            if (state.state == "stopped") {
                                DsButton(
                                    text = if (state.busy) "启动中…" else "启动",
                                    onClick = { viewModel.start() },
                                    enabled = !state.busy,
                                    size = DsButtonSize.Small,
                                )
                            } else {
                                DsButton(
                                    text = "刷新",
                                    onClick = { viewModel.refresh() },
                                    enabled = !state.busy,
                                    variant = DsButtonVariant.Outline,
                                    size = DsButtonSize.Small,
                                )
                                DsButton(
                                    text = "停止",
                                    onClick = { viewModel.stop() },
                                    enabled = !state.busy,
                                    variant = DsButtonVariant.Outline,
                                    size = DsButtonSize.Small,
                                )
                                DsButton(
                                    text = "退出账号",
                                    onClick = { viewModel.logout() },
                                    enabled = !state.busy,
                                    variant = DsButtonVariant.Danger,
                                    size = DsButtonSize.Small,
                                )
                            }
                        }
                        state.authUrl?.let { url ->
                            DsButton(
                                text = "在浏览器登录 Tailscale",
                                onClick = {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                },
                                size = DsButtonSize.Small,
                            )
                        }
                        HorizontalDivider(color = colors.borderL1)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "打开应用时自动启动 Tailscale",
                                style = DsType.small13,
                                color = colors.labelSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = state.autoStart,
                                onCheckedChange = { viewModel.setAutoStart(it) },
                            )
                        }
                    }
                }

                // 3. Collapsible Manual / Debug Pairing section (hidden by default)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.bgLayer1,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(DsSpacing.comfortable),
                        verticalArrangement = Arrangement.spacedBy(DsSpacing.small),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { manualExpanded = !manualExpanded }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "手动配对（调试）",
                                style = DsType.small13,
                                color = colors.labelSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (manualExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = colors.labelTertiary,
                            )
                        }
                        if (manualExpanded) {
                            OutlinedTextField(
                                value = debugUri,
                                onValueChange = { debugUri = it },
                                label = { Text("粘贴配对链接 (dsh-peer://...)", style = DsType.caption11) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            DsButton(
                                text = "解析链接并配对",
                                onClick = {
                                    pairingBusy = true
                                    viewModel.pairFromQr(debugUri) { res ->
                                        pairingBusy = false
                                        res.onSuccess { peer ->
                                            debugUri = ""
                                            Toast.makeText(context, "已配对 ${peer.label}", Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, err.message ?: "链接解析失败", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                enabled = debugUri.isNotBlank() && !pairingBusy,
                                variant = DsButtonVariant.Outline,
                                size = DsButtonSize.Small,
                            )
                            HorizontalDivider(color = colors.borderL1)
                            OutlinedTextField(
                                value = manualLabel,
                                onValueChange = { manualLabel = it },
                                label = { Text("显示名称（如 Laptop）", style = DsType.caption11) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = manualId,
                                onValueChange = { manualId = it },
                                label = { Text("主机 ID（选填，自动生成）", style = DsType.caption11) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = manualUrl,
                                onValueChange = { manualUrl = it },
                                label = { Text("地址（https://...:58942）", style = DsType.caption11) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = manualToken,
                                onValueChange = { manualToken = it },
                                label = { Text("Bearer Token", style = DsType.caption11) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            DsButton(
                                text = "手动添加并连接",
                                onClick = {
                                    viewModel.addManualPeer(manualId, manualLabel, manualUrl, manualToken) {
                                        manualId = ""
                                        manualLabel = ""
                                        manualUrl = ""
                                        manualToken = ""
                                        Toast.makeText(context, "已添加电脑", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = manualUrl.startsWith("http://") || manualUrl.startsWith("https://"),
                                variant = DsButtonVariant.Outline,
                                size = DsButtonSize.Small,
                            )
                        }
                    }
                }
            }
        }
    }

    // Secondary confirmation dialog for deleting a paired computer
    confirmDeletePeer?.let { peer ->
        AlertDialog(
            onDismissRequest = { confirmDeletePeer = null },
            title = { Text("删除 ${peer.label}？", style = DsType.std14Strong, color = colors.labelPrimary) },
            text = {
                Text(
                    "将从手机移除该电脑连接记录，不会停止电脑上的 DSH 或删除会话，随时可重新扫码配对。",
                    style = DsType.small13,
                    color = colors.labelSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeletePeer = null
                        viewModel.removePeer(peer.id) {
                            Toast.makeText(context, "已删除 ${peer.label}", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text("确认删除", color = colors.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeletePeer = null }) { Text("取消") }
            },
        )
    }

    // Confirmation dialog for restarting DSH on a paired computer
    confirmRestartPeer?.let { peer ->
        AlertDialog(
            onDismissRequest = { confirmRestartPeer = null },
            title = { Text("重启 ${peer.label} 的 DSH？", style = DsType.std14Strong, color = colors.labelPrimary) },
            text = {
                Text(
                    "将远程重启该电脑上的 DSH 服务，该电脑进行中的会话会短暂中断，其他电脑不受影响。",
                    style = DsType.small13,
                    color = colors.labelSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestartPeer = null
                        restartingId = peer.id
                        viewModel.restartPeer(peer.id) { res ->
                            restartingId = null
                            res.onSuccess {
                                Toast.makeText(context, "已请求重启 ${peer.label} 的 DSH", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "重启失败", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                ) { Text("确认重启") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestartPeer = null }) { Text("取消") }
            },
        )
    }
}
