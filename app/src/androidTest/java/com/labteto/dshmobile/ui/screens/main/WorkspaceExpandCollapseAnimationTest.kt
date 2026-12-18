package com.labteto.dshmobile.ui.screens.main

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.connection.ConnectionUiState
import com.labteto.dshmobile.connection.HarnessConnection
import com.labteto.dshmobile.connection.HostConfig
import com.labteto.dshmobile.core.wire.DshApiClient
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.HostGeneration
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.dto.RemoteEventFrame
import com.labteto.dshmobile.data.KeyValueStore
import com.labteto.dshmobile.data.LastSessionStore
import com.labteto.dshmobile.data.SessionRow
import com.labteto.dshmobile.data.SessionStore
import com.labteto.dshmobile.data.StorePlatform
import com.labteto.dshmobile.data.WorkspaceRow
import com.labteto.dshmobile.ui.LocalSessionStore
import com.labteto.dshmobile.ui.theme.DshTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/**
 * Verifies that collapsing and expanding workspace headers in By-Project mode never produces
 * overlapping header/session text or a blank void between adjacent collapsed workspaces on any
 * mid-transition frame.
 */
class WorkspaceExpandCollapseAnimationTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun buildStore(): Pair<SessionStore, MutableStateFlow<Set<String>>> {
        val memoryKv = object : KeyValueStore {
            private val map = HashMap<String, String>()
            override fun getString(key: String): String? = map[key]
            override fun edit(changes: Map<String, String?>) {
                changes.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
        val platform = object : StorePlatform {
            override val noCurrentGoalMessage = "No goal"
            override val migrationRequiredMessage = "Migration required"
            override val subagentReadOnlyMessage = "Subagent read-only"
            override val timeZoneId = "Asia/Shanghai"
            override val timeZoneOffsetSeconds = 8 * 3600
            override val languageTag = "zh-CN"
            override val language = "zh"
            override val appVersion = "0.25.4"
            override val pluginOperationStore = memoryKv
            override val composerDraftStore = memoryKv
            override fun log(message: String, throwable: Throwable?) = Unit
        }
        val host = HostConfig(id = "mesh", name = "PeerMesh", host = "100.64.0.10", port = 58942, useTls = true)
        val conn = object : HarnessConnection {
            override val state: StateFlow<ConnectionUiState> = MutableStateFlow(
                ConnectionUiState(
                    phase = ConnectionPhase.CONNECTED,
                    host = host,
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
            override suspend fun lastSessionId(host: HostConfig): String? = "ws6-s1__laptop"
            override suspend fun setLastSessionId(hostKey: String, sessionId: String) = Unit
        }
        val store = SessionStore(platform, conn, last)
        val now = System.currentTimeMillis()
        val workspaces = mutableListOf<WorkspaceRow>()
        val sessions = mutableListOf<SessionRow>()
        val initiallyCollapsed = mutableSetOf<String>()

        for (i in 1..11) {
            val wsId = "ws${i}__laptop"
            val sids = (1..2).map { j -> "ws${i}-s${j}__laptop" }
            workspaces.add(
                WorkspaceRow(
                    workspaceId = wsId,
                    path = "/work/project-$i",
                    title = "Project %02d".format(i),
                    sessionIds = sids,
                ),
            )
            sids.forEachIndexed { idx, sid ->
                sessions.add(
                    SessionRow(
                        sessionId = sid,
                        title = "Session %02d-%d".format(i, idx + 1),
                        running = false,
                        blank = false,
                        pendingInteraction = null,
                        cwd = "/work/project-$i",
                        parentSessionId = null,
                        origin = null,
                        updatedAt = now - (i * 60_000L + idx * 10_000L),
                        agentPreset = null,
                    ),
                )
            }
            // Start with 06, 10, 11 expanded and 01..05, 07..09 collapsed (matches user screenshot)
            if (i !in setOf(6, 10, 11)) {
                initiallyCollapsed.add(wsId)
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun <T> setFlow(fieldName: String, value: T) {
            val f = SessionStore::class.java.getDeclaredField(fieldName)
            f.isAccessible = true
            (f.get(store) as MutableStateFlow<T>).value = value
        }
        setFlow("_sessions", sessions)
        setFlow("_workspaces", workspaces)
        setFlow("_currentSessionId", "ws6-s1__laptop")
        setFlow("_activeHostId", "laptop")
        setFlow("_baselineSettled", true)
        return store to MutableStateFlow(initiallyCollapsed.toSet())
    }

    private fun saveShot(name: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val out = File(dir, name)
        val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun collapseAndExpandNeverOverlapHeadersOrLeaveBlankVoid() {
        val (store, collapsedFlow) = buildStore()
        val prefs = object : SessionDrawerPrefs {
            override val sessionSort: Flow<String> = flowOf("project")
            override suspend fun setSessionSort(value: String) = Unit
            override fun ungroupedOrder(hostKey: String?): Flow<List<String>> = flowOf(emptyList())
            override suspend fun setUngroupedOrder(hostKey: String, ids: List<String>) = Unit
            override fun collapsedProjects(hostKey: String?): Flow<Set<String>> = collapsedFlow
            override suspend fun setProjectCollapsed(hostKey: String, projectKey: String, collapsed: Boolean) {
                collapsedFlow.value = if (collapsed) collapsedFlow.value + projectKey else collapsedFlow.value - projectKey
            }
        }
        val calendar = object : DrawerCalendar {
            override fun dayOf(epochMs: Long): Long = epochMs / 86_400_000L
            @Composable override fun label(day: Long): String = "今天"
        }
        val badges = linkedMapOf(
            "laptop" to HostBadgeInfo("laptop", "laptop", PeerConnectionState.CONNECTED, "laptop"),
        )

        compose.setContent {
            DshTheme {
                CompositionLocalProvider(LocalSessionStore provides store) {
                    SessionDrawer(
                        prefs = prefs,
                        calendar = calendar,
                        dialogs = SessionDrawerDialogs(),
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
        compose.waitForIdle()
        saveShot("ws-initial.png")

        // Freeze clock so we can inspect mid-animation frames right after collapsing Project 06
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Project 06").performClick()

        for (stepMs in listOf(16L, 48L, 96L, 160L, 280L)) {
            compose.mainClock.advanceTimeBy(stepMs)
            compose.waitForIdle()

            val b06 = compose.onNodeWithText("Project 06").getUnclippedBoundsInRoot()
            val b07 = compose.onNodeWithText("Project 07").getUnclippedBoundsInRoot()
            val b10 = compose.onNodeWithText("Project 10").getUnclippedBoundsInRoot()
            val b10s1 = compose.onNodeWithText("Session 10-1").getUnclippedBoundsInRoot()
            val b11 = compose.onNodeWithText("Project 11").getUnclippedBoundsInRoot()
            val b11s1 = compose.onNodeWithText("Session 11-1").getUnclippedBoundsInRoot()

            val gap0607 = b07.top.value - b06.bottom.value
            assertTrue(
                "Blank void under collapsed Project 06 at +${stepMs}ms: gap=${gap0607}dp",
                gap0607 in 0f..36f,
            )
            assertTrue(
                "Session 10-1 overlaps Project 10 at +${stepMs}ms: p10.bottom=${b10.bottom}, s10.top=${b10s1.top}",
                b10s1.top.value >= b10.bottom.value - 1f,
            )
            assertTrue(
                "Session 11-1 overlaps Project 11 at +${stepMs}ms: p11.bottom=${b11.bottom}, s11.top=${b11s1.top}",
                b11s1.top.value >= b11.bottom.value - 1f,
            )
            if (stepMs == 48L) saveShot("ws-collapse-mid.png")
        }

        // Now expand Project 06 again and verify every mid-transition frame stays clean
        compose.onNodeWithText("Project 06").performClick()
        for (stepMs in listOf(16L, 48L, 96L, 160L, 280L)) {
            compose.mainClock.advanceTimeBy(stepMs)
            compose.waitForIdle()

            val b06 = compose.onNodeWithText("Project 06").getUnclippedBoundsInRoot()
            val b06s1 = compose.onNodeWithText("Session 06-1").getUnclippedBoundsInRoot()
            val b06s2 = compose.onNodeWithText("Session 06-2").getUnclippedBoundsInRoot()
            val b07 = compose.onNodeWithText("Project 07").getUnclippedBoundsInRoot()

            assertTrue(
                "Session 06-1 overlaps Project 06 at +${stepMs}ms",
                b06s1.top.value >= b06.bottom.value - 1f,
            )
            assertTrue(
                "Project 07 overlaps Session 06-2 at +${stepMs}ms: s06-2.bottom=${b06s2.bottom}, p07.top=${b07.top}",
                b07.top.value >= b06s2.bottom.value - 1f,
            )
            if (stepMs == 48L) saveShot("ws-expand-mid.png")
            if (stepMs == 280L) saveShot("ws-expand-settled.png")
        }
    }
}
