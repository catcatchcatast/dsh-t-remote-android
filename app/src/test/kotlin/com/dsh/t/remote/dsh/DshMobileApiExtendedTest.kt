package com.dsh.t.remote.dsh

import com.dsh.t.remote.model.DshAgentPresetCatalog
import com.dsh.t.remote.model.DshAgentPresetSelection
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshArchivedSessions
import com.dsh.t.remote.model.DshContentBlock
import com.dsh.t.remote.model.DshGoalClearResult
import com.dsh.t.remote.model.DshGoalMutationResult
import com.dsh.t.remote.model.DshGoalRef
import com.dsh.t.remote.model.DshQueueAction
import com.dsh.t.remote.model.DshSessionAttachmentResult
import com.dsh.t.remote.model.DshSessionForkResult
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionRenameResult
import com.dsh.t.remote.model.DshSessionSearchResult
import com.dsh.t.remote.model.DshSubagentCatalog
import com.dsh.t.remote.model.DshSubagentHistory
import com.dsh.t.remote.model.DshSubagentMode
import com.dsh.t.remote.model.DshSubagentPromptReceipt
import com.dsh.t.remote.model.DshWorkspaceDeleteResult
import com.dsh.t.remote.model.DshWorkspaceOrder
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DshMobileApiExtendedTest {
    private val host = HostId("host-a")
    private val session = DshSessionRef(host, "s-1")
    private val workspace = DshWorkspaceRef(host, "w-1")

    @Test
    fun sessionMutations_searchRenameForkAttachmentAndQueue_useContractPayloads() = runBlocking {
        val transport = QueueHttpTransport(
            responses = listOf(
                response("rpc-1", "{\"items\":[{\"sessionId\":\"s-1\",\"snippet\":\"match\"}],\"hasMore\":true}"),
                response("rpc-2", "{\"title\":\"Renamed\",\"seq\":9}"),
                response("rpc-3", "{\"sessionId\":\"child-1\"}"),
                response("rpc-4", "{\"attachment\":{\"attachmentId\":\"a-1\",\"mediaType\":\"image/png\",\"bytes\":3,\"width\":2,\"height\":2,\"name\":\"x.png\"},\"data\":\"AQI=\"}"),
                response("rpc-5", "{\"accepted\":true}"),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2", "rpc-3", "rpc-4", "rpc-5"))

        val search = api.searchSessions("match") as DshApiResult.Success<DshSessionSearchResult>
        val renamed = api.renameSession(session, "Renamed") as DshApiResult.Success<DshSessionRenameResult>
        val forked = api.forkSession(session, atSeq = 7) as DshApiResult.Success<DshSessionForkResult>
        val attachment = api.loadAttachment(session, "a-1") as DshApiResult.Success<DshSessionAttachmentResult>
        val queued = api.updateQueue(session, "m-1", DshQueueAction.Edit(listOf(DshContentBlock.text("edited"))))

        assertEquals(session, search.value.items.single().ref)
        assertTrue(search.value.hasMore)
        assertEquals("Renamed", renamed.value.title)
        assertEquals(9, renamed.value.seq)
        assertEquals(DshSessionRef(host, "child-1"), forked.value.ref)
        assertEquals("AQI=", attachment.value.data)
        assertTrue((queued as DshApiResult.Success).value.accepted)

        assertEquals("session.search", request(transport, 0).getString("method"))
        assertEquals("match", request(transport, 0).getJSONObject("payload").getString("query"))
        assertEquals("session.rename", request(transport, 1).getString("method"))
        assertEquals("s-1", request(transport, 1).getJSONObject("payload").getString("sessionId"))
        assertEquals("session.fork", request(transport, 2).getString("method"))
        assertEquals(7, request(transport, 2).getJSONObject("payload").getInt("atSeq"))
        assertEquals("session.attachment", request(transport, 3).getString("method"))
        assertEquals("session.updateQueue", request(transport, 4).getString("method"))
        val action = request(transport, 4).getJSONObject("payload").getJSONObject("action")
        assertEquals("edit", action.getString("kind"))
        assertEquals("edited", action.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun workspaceMutations_returnHostScopedValuesAndUseWireIds() = runBlocking {
        val transport = QueueHttpTransport(
            responses = listOf(
                response("rpc-1", workspaceJson(title = "renamed")),
                response("rpc-2", "{\"deleted\":true}"),
                response("rpc-3", "{\"workspaceIds\":[\"w-1\",\"w-2\"]}"),
                response("rpc-4", workspaceJson(title = "ordered")),
                response("rpc-5", "{\"archivedSessionIds\":[\"s-1\",\"s-2\"]}"),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2", "rpc-3", "rpc-4", "rpc-5"))

        val renamed = api.renameWorkspace(workspace, "renamed") as DshApiResult.Success<*>
        val deleted = api.deleteWorkspace(workspace) as DshApiResult.Success<DshWorkspaceDeleteResult>
        val order = api.insertWorkspaceBefore(workspace, DshWorkspaceRef(host, "w-2")) as DshApiResult.Success<DshWorkspaceOrder>
        val sessionOrder = api.insertSessionBefore(workspace, session, null) as DshApiResult.Success<*>
        val archived = api.archiveSession(session) as DshApiResult.Success<DshArchivedSessions>

        assertEquals(host, (renamed.value as com.dsh.t.remote.model.DshWorkspace).ref.hostId)
        assertTrue(deleted.value.deleted)
        assertEquals(listOf(DshWorkspaceRef(host, "w-1"), DshWorkspaceRef(host, "w-2")), order.value.workspaceRefs)
        assertTrue(sessionOrder.value is com.dsh.t.remote.model.DshWorkspace)
        assertEquals(listOf(DshSessionRef(host, "s-1"), DshSessionRef(host, "s-2")), archived.value.sessionRefs)

        assertEquals("workspace.rename", request(transport, 0).getString("method"))
        assertEquals("workspace.delete", request(transport, 1).getString("method"))
        assertEquals("workspace.insertBefore", request(transport, 2).getString("method"))
        assertEquals("workspace.insertSessionBefore", request(transport, 3).getString("method"))
        assertEquals("workspace.archiveSession", request(transport, 4).getString("method"))
    }

    @Test
    fun subagents_andPresets_decodeStructuredResultsAndKeepParentHostScope() = runBlocking {
        val transport = QueueHttpTransport(
            responses = listOf(
                response("rpc-1", "{\"entries\":[{\"kind\":\"child\",\"id\":\"child-1\",\"mode\":\"continuable\",\"activity\":\"running\",\"hasChildren\":true,\"label\":\"worker\"},{\"kind\":\"diagnostic\",\"id\":\"child-2\",\"reason\":\"unavailable\"}],\"parentAvailable\":true}"),
                response("rpc-2", "{\"events\":[],\"hasMore\":false}"),
                response("rpc-3", "{\"messageId\":\"m-1\"}"),
                response("rpc-4", "{\"accepted\":true}"),
                response("rpc-5", "{\"presets\":[{\"id\":\"default\",\"trust\":\"system\",\"isDefault\":true,\"name\":\"Default\"}],\"authorable\":false,\"hasDocument\":false}"),
                response("rpc-6", "{\"agentPreset\":\"default\"}"),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2", "rpc-3", "rpc-4", "rpc-5", "rpc-6"))

        val catalog = api.listSubagents(session) as DshApiResult.Success<DshSubagentCatalog>
        val history = api.subagentHistory(session, DshSessionRef(host, "child-1"), DshSubagentMode.CONTINUABLE) as DshApiResult.Success<DshSubagentHistory>
        val prompt = api.subagentPrompt(session, DshSessionRef(host, "child-1"), listOf(DshContentBlock.text("hello"))) as DshApiResult.Success<DshSubagentPromptReceipt>
        val interrupt = api.interruptSubagent(session, DshSessionRef(host, "child-1")) as DshApiResult.Success
        val presets = api.listAgentPresets() as DshApiResult.Success<DshAgentPresetCatalog>
        val selected = api.selectAgentPreset(session, "default") as DshApiResult.Success<DshAgentPresetSelection>

        assertTrue(catalog.value.parentAvailable)
        assertEquals(2, catalog.value.entries.size)
        assertEquals(0, history.value.history.entries.size)
        assertEquals("m-1", prompt.value.messageId)
        assertTrue(interrupt.value.accepted)
        assertEquals("default", presets.value.presets.single().id)
        assertEquals("default", selected.value.agentPreset)
        assertEquals("subagent.list", request(transport, 0).getString("method"))
        assertEquals("s-1", request(transport, 0).getJSONObject("payload").getString("parentSessionId"))
        assertEquals("subagent.history", request(transport, 1).getString("method"))
        assertEquals("continuable", request(transport, 1).getJSONObject("payload").getString("mode"))
        assertEquals("subagent.prompt", request(transport, 2).getString("method"))
        assertEquals("subagent.interrupt", request(transport, 3).getString("method"))
        assertEquals("agentPreset.list", request(transport, 4).getString("method"))
        assertEquals("agentPreset.select", request(transport, 5).getString("method"))
    }

    @Test
    fun goals_useNativeMutationRpcsAndPreserveRevisionRefs() = runBlocking {
        val transport = QueueHttpTransport(
            responses = listOf(
                response("rpc-1", "{\"ref\":{\"id\":\"goal-1\",\"revision\":1}}"),
                response("rpc-2", "{\"ref\":{\"id\":\"goal-1\",\"revision\":2}}"),
                response("rpc-3", "{\"ref\":{\"id\":\"goal-1\",\"revision\":3}}"),
                response("rpc-4", "{\"cleared\":true}"),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2", "rpc-3", "rpc-4"))

        val created = api.createGoal(session, "Ship Android", 12) as DshApiResult.Success<DshGoalMutationResult>
        val paused = api.pauseGoal(session, created.value.ref) as DshApiResult.Success<DshGoalMutationResult>
        val resumed = api.resumeGoal(session, paused.value.ref) as DshApiResult.Success<DshGoalMutationResult>
        val cleared = api.clearGoal(session, resumed.value.ref) as DshApiResult.Success<DshGoalClearResult>

        assertEquals(DshGoalRef("goal-1", 1), created.value.ref)
        assertEquals(2, paused.value.ref.revision)
        assertEquals(3, resumed.value.ref.revision)
        assertTrue(cleared.value.cleared)
        assertEquals("goal.create", request(transport, 0).getString("method"))
        assertEquals("Ship Android", request(transport, 0).getJSONObject("payload").getString("objective"))
        assertEquals(12, request(transport, 0).getJSONObject("payload").getInt("maxGoalRounds"))
        assertEquals("goal.pause", request(transport, 1).getString("method"))
        assertEquals(1, request(transport, 1).getJSONObject("payload").getJSONObject("ref").getInt("revision"))
        assertEquals("goal.resume", request(transport, 2).getString("method"))
        assertEquals("goal.clear", request(transport, 3).getString("method"))
    }

    @Test
    fun foreignRefs_areRejectedForEveryExtendedSessionAndWorkspaceOperation() = runBlocking {
        val transport = QueueHttpTransport(emptyList())
        val api = client(transport)
        val foreignSession = DshSessionRef(HostId("other"), "s-1")
        val foreignWorkspace = DshWorkspaceRef(HostId("other"), "w-1")

        assertTrue(api.renameSession(foreignSession, "x") is DshApiResult.Failure)
        assertTrue(api.forkSession(foreignSession) is DshApiResult.Failure)
        assertTrue(api.loadAttachment(foreignSession, "a") is DshApiResult.Failure)
        assertTrue(api.updateQueue(foreignSession, "m", DshQueueAction.Remove) is DshApiResult.Failure)
        assertTrue(api.createGoal(foreignSession, "x") is DshApiResult.Failure)
        assertTrue(api.pauseGoal(foreignSession, DshGoalRef("goal-1", 1)) is DshApiResult.Failure)
        assertTrue(api.renameWorkspace(foreignWorkspace, "x") is DshApiResult.Failure)
        assertTrue(api.deleteWorkspace(foreignWorkspace) is DshApiResult.Failure)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun directoryBrowseAndCreate_keepAbsoluteHostPathsAndAvoidLocalJoining() = runBlocking {
        val transport = QueueHttpTransport(
            responses = listOf(
                response(
                    "rpc-1",
                    """{"path":"C:\\Users\\alice","home":"C:\\Users\\alice","crumbs":[{"name":"C:","path":"C:\\","hidden":false}],"entries":[{"name":"project","path":"C:\\Users\\alice\\project","hidden":false}],"truncated":false}""",
                ),
                response("rpc-2", "{\"path\":\"C:\\\\Users\\\\alice\\\\new-project\"}"),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2"))

        val listing = api.listDirectory("C:\\Users\\alice") as DshApiResult.Success
        val created = api.createDirectory("C:\\Users\\alice", "new-project") as DshApiResult.Success

        assertEquals("C:\\Users\\alice\\project", listing.value.entries.single().path)
        assertEquals("C:\\Users\\alice\\new-project", created.value.path)
        assertEquals("host.listDirectory", request(transport, 0).getString("method"))
        assertEquals("C:\\Users\\alice", request(transport, 0).getJSONObject("payload").getString("path"))
        assertEquals("host.createDirectory", request(transport, 1).getString("method"))
        assertEquals("new-project", request(transport, 1).getJSONObject("payload").getString("name"))
    }

    private fun response(rpcId: String, value: String): HttpTransportResponse = HttpTransportResponse(200, "{\"type\":\"server-response\",\"rpcId\":\"$rpcId\",\"result\":{\"ok\":true,\"value\":$value}}")

    private fun workspaceJson(title: String): String = "{\"workspace\":{\"workspaceId\":\"w-1\",\"path\":\"/work\",\"title\":\"$title\",\"sessionIds\":[\"s-1\"],\"createdAt\":\"2026-01-01T00:00:00Z\",\"updatedAt\":\"2026-01-02T00:00:00Z\"}}"

    private fun client(transport: QueueHttpTransport, ids: List<String> = listOf("rpc-1")): DshMobileApiClient {
        val pending = ids.toMutableList()
        return DshMobileApiClient(host, transport, EmptySseTransport, Dispatchers.Unconfined, RpcIdGenerator { pending.removeAt(0) })
    }

    private fun request(transport: QueueHttpTransport, index: Int): JSONObject = JSONObject(transport.requests[index].body)

    private class QueueHttpTransport(private val responses: List<HttpTransportResponse>) : HttpTransport {
        val requests = mutableListOf<Request>()
        private var index = 0

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse {
            requests += Request(path, body)
            return responses[index++]
        }

        data class Request(val path: String, val body: String)
    }

    private object EmptySseTransport : SseTransport {
        override fun open(path: String, headers: Map<String, String>): Flow<String> = flowOf()
    }
}
