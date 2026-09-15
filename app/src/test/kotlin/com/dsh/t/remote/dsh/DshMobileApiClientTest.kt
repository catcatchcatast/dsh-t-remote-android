package com.dsh.t.remote.dsh


import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshAssistantStreamChunk
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshCommandExecution
import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshPromptPart
import com.dsh.t.remote.model.DshResponseResult
import com.dsh.t.remote.model.DshSessionCreateResult
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionModels
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshThinkingTranslationRef
import com.dsh.t.remote.model.DshThinkingTranslationRequest
import com.dsh.t.remote.model.DshThinkingTranslationSegment
import com.dsh.t.remote.model.DshWorkspaceCreateResult
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DshMobileApiClientTest {
    @Test
    fun thinkingTranslation_usesExactPluginRoutesAndDecodesProjection() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"protocolVersion":1,"enabled":true,"targetLanguage":"zh-CN","provider":"cpu:model","limits":{"maxSegmentChars":600,"maxSegments":16}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"reference":{"sessionId":"s-1","turn":0,"step":0,"blockIndex":4,"anchorSeq":4,"throughSeq":4,"sourceRevision":1,"sourceHash":"${"a".repeat(64)}"},"targetLanguage":"zh-CN","providerFingerprint":"cpu:model","translations":[{"index":0,"start":0,"end":12,"text":"检查结果"}],"cacheHit":false}""",
                ),
            ),
        )
        val client = client(transport)

        val description = client.thinkingTranslationDescribe() as DshApiResult.Success
        assertEquals(600, description.value.maxSegmentChars)
        assertEquals("cpu:model", description.value.providerFingerprint)

        val request = DshThinkingTranslationRequest(
            reference = DshThinkingTranslationRef(
                sessionId = "s-1",
                turn = 0,
                step = 0,
                blockIndex = 4,
                anchorSeq = 4,
                throughSeq = 4,
                sourceRevision = 1,
                sourceHash = "a".repeat(64),
            ),
            targetLanguage = "zh-CN",
            segments = listOf(DshThinkingTranslationSegment(0, 0, 12, "Check result")),
        )
        val projection = client.translateThinking(request) as DshApiResult.Success

        assertEquals(listOf("GET", "POST"), transport.methods)
        assertEquals(
            listOf("/api/thinkingTranslation.describe", "/api/thinkingTranslation.translate"),
            transport.paths,
        )
        assertEquals("检查结果", projection.value.translations.single().text)
        val sent = JSONObject(transport.bodies.single())
        assertEquals("s-1", sent.getJSONObject("reference").getString("sessionId"))
        assertEquals("Check result", sent.getJSONArray("segments").getJSONObject(0).getString("text"))
    }

    @Test
    fun hostDescribe_decodesOfficialRc8ShapeWithoutRemoteHostExtensions() = runBlocking {
        val transport = RecordingHttpTransport(
            HttpTransportResponse(
                200,
                """
                {"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{
                  "version":"0.0.1",
                  "cwd":"/home/alice","provider":"deepseek","model":"reasoner",
                  "attachedSessions":3,"home":"/home/alice","canOpenPath":false
                }}}
                """.trimIndent(),
            ),
        )
        val client = client(transport)

        val result = client.hostDescribe()

        val success = result as DshApiResult.Success<DshHostDescription>
        assertEquals("/home/alice", success.value.home)
        assertEquals(null, success.value.protocolVersion)
        assertEquals(null, success.value.installationId)
        assertTrue(success.value.capabilities.isEmpty())
        assertEquals("/api/host.describe", transport.path)
        val body = JSONObject(transport.body)
        assertEquals("client-request", body.getString("type"))
        assertEquals("rpc-1", body.getString("rpcId"))
        assertEquals("host.describe", body.getString("method"))
        assertEquals("{}", body.getJSONObject("payload").toString())
    }

    @Test
    fun workspaceAndSessionRefs_keepHostScopeWhenWireIdsRepeat() = runBlocking {
        val body = """
            {"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{
              "items":[{"sessionId":"same-session","updatedAt":1,"running":false,"blank":false}],
              "archivedSessionIds":[]
            }}}
        """.trimIndent()
        val first = DshMobileApiClient(
            HostId("host-a"),
            RecordingHttpTransport(HttpTransportResponse(200, body)),
            EmptySseTransport,
            Dispatchers.Unconfined,
            RpcIdGenerator { "rpc-1" },
        )
        val second = DshMobileApiClient(
            HostId("host-b"),
            RecordingHttpTransport(HttpTransportResponse(200, body)),
            EmptySseTransport,
            Dispatchers.Unconfined,
            RpcIdGenerator { "rpc-1" },
        )

        val firstRef = (first.listSessions() as DshApiResult.Success<List<DshSessionSummary>>).value.single().ref
        val secondRef = (second.listSessions() as DshApiResult.Success<List<DshSessionSummary>>).value.single().ref

        assertEquals("same-session", firstRef.sessionId)
        assertEquals("same-session", secondRef.sessionId)
        assertEquals(HostId("host-a"), firstRef.hostId)
        assertEquals(HostId("host-b"), secondRef.hostId)
        assertFalse(firstRef == secondRef)
    }

    @Test
    fun rpcErrorEnvelope_isReturnedWithoutLosingDetails() = runBlocking {
        val transport = RecordingHttpTransport(
            HttpTransportResponse(
                200,
                """
                {"type":"server-response","rpcId":"rpc-1","result":{"ok":false,
                  "error":{"code":"session-not-found","message":"missing","details":{"sessionId":"s-1"}}
                }}
                """.trimIndent(),
            ),
        )

        val result = client(transport).cancel(DshSessionRef(HostId("host-a"), "s-1"))

        val failure = result as DshApiResult.Failure
        val error = failure.error as com.dsh.t.remote.model.DshApiError.Rpc
        assertEquals("session-not-found", error.code)
        assertEquals("{\"sessionId\":\"s-1\"}", error.detailsJson)
        assertTrue(error.responseJson.contains("server-response"))
    }

    @Test
    fun promptAndHistory_useContractPayloads() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(200, """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"events":[{"event":{"type":"user/message"},"view":{"label":"user"}}],"hasMore":false}}}"""),
                HttpTransportResponse(200, """{"type":"server-response","rpcId":"rpc-2","result":{"ok":true,"value":{"accepted":true}}}"""),
            ),
        )
        val client = client(transport, ids = listOf("rpc-1", "rpc-2"))
        val session = DshSessionRef(HostId("host-a"), "s-1")

        val history = client.history(session, beforeSeq = 9, maxMessages = 2)
        val prompt = client.prompt(session, "queue", listOf(DshPromptPart.Text("hello")), "UTC")

        assertTrue(history is DshApiResult.Success)
        assertEquals(1, (history as DshApiResult.Success<DshSessionHistory>).value.entries.size)
        assertTrue(prompt is DshApiResult.Success)
        val historyBody = JSONObject(transport.bodies[0])
        assertEquals("session.history", historyBody.getString("method"))
        val historyPayload = historyBody.getJSONObject("payload")
        assertEquals("s-1", historyPayload.getString("sessionId"))
        assertEquals(9, historyPayload.getInt("beforeSeq"))
        assertEquals(2, historyPayload.getInt("maxMessages"))
        val promptBody = JSONObject(transport.bodies[1])
        assertEquals("session.prompt", promptBody.getString("method"))
        assertEquals("UTC", promptBody.getJSONObject("payload").getString("clientTimeZone"))
        assertEquals("hello", promptBody.getJSONObject("payload").getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun executeCommand_usesHostCommandCarrierInsteadOfSendingSlashTextToTheModel() = runBlocking {
        val transport = RecordingHttpTransport(
            HttpTransportResponse(
                200,
                """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"commandId":"cmd-1","result":{"kind":"success","text":"preset read-only"}}}}""",
            ),
        )
        val session = DshSessionRef(HostId("host-a"), "s-1")

        val result = client(transport).executeCommand(session, "/permission read-only")

        val execution = (result as DshApiResult.Success<DshCommandExecution>).value
        assertTrue(execution.matched)
        assertTrue(execution.succeeded)
        assertEquals("preset read-only", execution.text)
        assertEquals("/api/commands/execute", transport.path)
        val body = JSONObject(transport.body)
        assertEquals("commands/execute", body.getString("method"))
        val args = body.getJSONObject("payload").getJSONObject("args")
        assertEquals("s-1", args.getString("agentId"))
        assertEquals("/permission read-only", args.getString("line"))
        assertEquals(0, args.getJSONArray("images").length())
    }

    @Test
    fun createWorkspaceAndSession_returnHostScopedRefsAndUseWirePayloads() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"workspace":{"workspaceId":"w-1","path":"/work","title":"work","sessionIds":[],"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"},"created":true}}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-2","result":{"ok":true,"value":{"sessionId":"s-1","agentPreset":"default"}}}""",
                ),
            ),
        )
        val client = client(transport, ids = listOf("rpc-1", "rpc-2"))

        val created = (client.createWorkspace("/work") as DshApiResult.Success<DshWorkspaceCreateResult>).value
        val session = client.createSession(workspace = created.workspace.ref)

        assertTrue(created.created)
        assertEquals(HostId("host-a"), created.workspace.ref.hostId)
        assertEquals("s-1", (session as DshApiResult.Success<DshSessionCreateResult>).value.ref.sessionId)
        assertEquals("/api/workspace.create", transport.paths[0])
        assertEquals("/work", JSONObject(transport.bodies[0]).getJSONObject("payload").getString("path"))
        assertEquals("/api/session.create", transport.paths[1])
        assertEquals("w-1", JSONObject(transport.bodies[1]).getJSONObject("payload").getString("workspaceId"))
    }

    @Test
    fun respond_postsClientResponseAndParsesReceipt() = runBlocking {
        val transport = RecordingHttpTransport(HttpTransportResponse(200, """{"accepted":true}"""))

        val result = client(transport).respond(
            "server-rpc",
            DshResponseResult.Success(mapOf("sessionId" to "s-1", "outcome" to "allowed-once")),
        )

        val receipt = (result as DshApiResult.Success<DshRpcReceipt>).value
        assertTrue(receipt.accepted)
        assertEquals("/api/respond", transport.path)
        val body = JSONObject(transport.body)
        assertEquals("client-response", body.getString("type"))
        assertEquals("server-rpc", body.getString("rpcId"))
        assertEquals("allowed-once", body.getJSONObject("result").getJSONObject("value").getString("outcome"))
    }

    @Test
    fun muxEvents_parseKnownAndUnknownFramesAndKeepUnknownForwardCompatible() = runBlocking {
        val chunks = flowOf(
            ": connected\n\ndata: {\"type\":\"server-request\",\"rpcId\":\"m-1\",\"method\":\"session/subscribed\",\"payload\":{\"sessionId\":\"s\",\"lastSeq\":4}}\n\n",
            "data: {\"type\":\"server-request\",\"rpcId\":\"m-2\",\"method\":\"future/event\",\"payload\":{\"newField\":true}}\n\n",
        )
        val events = DshSseParser.parse(chunks).toList()
        val parsed = events.mapNotNull(DshMuxEventParser::parse)

        assertEquals(2, parsed.size)
        assertTrue(parsed[0] is DshMuxEvent.SessionSubscribed)
        assertEquals(4, (parsed[0] as DshMuxEvent.SessionSubscribed).lastSeq)
        assertTrue(parsed[1] is DshMuxEvent.Raw)
        assertEquals("future/event", parsed[1].method)
        assertTrue(parsed[1].payloadJson.contains("newField"))
    }

    @Test
    fun muxEvents_bindEpochToSubscribedWatermark() = runBlocking {
        val subscribed = DshSseParser.parse(
            flowOf(
                "data: {\"type\":\"server-request\",\"rpcId\":\"m-epoch\",\"method\":\"session/subscribed\",\"payload\":{\"sessionId\":\"s\",\"lastSeq\":4,\"historyEpoch\":\"epoch-1\"}}\n\n",
            ),
        ).toList().single().let(DshMuxEventParser::parse) as DshMuxEvent.SessionSubscribed

        assertEquals("epoch-1", subscribed.historyEpoch)
    }

    @Test
    fun historyDelta_sendsDurableSequenceCursorAndDecodesHostWatermark() = runBlocking {
        val transport = RecordingHttpTransport(
            HttpTransportResponse(
                200,
                """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"acknowledgedSeq":40,"firstSeq":41,"throughSeq":42,"lastSeq":45,"caughtUp":false,"events":[{"event":{"seq":41,"type":"assistant/chunk","time":1,"data":{}}},{"event":{"seq":42,"type":"tool/call","time":2,"data":{}}}],"projections":{"asOfSeq":45,"values":{}}}}}""",
            ),
        )
        val session = DshSessionRef(HostId("host-a"), "s-1")

        val result = client(transport).historyDelta(session, afterSeq = 40, maxEvents = 2)

        val delta = (result as DshApiResult.Success<DshSessionDelta>).value
        assertEquals(40L, delta.acknowledgedSeq)
        assertEquals(41L, delta.firstSeq)
        assertEquals(42L, delta.throughSeq)
        assertEquals(45L, delta.lastSeq)
        assertFalse(delta.caughtUp)
        assertEquals(2, delta.entries.size)
        assertEquals(45L, JSONObject(delta.projectionsJson.orEmpty()).getLong("asOfSeq"))
        assertEquals("/api/mobile.sessionDelta", transport.path)
        val body = JSONObject(transport.body)
        assertEquals("mobile.sessionDelta", body.getString("method"))
        assertEquals(40L, body.getJSONObject("payload").getLong("afterSeq"))
        assertEquals(2, body.getJSONObject("payload").getInt("maxEvents"))
    }

    @Test
    fun historyDelta_httpFailureKeepsSafeOperationAndPathForDiagnostics() = runBlocking {
        val transport = RecordingHttpTransport(HttpTransportResponse(404, "not found"))
        val session = DshSessionRef(HostId("host-a"), "sensitive-session-id")
        var diagnostic: DshApiFailureDiagnostic? = null
        val client = DshMobileApiClient(
            hostId = HostId("host-a"),
            http = transport,
            sse = EmptySseTransport,
            parsingDispatcher = Dispatchers.Unconfined,
            rpcIds = RpcIdGenerator { "rpc-1" },
            diagnosticObserver = DshApiDiagnosticObserver { diagnostic = it },
        )

        val result = client.historyDelta(session, afterSeq = 40, maxEvents = 2)

        val error = (result as DshApiResult.Failure).error as DshApiError.Transport
        assertEquals(404, error.statusCode)
        assertEquals("mobile.sessionDelta", error.operation)
        assertEquals("/api/mobile.sessionDelta", error.path)
        assertFalse(error.message.contains("sensitive-session-id"))
        assertEquals("mobile.sessionDelta", diagnostic?.operation)
        assertEquals(404, diagnostic?.statusCode)
        assertEquals("Transport", diagnostic?.errorClass)
    }

    @Test
    fun sessionSyncV2_preservesPartialSnapshotWithNoItems() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"protocolVersion":2,"snapshotId":"partial","observedAt":1,"partial":true,"sessions":[]}}}""",
                ),
            ),
        )
        val snapshot = client(transport).sessionSyncSnapshot() as DshApiResult.Success
        assertTrue(snapshot.value.partial)
    }

    @Test
    fun sessionSyncV2_describesLimitsAndBuildsHostScopedSnapshot() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"protocolVersion":2,"capability":"mobile-session-sync-v2","limits":{"maxRequestBytes":65536,"maxEvents":512,"scanPageMessages":200,"maxScanPages":64}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"protocolVersion":2,"snapshotId":"snap-1","observedAt":1234,"sessions":[{"sessionId":"same-session","lastSeq":42}]}}}""",
                ),
            ),
        )

        val api = client(transport)
        val description = api.sessionSyncDescription() as DshApiResult.Success
        val snapshot = api.sessionSyncSnapshot() as DshApiResult.Success

        assertEquals(2, description.value.protocolVersion)
        assertEquals("mobile-session-sync-v2", description.value.capability)
        assertEquals(512, description.value.maxEvents)
        assertEquals("snap-1", snapshot.value.snapshotId)
        assertEquals(HostId("host-a"), snapshot.value.sessions.single().ref.hostId)
        assertEquals("same-session", snapshot.value.sessions.single().ref.sessionId)
        assertEquals(42L, snapshot.value.sessions.single().lastSeq)
        assertEquals("/api/mobile.sessionSyncDescribe", transport.paths[0])
        assertEquals("GET", transport.methods[0])
        assertEquals("mobile.sessionSyncSnapshot", JSONObject(transport.bodies[0]).getString("method"))
    }

    @Test
    fun muxEvents_keepSessionEventContentAndViewForIncrementalProjection() = runBlocking {
        val event = DshSseParser.parse(
            flowOf(
                "data: {\"type\":\"server-request\",\"rpcId\":\"e-1\",\"method\":\"session/event\",\"payload\":{\"sessionId\":\"s-1\",\"event\":{\"seq\":7,\"type\":\"assistant/chunk\",\"data\":{\"messageId\":\"m-1\",\"content\":\"Hi\"}},\"view\":{\"label\":\"assistant\"}}}\n\n",
            ),
        ).toList().single().let(DshMuxEventParser::parse) as DshMuxEvent.SessionEvent

        assertEquals("s-1", event.sessionId)
        assertEquals("assistant/chunk", JSONObject(event.eventJson).getString("type"))
        assertEquals("assistant", JSONObject(event.viewJson.orEmpty()).getString("label"))
    }

    @Test
    fun muxEvents_parseAssistantStreamWithoutRetainingToolArguments() = runBlocking {
        val parsed = DshSseParser.parse(
            flowOf(
                """data: {"type":"server-request","rpcId":"live-1","method":"session/assistant-stream","payload":{"sessionId":"s-1","historyEpoch":"epoch-1","frame":{"type":"chunk","revision":7,"attemptId":"attempt-1","index":0,"time":9,"chunk":{"type":"tool-call-delta","arguments":"do-not-retain"}}}}""" + "\n\n",
            ),
        ).toList().single().let(DshMuxEventParser::parse) as DshMuxEvent.AssistantStream

        assertEquals("s-1", parsed.sessionId)
        assertEquals("epoch-1", parsed.historyEpoch)
        val frame = parsed.frame as DshAssistantStreamFrame.Chunk
        assertTrue(frame.chunk is DshAssistantStreamChunk.Ignored)
        assertEquals("{}", parsed.payloadJson)
        assertEquals("{}", parsed.rawJson)
        assertFalse(parsed.toString().contains("do-not-retain"))
    }

    @Test
    fun muxEvents_parseQueueSnapshotIntoSafeEditableFields() = runBlocking {
        val source = flowOf(
            "data: {\"type\":\"server-request\",\"rpcId\":\"q-1\",\"method\":\"session/queue\",\"payload\":{\"sessionId\":\"same\",\"items\":[{\"id\":\"m-1\",\"placement\":\"queued\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"later\"},{\"type\":\"image\",\"data\":\"secret\"}]}}]}}\n\n",
        )

        val parsed = DshSseParser.parse(source).toList().single().let(DshMuxEventParser::parse)
            as DshMuxEvent.QueueSnapshot

        assertEquals("same", parsed.sessionId)
        assertEquals("m-1", parsed.items.single().itemId)
        assertEquals("later", parsed.items.single().text)
        assertTrue(parsed.items.single().hasNonTextContent)
    }

    @Test
    fun modelsAndSelection_useTypedHostScopedContract() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-1","result":{"ok":true,"value":{"current":{"provider":"openai","model":"gpt-5"},"routable":true,"groups":[{"id":"openai","name":"OpenAI","models":[{"id":"gpt-5","name":"GPT-5","reasoning":{"efforts":[{"id":"high","name":"High"}],"defaultEffort":"high"}}]},{"id":"deepseek","name":"DeepSeek","models":[{"id":"deepseek-chat","name":"DeepSeek Chat","reasoning":{"efforts":[{"id":"off","name":"Off"},{"id":"high","name":"High"}],"defaultEffort":"off"}}]}],"failures":[]}}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"rpc-2","result":{"ok":true,"value":{"selected":{"provider":"openai","model":"gpt-5","reasoningEffort":"high"}}}}""",
                ),
            ),
        )
        val api = client(transport, listOf("rpc-1", "rpc-2"))
        val ref = DshSessionRef(HostId("host-a"), "s-1")

        val models = (api.models(ref) as DshApiResult.Success<DshSessionModels>).value
        val selected = (
            api.selectModel(ref, DshModelSelection("openai", "gpt-5", "high")) as
                DshApiResult.Success<DshModelSelection>
            ).value

        assertTrue(models.routable)
        assertEquals("high", models.options.first().reasoningEfforts.single())
        assertEquals("high", models.options.first().defaultReasoningEffort)
        assertEquals("off", models.options.last().defaultReasoningEffort)
        assertEquals("high", selected.reasoningEffort)
        assertEquals("session.models", JSONObject(transport.bodies[0]).getString("method"))
        assertEquals("session.selectModel", JSONObject(transport.bodies[1]).getString("method"))
    }

    @Test
    fun hostAndQuestionResolvedEvents_areParsedIndependently() = runBlocking {
        val host = DshSseParser.parse(
            flowOf("data: {\"type\":\"server-request\",\"rpcId\":\"h-1\",\"method\":\"session/changed\",\"payload\":{\"sessionId\":\"same\"}}\n\n"),
        ).toList().single()
        val question = DshSseParser.parse(
            flowOf("data: {\"type\":\"server-request\",\"rpcId\":\"q-res\",\"method\":\"question/resolved\",\"payload\":{\"sessionId\":\"same\",\"questionRpcId\":\"q-1\"}}\n\n"),
        ).toList().single()

        assertEquals("session/changed", DshHostEventParser.parse(host)?.method)
        val parsed = DshMuxEventParser.parse(question) as DshMuxEvent.QuestionResolved
        assertEquals("q-1", parsed.questionRpcId)
    }

    @Test
    fun foreignSessionRef_isRejectedBeforeTransport() = runBlocking {
        val transport = RecordingHttpTransport(HttpTransportResponse(500, "should not be called"))

        val result = client(transport).cancel(DshSessionRef(HostId("other"), "s-1"))

        assertTrue(result is DshApiResult.Failure)
        assertEquals(null, transport.path)
    }

    @Test
    fun canceledRequest_propagatesWithoutBecomingUserVisibleTransportFailure() {
        var cancellation: CancellationException? = null

        try {
            runBlocking {
                client(CancelingHttpTransport).history(DshSessionRef(HostId("host-a"), "s-1"))
            }
        } catch (error: CancellationException) {
            cancellation = error
        }

        assertEquals("refresh superseded", cancellation?.message)
    }

    private fun client(transport: HttpTransport, ids: List<String> = listOf("rpc-1")): DshMobileApiClient {
        val pendingIds = ids.toMutableList()
        return DshMobileApiClient(
            HostId("host-a"),
            transport,
            EmptySseTransport,
            Dispatchers.Unconfined,
            RpcIdGenerator { pendingIds.removeAt(0) },
        )
    }

    private class RecordingHttpTransport(private val response: HttpTransportResponse) : HttpTransport {
        var path: String? = null
        var body: String = ""

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse {
            this.path = path
            this.body = body
            return response
        }
    }

    private class QueueHttpTransport(private val responses: List<HttpTransportResponse>) : HttpTransport {
        val bodies = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val methods = mutableListOf<String>()
        private var index = 0

        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            methods += "GET"
            return responses[index++]
        }

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            methods += "POST"
            bodies += body
            return responses[index++]
        }
    }

    private object CancelingHttpTransport : HttpTransport {
        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse = throw CancellationException("refresh superseded")
    }

    private object EmptySseTransport : SseTransport {
        override fun open(path: String, headers: Map<String, String>): Flow<String> = flowOf()
    }
}
