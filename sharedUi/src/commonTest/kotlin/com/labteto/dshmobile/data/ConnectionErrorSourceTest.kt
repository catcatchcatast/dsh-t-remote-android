package com.labteto.dshmobile.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectionErrorSourceTest {
    private fun session(
        id: String,
        title: String? = null,
        cwd: String? = null,
    ) = SessionRow(
        sessionId = id,
        title = title,
        running = false,
        blank = false,
        parentSessionId = null,
        origin = null,
        cwd = cwd,
        agentPreset = null,
        updatedAt = 0L,
        pendingInteraction = null,
    )

    private fun workspace(
        id: String,
        path: String,
        title: String,
        sessionIds: List<String> = emptyList(),
    ) = WorkspaceRow(
        workspaceId = id,
        path = path,
        title = title,
        sessionIds = sessionIds,
    )

    @Test
    fun resolvesWorkspaceAndSessionTitleFromMembership() {
        val s = session("s-1", title = "WiFi 5G 有哪些频段", cwd = "D:\\project\\天线")
        val ws = workspace("ws-1", path = "D:\\project\\天线", title = "天线设计", sessionIds = listOf("s-1"))
        val actual = formatConnectionErrorSource(
            sessionId = "s-1",
            workspaceId = null,
            workspacePath = null,
            sessionRows = mapOf("s-1" to s),
            workspaceRows = mapOf("ws-1" to ws),
            workspaceOrder = listOf("ws-1"),
        )
        assertEquals("来源：天线设计 · WiFi 5G 有哪些频段", actual)
    }

    @Test
    fun resolvesCompositeSessionWithPosixCwdFallback() {
        val sid = "session-36c669e7__ubuntu-dell"
        val s = session(
            sid,
            title = "esp32C532k同步 (2)",
            cwd = "/home/catcatchcatast/Desktop/project/T铁磁柱设计方案/",
        )
        val actual = formatConnectionErrorSource(
            sessionId = sid,
            workspaceId = null,
            workspacePath = null,
            sessionRows = mapOf(sid to s),
            workspaceRows = emptyMap(),
            workspaceOrder = emptyList(),
        )
        assertEquals("来源：T铁磁柱设计方案 · esp32C532k同步 (2)", actual)
    }

    @Test
    fun matchesWorkspaceByNormalizedCwdWhenSessionIdMissingFromList() {
        val sid = "session-abc__laptop"
        val s = session(sid, title = "天线仿真", cwd = "d:/project/天线/")
        val wsOtherHost = workspace("ws-other__ubuntu", path = "D:\\project\\天线", title = "错误主机")
        val wsSameHost = workspace("ws-1__laptop", path = "D:\\project\\天线", title = "天线工作区")
        val actual = formatConnectionErrorSource(
            sessionId = sid,
            workspaceId = null,
            workspacePath = null,
            sessionRows = mapOf(sid to s),
            workspaceRows = mapOf(
                wsOtherHost.workspaceId to wsOtherHost,
                wsSameHost.workspaceId to wsSameHost,
            ),
            workspaceOrder = listOf(wsOtherHost.workspaceId, wsSameHost.workspaceId),
        )
        assertEquals("来源：天线工作区 · 天线仿真", actual)
    }

    @Test
    fun untitledSessionFallsBackToRawIdWithoutDuplicatingWorkspaceName() {
        val sid = "session-raw-99__ubuntu"
        val s = session(sid, title = "   ", cwd = "/home/user/proj")
        val ws = workspace("ws-1__ubuntu", path = "/home/user/proj", title = "项目A", sessionIds = listOf(sid))
        val actual = formatConnectionErrorSource(
            sessionId = sid,
            workspaceId = null,
            workspacePath = null,
            sessionRows = mapOf(sid to s),
            workspaceRows = mapOf(ws.workspaceId to ws),
            workspaceOrder = listOf(ws.workspaceId),
        )
        assertEquals("来源：项目A · session-raw-99", actual)
    }

    @Test
    fun workspaceOnlyErrorUsesWorkspaceTitleOrPathLeaf() {
        val ws = workspace("ws-1__laptop", path = "D:\\project\\powerbox", title = "电源盒")
        assertEquals(
            "来源：电源盒",
            formatConnectionErrorSource(
                sessionId = null,
                workspaceId = ws.workspaceId,
                workspacePath = null,
                sessionRows = emptyMap(),
                workspaceRows = mapOf(ws.workspaceId to ws),
                workspaceOrder = listOf(ws.workspaceId),
            ),
        )
        assertEquals(
            "来源：powerbox",
            formatConnectionErrorSource(
                sessionId = null,
                workspaceId = null,
                workspacePath = "D:\\project\\powerbox\\",
                sessionRows = emptyMap(),
                workspaceRows = emptyMap(),
                workspaceOrder = emptyList(),
            ),
        )
    }

    @Test
    fun hostWideErrorReturnsNullSource() {
        assertNull(
            formatConnectionErrorSource(
                sessionId = null,
                workspaceId = null,
                workspacePath = null,
                sessionRows = emptyMap(),
                workspaceRows = emptyMap(),
                workspaceOrder = emptyList(),
            ),
        )
    }
}
