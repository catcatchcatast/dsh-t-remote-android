package com.labteto.dshmobile.ui.screens.main

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.connection.ConnectionUiState
import com.labteto.dshmobile.connection.HarnessConnection
import com.labteto.dshmobile.connection.HostConfig
import com.labteto.dshmobile.core.session.AssistantMessageNode
import com.labteto.dshmobile.core.session.ChatBlock
import com.labteto.dshmobile.core.session.ConversationSnapshot
import com.labteto.dshmobile.core.session.UserMessageNode
import com.labteto.dshmobile.core.wire.DshApiClient
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.HostGeneration
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.dto.ModelCatalogModel
import com.labteto.dshmobile.core.wire.dto.ModelProviderGroup
import com.labteto.dshmobile.core.wire.dto.ModelSelection
import com.labteto.dshmobile.core.wire.dto.PermissionSelect
import com.labteto.dshmobile.core.wire.dto.PresetOption
import com.labteto.dshmobile.core.wire.dto.RemoteEventFrame
import com.labteto.dshmobile.core.wire.dto.SessionModelsValue
import com.labteto.dshmobile.core.wire.dto.WorkspaceFileStat
import com.labteto.dshmobile.data.KeyValueStore
import com.labteto.dshmobile.data.LastSessionStore
import com.labteto.dshmobile.data.SessionRow
import com.labteto.dshmobile.data.SessionStore
import com.labteto.dshmobile.data.StorePlatform
import com.labteto.dshmobile.data.WorkspaceRow
import com.labteto.dshmobile.ui.LocalSessionStore
import com.labteto.dshmobile.ui.components.DsButton
import com.labteto.dshmobile.ui.components.DsButtonSize
import com.labteto.dshmobile.ui.components.DsButtonVariant
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.DsSegment
import com.labteto.dshmobile.ui.components.DsSegmented
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.LocalWorkspaceImage
import com.labteto.dshmobile.ui.components.MascotMark
import com.labteto.dshmobile.ui.components.MascotState
import com.labteto.dshmobile.ui.screens.main.preview.FileCommands
import com.labteto.dshmobile.ui.screens.main.preview.PreviewActions
import com.labteto.dshmobile.ui.screens.main.preview.PreviewFrame
import com.labteto.dshmobile.ui.screens.main.preview.PreviewHeader
import com.labteto.dshmobile.ui.screens.main.preview.typeFromName
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import com.labteto.dshmobile.ui.theme.DshTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText

/**
 * Purely synthetic demo screenshot generator for README documentation.
 * Contains zero personal hostnames, project names, file paths, or real user data.
 */
class ReadmeDemoCaptureTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setChineseLocale() {
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        val res = context.resources
        val cfg = android.content.res.Configuration(res.configuration)
        cfg.setLocale(Locale.SIMPLIFIED_CHINESE)
        @Suppress("DEPRECATION")
        res.updateConfiguration(cfg, res.displayMetrics)
        compose.runOnUiThread {
            val w = compose.activity.window
            WindowCompat.setDecorFitsSystemWindows(w, false)
            val ctrl = WindowCompat.getInsetsController(w, w.decorView)
            ctrl.isAppearanceLightStatusBars = true
            ctrl.isAppearanceLightNavigationBars = true
        }
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        Thread.sleep(900)
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val bmp = uiAuto.takeScreenshot() ?: error("takeScreenshot returned null for $name")
        val dir = context.getExternalFilesDir("readme_demo") ?: context.cacheDir
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
    }

    /** Generates a crisp 1280x720 purely synthetic Tailnet multi-host architecture diagram bitmap. */
    private fun createSyntheticArchDiagram(): Bitmap {
        val w = 1280
        val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        // Warm architectural paper background
        c.drawColor(android.graphics.Color.parseColor("#FAF8F4"))

        // Subtle dot grid
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#E5E0D5")
        }
        var gx = 32f
        while (gx < w) {
            var gy = 32f
            while (gy < h) {
                c.drawCircle(gx, gy, 1.8f, dotPaint)
                gy += 32f
            }
            gx += 32f
        }

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#1B1A17")
            textSize = 34f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#6B6862")
            textSize = 22f
            typeface = Typeface.MONOSPACE
        }
        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            style = Paint.Style.FILL
        }
        val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#D6D0C4")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val accentStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#D95D39")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val tealPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#2A9D8F")
            style = Paint.Style.FILL
        }
        val orangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#D95D39")
            style = Paint.Style.FILL
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#2A9D8F")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        val nodeTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#1B1A17")
            textSize = 26f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val nodeSub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#6B6862")
            textSize = 20f
            typeface = Typeface.MONOSPACE
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#2A9D8F")
            textSize = 20f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // Header
        c.drawText("Multi-Host Tailnet Topology", 56f, 82f, titlePaint)
        c.drawText("Embedded tsnet (No System VPN) · PeerMesh Multiplexer", 56f, 118f, subtitlePaint)

        // Left: Android Client Card
        val phoneRect = RectF(64f, 220f, 384f, 520f)
        c.drawRoundRect(phoneRect, 20f, 20f, cardFill)
        c.drawRoundRect(phoneRect, 20f, 20f, accentStroke)
        c.drawCircle(98f, 266f, 9f, orangePaint)
        c.drawText("Android Client", 120f, 275f, nodeTitle)
        c.drawText("tsnet SOCKS5 :1055", 94f, 326f, nodeSub)
        c.drawText("100.64.0.12", 94f, 362f, badgeText)
        c.drawText("• PeerMesh Fan-out", 94f, 418f, nodeSub)
        c.drawText("• Inline Workspace Img", 94f, 454f, nodeSub)
        c.drawText("• A2UI 0.5.18 Stream", 94f, 490f, nodeSub)

        // Center Hub Pill
        val hubRect = RectF(460f, 322f, 700f, 418f)
        c.drawRoundRect(hubRect, 48f, 48f, cardFill)
        c.drawRoundRect(hubRect, 48f, 48f, cardStroke)
        c.drawText("Tailnet HTTPS", 500f, 365f, nodeTitle)
        c.drawText("Mux :58942", 522f, 398f, nodeSub)

        // Connectors
        c.drawLine(384f, 370f, 460f, 370f, linePaint)
        val hosts = listOf(
            Triple("Host A · Dev", "dsh-remote-hosts · 28 ms", 170f),
            Triple("Host B · Build", "dsh-remote-hosts · 34 ms", 322f),
            Triple("Host C · Lab", "dsh-remote-hosts · 41 ms", 474f),
        )
        for ((label, sub, topY) in hosts) {
            val midY = topY + 56f
            val r = RectF(800f, topY, 1216f, topY + 112f)
            c.drawLine(700f, 370f, 750f, 370f, linePaint)
            c.drawLine(750f, 370f, 750f, midY, linePaint)
            c.drawLine(750f, midY, 800f, midY, linePaint)
            c.drawRoundRect(r, 16f, 16f, cardFill)
            c.drawRoundRect(r, 16f, 16f, cardStroke)
            c.drawCircle(832f, topY + 42f, 8f, tealPaint)
            c.drawText(label, 854f, topY + 50f, nodeTitle)
            c.drawText(sub, 854f, topY + 86f, nodeSub)
        }

        // Footer bar
        c.drawText("Status: 3/3 Online · Direct WireGuard Path · Zero VPN Slot", 56f, 668f, subtitlePaint)
        return bmp
    }

    private fun buildDemoSessionStore(): SessionStore {
        val memoryKv = object : KeyValueStore {
            private val map = HashMap<String, String>()
            override fun getString(key: String): String? = map[key]
            override fun edit(changes: Map<String, String?>) {
                changes.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
        val platform = object : StorePlatform {
            override val noCurrentGoalMessage = "未设置目标"
            override val migrationRequiredMessage = "需要迁移"
            override val subagentReadOnlyMessage = "子代理会话只读"
            override val timeZoneId = "Asia/Shanghai"
            override val timeZoneOffsetSeconds = 8 * 3600
            override val languageTag = "zh-CN"
            override val language = "zh"
            override val appVersion = "0.25.2"
            override val pluginOperationStore = memoryKv
            override val composerDraftStore = memoryKv
            override fun log(message: String, throwable: Throwable?) = Unit
        }
        val demoHost = HostConfig(
            id = "mesh",
            name = "PeerMesh",
            host = "100.64.0.10",
            port = 58942,
            useTls = true,
        )
        val conn = object : HarnessConnection {
            override val state: StateFlow<ConnectionUiState> = MutableStateFlow(
                ConnectionUiState(
                    phase = ConnectionPhase.CONNECTED,
                    host = demoHost,
                    hasConnected = true,
                    connectedGeneration = 1,
                ),
            )
            override suspend fun connect(config: HostConfig) = Unit
            override fun disconnect() = Unit
            override val generation: HostGeneration? = null
            override val connectedApi: DshApiClient? = null
            override val eventFrames: SharedFlow<RemoteEventFrame> = MutableSharedFlow()
            override fun reconnectIfNeeded() = Unit
        }
        val last = object : LastSessionStore {
            override suspend fun lastSessionId(host: HostConfig): String? = "s1__host-a"
            override suspend fun setLastSessionId(hostKey: String, sessionId: String) = Unit
        }

        val store = SessionStore(platform, conn, last)
        val now = System.currentTimeMillis()
        val sessions = listOf(
            SessionRow(
                sessionId = "s1__host-a",
                title = "优化多主机并行拉取与超时重试",
                running = true,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/dsh-t-remote",
                agentPreset = null,
                updatedAt = now - 2 * 60_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s2__host-a",
                title = "支持对话内嵌工作区图片直显",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/dsh-t-remote",
                agentPreset = null,
                updatedAt = now - 18 * 60_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s3__host-b",
                title = "排查分布式事务回滚与幂等键",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/order-service",
                agentPreset = null,
                updatedAt = now - 62 * 60_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s4__host-b",
                title = "升级网关限流中间件至 v2.4",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/order-service",
                agentPreset = null,
                updatedAt = now - 3 * 3600_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s5__host-b",
                title = "补充压测基线与慢查询索引",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/order-service",
                agentPreset = null,
                updatedAt = now - 6 * 3600_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s6__host-c",
                title = "重构架构流程图与 API 示例",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/docs-portal",
                agentPreset = null,
                updatedAt = now - 24 * 3600_000L,
                pendingInteraction = null,
            ),
            SessionRow(
                sessionId = "s7__host-c",
                title = "修复暗色模式代码块对比度",
                running = false,
                blank = false,
                parentSessionId = null,
                origin = null,
                cwd = "/workspace/docs-portal",
                agentPreset = null,
                updatedAt = now - 48 * 3600_000L,
                pendingInteraction = null,
            ),
        )
        val workspaces = listOf(
            WorkspaceRow(
                workspaceId = "ws1__host-a",
                path = "/workspace/dsh-t-remote",
                title = "dsh-t-remote",
                sessionIds = listOf("s1__host-a", "s2__host-a"),
                updatedAtEpoch = now - 2 * 60_000L,
            ),
            WorkspaceRow(
                workspaceId = "ws2__host-b",
                path = "/workspace/order-service",
                title = "order-service",
                sessionIds = listOf("s3__host-b", "s4__host-b", "s5__host-b"),
                updatedAtEpoch = now - 62 * 60_000L,
            ),
            WorkspaceRow(
                workspaceId = "ws3__host-c",
                path = "/workspace/docs-portal",
                title = "docs-portal",
                sessionIds = listOf("s6__host-c", "s7__host-c"),
                updatedAtEpoch = now - 24 * 3600_000L,
            ),
        )

        @Suppress("UNCHECKED_CAST")
        fun <T> setFlow(fieldName: String, value: T) {
            val f = SessionStore::class.java.getDeclaredField(fieldName)
            f.isAccessible = true
            (f.get(store) as MutableStateFlow<T>).value = value
        }
        setFlow("_sessions", sessions)
        setFlow("_workspaces", workspaces)
        setFlow("_currentSessionId", "s1__host-a")
        setFlow("_activeHostId", "host-a")
        setFlow("_baselineSettled", true)
        return store
    }

    @Test
    fun capture01ConnectTailnet() {
        val peers = listOf(
            "Host-A · Dev" to Color(0xFF22C55E),
            "Host-B · Build" to Color(0xFF22C55E),
            "Host-C · Lab" to Color(0xFF22C55E),
        )
        compose.setContent {
            DshTheme {
                val colors = DsTheme.colors
                Surface(Modifier.fillMaxSize(), color = colors.bgBase) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding()
                            .padding(horizontal = DsSpacing.large, vertical = DsSpacing.large),
                        verticalArrangement = Arrangement.spacedBy(DsSpacing.large),
                    ) {
                        // ConnectHeader matching production ConnectContent
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(DsSpacing.medium),
                        ) {
                            MascotMark(state = MascotState.Idle, size = 40.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("连接到 harness", style = DsType.display24, color = colors.labelPrimary)
                                Text(
                                    "在手机上显示电脑上运行的 harness。",
                                    style = DsType.small13,
                                    color = colors.labelSecondary,
                                )
                            }
                            DsIconButton(
                                icon = DsIcons.Settings,
                                contentDescription = "设置",
                                onClick = {},
                                tint = colors.labelSecondary,
                            )
                        }

                        // Mode segmented tabs
                        DsSegmented(
                            segments = listOf(
                                DsSegment("local", "本机"),
                                DsSegment("scan", "扫码"),
                            ),
                            selectedKey = "scan",
                            onSelect = {},
                            role = Role.Tab,
                            stretch = true,
                            minSegmentHeight = 40.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        // Card 1: Paired Computers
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
                                        text = "扫码添加",
                                        onClick = {},
                                        icon = Icons.Default.QrCodeScanner,
                                        size = DsButtonSize.Small,
                                    )
                                }
                                peers.forEachIndexed { idx, (label, dotColor) ->
                                    if (idx > 0) HorizontalDivider(color = colors.borderL1)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                                        Text(
                                            text = label,
                                            style = DsType.std14,
                                            color = colors.labelPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        DsButton(
                                            text = "重启",
                                            onClick = {},
                                            variant = DsButtonVariant.Outline,
                                            size = DsButtonSize.Small,
                                            icon = Icons.Default.Refresh,
                                        )
                                        DsIconButton(
                                            icon = Icons.Default.DeleteOutline,
                                            contentDescription = "删除",
                                            onClick = {},
                                            tint = colors.error,
                                            iconSize = 18.dp,
                                        )
                                    }
                                }
                                Spacer(Modifier.height(4.dp))
                                DsButton(
                                    text = "连接全部电脑",
                                    onClick = {},
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Card 2: Embedded Tailscale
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
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF22C55E)))
                                    Text(
                                        "内置 Tailscale",
                                        style = DsType.std14Strong,
                                        color = colors.labelPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text("运行中", style = DsType.caption11, color = Color(0xFF22C55E))
                                }
                                Text("100.64.0.12 (tailnet)", style = DsType.mono12, color = colors.labelTertiary)
                                Row(horizontalArrangement = Arrangement.spacedBy(DsSpacing.small)) {
                                    DsButton("刷新", onClick = {}, variant = DsButtonVariant.Outline, size = DsButtonSize.Small)
                                    DsButton("停止", onClick = {}, variant = DsButtonVariant.Outline, size = DsButtonSize.Small)
                                    DsButton("退出账号", onClick = {}, variant = DsButtonVariant.Danger, size = DsButtonSize.Small)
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
                                    Switch(checked = true, onCheckedChange = {})
                                }
                            }
                        }
                    }
                }
            }
        }
        saveScreenshot("01-connect-tailnet.png")
    }

    @Test
    fun capture02MultiHostDrawer() {
        val store = buildDemoSessionStore()
        val prefs = object : SessionDrawerPrefs {
            override val sessionSort: Flow<String> = flowOf("project")
            override suspend fun setSessionSort(value: String) = Unit
            override fun ungroupedOrder(hostKey: String?): Flow<List<String>> = flowOf(emptyList())
            override suspend fun setUngroupedOrder(hostKey: String, ids: List<String>) = Unit
            override fun collapsedProjects(hostKey: String?): Flow<Set<String>> = flowOf(emptySet())
            override suspend fun setProjectCollapsed(hostKey: String, projectKey: String, collapsed: Boolean) = Unit
        }
        val calendar = object : DrawerCalendar {
            override fun dayOf(epochMs: Long): Long = epochMs / 86_400_000L
            @Composable override fun label(day: Long): String = "今天"
        }
        val badges = linkedMapOf(
            "host-a" to HostBadgeInfo("host-a", "Host-A", PeerConnectionState.CONNECTED, "Host-A"),
            "host-b" to HostBadgeInfo("host-b", "Host-B", PeerConnectionState.CONNECTED, "Host-B"),
            "host-c" to HostBadgeInfo("host-c", "Host-C", PeerConnectionState.CONNECTED, "Host-C"),
        )
        val dialogs = SessionDrawerDialogs()

        compose.setContent {
            DshTheme {
                CompositionLocalProvider(LocalSessionStore provides store) {
                    SessionDrawer(
                        prefs = prefs,
                        calendar = calendar,
                        dialogs = dialogs,
                        onClose = {},
                        onOpenSettings = {},
                        onOpenAutomations = null,
                        announceMove = { _, _ -> },
                        projects = null,
                        hostBadges = badges,
                        onOpenHosts = {},
                        onOpenQrScan = {},
                    )
                }
            }
        }
        saveScreenshot("02-multihost-drawer.png")
    }

    @Test
    fun capture03InlineImagesChat() {
        val diagramBitmap: ImageBitmap = createSyntheticArchDiagram().asImageBitmap()
        val models = SessionModelsValue(
            current = ModelSelection(provider = "deepseek", model = "deepseek-chat"),
            routable = true,
            groups = listOf(
                ModelProviderGroup("deepseek", "DeepSeek", listOf(ModelCatalogModel("deepseek-chat", "DeepSeek-V3.2"))),
            ),
        )
        val perms = PermissionSelect(
            currentValue = "full",
            options = listOf(
                PresetOption(value = "full", name = "完全权限"),
                PresetOption(value = "workspace-write", name = "工作区写入"),
            ),
        )
        val assistantMarkdown = """
            已完成多主机聚合架构梳理，核心配置保存在 [gateway-config.yaml](file:///D:/workspace/demo-app/deploy/gateway-config.yaml)，实时拓扑图如下：

            ![多主机聚合架构示意图](D:/workspace/demo-app/docs/arch-topology.png)

            ### 核对要点
            - **零系统 VPN**：应用内置 `tsnet` 回环代理，与其他代理软件互不冲突。
            - **多机流式聚合**：支持同时连接多台电脑，按项目最近活跃会话排序。
        """.trimIndent()

        val snapshot = ConversationSnapshot(
            sessionId = "demo-s1",
            nodes = listOf(
                UserMessageNode(
                    seq = 1L,
                    messageId = "u1",
                    blocks = listOf(ChatBlock("text", "请生成多主机聚合架构示意图，并附上配置文件链接。")),
                    sourceKind = "user",
                ),
                AssistantMessageNode(
                    seq = 2L,
                    messageId = "a1",
                    turn = 1,
                    step = 1,
                    blocks = listOf(ChatBlock("text", assistantMarkdown)),
                ),
            ),
            running = false,
        )

        compose.setContent {
            DshTheme {
                val colors = DsTheme.colors
                CompositionLocalProvider(
                    LocalWorkspaceImage provides { _, alt, _ ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .clip(DsShapes.block)
                                .background(colors.bgLayer1)
                                .border(1.dp, colors.borderL1, DsShapes.block),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = diagramBitmap,
                                contentDescription = alt,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                ) {
                    Surface(Modifier.fillMaxSize(), color = colors.bgBase) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                            ChatTopBar(
                                title = "重构架构流程图与 API 示例",
                                running = false,
                                models = models,
                                agentPresetLabel = null,
                                subagentCount = 0,
                                detailsOpen = false,
                                tab = ChatTab.Chat,
                                fileCount = 2,
                                needsYou = false,
                                onOpenDrawer = {},
                                onOpenModels = {},
                                onOpenHistory = {},
                                onOpenPresets = {},
                                onOpenSubagents = {},
                                onOpenDetails = {},
                                onTabChange = {},
                                onOpenWorkspace = {},
                                workspaceEnabled = true,
                                historyEnabled = true,
                                sessionOpen = true,
                                modelsEnabled = true,
                                showTabs = false,
                                tabsVisible = false,
                            )
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                ChatTranscript(
                                    conversation = snapshot,
                                    loading = false,
                                    loadingOlder = false,
                                    loadOlderFailed = false,
                                    context = ChatNodeContext(
                                        nodes = snapshot.nodes,
                                        running = false,
                                        cwd = "D:/workspace/demo-app",
                                    ),
                                    listState = rememberLazyListState(),
                                    onLoadOlder = {},
                                )
                            }
                            Composer(
                                draft = "",
                                onDraftChange = {},
                                attachments = emptyList(),
                                onRemoveAttachment = {},
                                onRetryAttachment = {},
                                permissions = perms,
                                pendingPermission = null,
                                onPermissionPick = {},
                                contextBreakdown = null,
                                contextPressure = null,
                                running = false,
                                enabled = true,
                                submitting = false,
                                onOpenSheet = {},
                                onAttachFile = {},
                                onAddReference = {},
                                onSend = {},
                                onStop = {},
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("重构架构流程图与 API 示例").assertExists()
        compose.onNodeWithText("请生成多主机聚合架构示意图，并附上配置文件链接。").assertExists()
        saveScreenshot("03-inline-images.png")
    }

    @Test
    fun capture04WorkspacePreview() {
        val diagramBitmap: ImageBitmap = createSyntheticArchDiagram().asImageBitmap()
        val tab = PreviewTab("docs/diagrams/arch-topology.png").apply {
            stat = WorkspaceFileStat(
                absolutePath = "D:/workspace/demo-app/docs/diagrams/arch-topology.png",
                version = "v1",
                bytes = 151_756L,
            )
            type = typeFromName(path)
            detail = "1280 × 720"
        }
        val actions = PreviewActions(canSave = true, saving = false, onSave = {}, onOpenFull = {})
        val commands = FileCommands(onCopy = null, onCopyPath = {}, onRefresh = {}, onClose = {})

        compose.setContent {
            DshTheme {
                val colors = DsTheme.colors
                Surface(Modifier.fillMaxSize(), color = colors.bgBase) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding(),
                    ) {
                        // Workspace top bar
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DsSpacing.small, vertical = DsSpacing.xsmall),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DsIconButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "返回",
                                onClick = {},
                            )
                            Column(Modifier.weight(1f).padding(horizontal = DsSpacing.xsmall)) {
                                Text("工作区", style = DsType.large20, color = colors.labelPrimary, maxLines = 1)
                                Text("D:\\workspace\\demo-app", style = DsType.mono12, color = colors.labelTertiary, maxLines = 1)
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = DsSpacing.comfortable, vertical = DsSpacing.small),
                            verticalArrangement = Arrangement.spacedBy(DsSpacing.medium),
                        ) {
                            DsSegmented(
                                segments = listOf(
                                    DsSegment("files", "文件"),
                                    DsSegment("preview", "预览 · 1"),
                                    DsSegment("terminal", "终端"),
                                    DsSegment("browser", "浏览器"),
                                ),
                                selectedKey = "preview",
                                onSelect = {},
                                role = Role.Tab,
                                stretch = true,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            // Open preview file chip
                            Row {
                                Box(
                                    modifier = Modifier
                                        .clip(DsShapes.chip)
                                        .background(colors.accent.copy(alpha = 0.12f))
                                        .border(1.dp, colors.accent.copy(alpha = 0.4f), DsShapes.chip)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text("arch-topology.png", style = DsType.small13Strong, color = colors.accent)
                                }
                            }

                            PreviewHeader(tab = tab, actions = actions, commands = commands)

                            PreviewFrame(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                background = colors.bgLayer1,
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxSize().padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = diagramBitmap,
                                        contentDescription = "arch-topology.png",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        saveScreenshot("04-workspace-preview.png")
    }

    private fun findWebView(root: android.view.View): WebView? {
        if (root is WebView) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun evalJs(webView: WebView, script: String): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        webView.post {
            webView.evaluateJavascript(script) { value ->
                out.set(value ?: "")
                latch.countDown()
            }
        }
        assertTrue("JS eval timed out", latch.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    private fun waitForWebView(expr: String, timeoutMs: Long = 20_000L): WebView {
        val rootView = InstrumentationRegistry.getInstrumentation().run {
            var v: android.view.View? = null
            runOnMainSync {
                val wmClass = Class.forName("android.view.WindowManagerGlobal")
                val wm = wmClass.getMethod("getInstance").invoke(null)
                val viewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                v = (viewsField.get(wm) as List<android.view.View>).lastOrNull()
            }
            v
        }
        assertNotNull("Expected active root view", rootView)
        var webView: WebView? = null
        val findDeadline = System.currentTimeMillis() + 8_000L
        while (webView == null && System.currentTimeMillis() < findDeadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { webView = findWebView(rootView!!) }
            if (webView == null) Thread.sleep(150)
        }
        assertNotNull("Expected A2UI WebView", webView)
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            last = evalJs(webView!!, expr)
            if (last == "true" || last.contains("\\\"ok\\\":true") || last.contains("\"ok\":true")) return webView!!
            Thread.sleep(250)
        }
        error("WebView condition timed out: $last")
    }

    @Test
    fun capture05A2uiCharts() {
        val chartAndMermaidExpress = """
            surface("overview")
            $/series = [{ stage: "P1", high: 18, low: 6 }, { stage: "P2", high: 12, low: 1 }, { stage: "P3", high: 5, low: -4 }]
            kpis = Row([
              Stat("区间峰值", "18", delta="+6", trend="up", caption="阶段一", weight=1),
              Stat("区间均值", "8.2", trend="neutral", caption="全周期", weight=1)
            ])
            root = Card(Column([
              kpis,
              Chart("line", $/series, title="分段走势对比", xField="stage", yField=["high", "low"], height=200),
              Mermaid("graph LR; A[手机端] --> B[0.5.18 A2UI]; B --> C[ECharts/Mermaid];", title="渲染链路")
            ]))
        """.trimIndent()
        val payload = A2uiSurfacePayload(
            key = "demo-charts",
            callId = "call-demo-charts",
            seq = 11L,
            turn = 1,
            title = "趋势与流程图",
            placement = A2uiPlacement.Answer,
            surfaceIds = emptyList(),
            messages = JsonArray(emptyList()),
            isAsk = false,
            readOnly = false,
            expressUi = chartAndMermaidExpress,
        )
        compose.setContent {
            DshTheme {
                Surface(Modifier.fillMaxSize(), color = DsTheme.colors.bgBase) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
                        A2uiWebViewCard(
                            payload = payload,
                            autoExpand = true,
                            sessionId = "demo-session",
                            onAction = {},
                            onOpenFile = { _, _ -> },
                            onExpandFullscreen = {},
                        )
                    }
                }
            }
        }
        waitForWebView(
            """(function(){
                var err = document.querySelector('.a2ui-host-error');
                var txt = document.body ? document.body.innerText : '';
                var canvases = document.querySelectorAll('canvas').length;
                var svgs = Array.from(document.querySelectorAll('svg')).filter(function(s){
                    var r = s.getBoundingClientRect();
                    return r.width > 40 && r.height > 20;
                }).length;
                return JSON.stringify({ ok: !err && txt.indexOf('区间峰值') >= 0 && canvases > 0 && svgs > 0 });
            })()""",
        )
        Thread.sleep(900)
        saveScreenshot("05-a2ui-charts.png")
    }

    @Test
    fun capture06A2uiAsk() {
        val askExpress = """
            surface("confirm_change")
            $/before = "replicas: 2\nstrategy: RollingUpdate"
            $/after = "replicas: 4\nstrategy: Canary"
            $/autoRollback = true
            root = Card(Column([
              Callout("即将更新部署配置，请确认差异与回滚策略", tone="warning"),
              DiffView($/before, $/after, title="deployment.yaml", language="yaml"),
              CheckBox("健康检查失败时自动回滚", $/autoRollback),
              Row([Button(Text("确认并继续"), variant="primary", action=Event("apply_deploy", { autoRollback: $/autoRollback }))], justify="end")
            ]))
        """.trimIndent()
        val payload = A2uiSurfacePayload(
            key = "demo-ask",
            callId = "call-demo-ask",
            seq = 10L,
            turn = 1,
            title = "部署变更确认",
            placement = A2uiPlacement.Dock,
            surfaceIds = emptyList(),
            messages = JsonArray(emptyList()),
            isAsk = true,
            askStatus = null,
            readOnly = false,
            expressUi = askExpress,
        )
        compose.setContent {
            DshTheme {
                Surface(Modifier.fillMaxSize(), color = DsTheme.colors.bgBase) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
                        A2uiWebViewCard(
                            payload = payload,
                            autoExpand = true,
                            sessionId = "demo-session",
                            onAction = {},
                            onOpenFile = { _, _ -> },
                            onExpandFullscreen = {},
                        )
                    }
                }
            }
        }
        waitForWebView(
            """(function(){
                var err = document.querySelector('.a2ui-host-error');
                var txt = document.body ? document.body.innerText : '';
                return JSON.stringify({ ok: !err && txt.indexOf('即将更新部署配置') >= 0 && txt.indexOf('确认并继续') >= 0 });
            })()""",
        )
        Thread.sleep(500)
        saveScreenshot("06-a2ui-ask.png")
    }
}
