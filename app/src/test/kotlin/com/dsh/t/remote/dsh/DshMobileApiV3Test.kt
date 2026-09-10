/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.runtime.catalogDiagnosticReason
import com.dsh.t.remote.runtime.shouldQuarantineSubagentSyncFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Exercises the v3 direct JSON contract and optional response envelope.
 * ; history:
 */
@RunWith(RobolectricTestRunner::class)
class DshMobileApiV3Test {
    private val host = HostId("host-a")
    private val session = DshSessionRef(host, "s-1")
    private val detailRef = DshDetailsRef(5, 1, "tool.call.arguments")

    @Test
    fun v3RoutesDecodeActualDirectShapesAndKeepHostScope() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"protocolVersion":3,"capability":"mobile-session-sync-v3","limits":{"maxRequestBytes":65536,"maxEvents":128,"maxBytes":524288,"maxDetailChunkBytes":65536,"maxHistoryPages":64}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"protocolVersion":3,"capability":"mobile-session-sync-v3","snapshotId":"snap-1","observedAt":10,"partial":true,"sessions":[{"sessionId":"s-1","lastSeq":4,"authoritative":true},{"sessionId":"unknown","unknown":true},{"sessionId":"baseline","baseline":"unknown"}]}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"sessionId":"s-1","acknowledgedSeq":4,"firstSeq":5,"throughSeq":5,"lastSeq":6,"lastSeqKnown":true,"caughtUp":false,"scanLimitReached":false,"hasMore":true,"projections":{"asOfSeq":5,"values":{"title":"safe"}},"events":[{"sessionId":"s-1","seq":5,"time":100,"type":"tool/call","body":{"summary":"safe","detailRef":{"seq":5,"version":1,"field":"tool.call.arguments"}}}]}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"sessionId":"s-1","hasMore":true,"nextBeforeSeq":2,"lastSeq":6,"lastSeqKnown":true,"projections":{"asOfSeq":2,"values":{"title":"older"}},"events":[{"sessionId":"s-1","seq":2,"time":90,"type":"user/message","body":{"message":{"text":"hello"}}}]}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"sessionId":"s-1","seq":5,"version":1,"field":"tool.call.arguments","contentType":"application/json","offset":0,"nextOffset":2,"totalBytes":2,"done":true,"text":"{}"}""",
                ),
            ),
        )
        val api = client(transport)

        val description = api.sessionSyncV3Description() as DshApiResult.Success
        val snapshot = api.sessionSyncV3Snapshot() as DshApiResult.Success
        val delta = api.sessionSyncV3Delta(session, afterSeq = 4, maxEvents = 1) as DshApiResult.Success
        val history = api.sessionSyncV3History(session, beforeSeq = 4, maxMessages = 1) as DshApiResult.Success
        val details = api.sessionSyncV3Details(session, detailRef, offset = 0, limit = 64 * 1024) as DshApiResult.Success

        assertEquals(3, description.value.protocolVersion)
        assertEquals("mobile-session-sync-v3", description.value.capability)
        assertEquals(64 * 1024, description.value.maxDetailChunkBytes)
        assertTrue(snapshot.value.partial)
        assertEquals(host, snapshot.value.sessions.first().ref.hostId)
        assertEquals(4L, snapshot.value.sessions.first().lastSeq)
        assertTrue(snapshot.value.sessions[1].unknown)
        assertNull(snapshot.value.sessions[1].lastSeq)
        assertFalse(snapshot.value.sessions[2].authoritative)
        assertEquals(6L, delta.value.lastSeq)
        assertTrue(delta.value.hasMore)
        assertTrue(delta.value.projectionsJson.orEmpty().contains("safe"))
        assertEquals(5L, delta.value.events.single().seq)
        assertEquals(2L, history.value.nextBeforeSeq)
        assertEquals(6L, history.value.lastSeq)
        assertTrue(history.value.projectionsJson.orEmpty().contains("older"))
        assertEquals("{}", details.value.text)
        assertEquals("application/json", details.value.contentType)
        assertEquals(
            listOf(
                "/api/mobile/v3/describe",
                "/api/mobile/v3/snapshot",
                "/api/mobile/v3/delta",
                "/api/mobile/v3/history",
                "/api/mobile/v3/details?sessionId=s-1&seq=5&version=1&field=tool.call.arguments&offset=0&limit=65536",
            ),
            transport.paths,
        )
        assertEquals("{}", JSONObject(transport.bodies[0]).toString())
        assertEquals("s-1", JSONObject(transport.bodies[1]).getString("sessionId"))
        assertEquals(4L, JSONObject(transport.bodies[1]).getLong("afterSeq"))
        assertEquals(4L, JSONObject(transport.bodies[2]).getLong("beforeSeq"))
    }

    @Test
    fun v3SupportsOptionalEnvelopeAndDetailsPost() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"ignored","result":{"ok":true,"value":{"protocolVersion":3,"capability":"mobile-session-sync-v3","snapshotId":"s","observedAt":1,"sessions":[]}}}""",
                ),
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"ignored","result":{"ok":true,"value":{"sessionId":"s-1","seq":5,"version":1,"field":"event","offset":0,"nextOffset":1,"totalBytes":1,"done":true,"text":"x"}}}""",
                ),
            ),
        )
        val api = client(transport)

        val snapshot = api.sessionSyncV3Snapshot() as DshApiResult.Success
        val details = api.sessionSyncV3DetailsPost(session, DshDetailsRef(5, 1, "event"), 0, 1) as DshApiResult.Success

        assertEquals("s", snapshot.value.snapshotId)
        assertEquals("x", details.value.text)
        assertEquals("/api/mobile/v3/snapshot", transport.paths[0])
        assertEquals("/api/mobile/v3/details", transport.paths[1])
        val body = JSONObject(transport.bodies[1])
        assertEquals("s-1", body.getString("sessionId"))
        assertEquals("event", body.getString("field"))
        assertEquals(5L, body.getLong("seq"))
    }

    @Test
    fun v3CatalogDiagnosticErrorPreservesOnlySafeClassificationMetadata() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"ignored","result":{"ok":false,"error":{"code":"subagent/catalog-diagnostic","message":"opaque remote text","details":{"reason":"corrupt","secret":"must not be used"}}}}""",
                ),
            ),
        )

        val result = client(transport).sessionSyncV3History(session)
        val failure = result as DshApiResult.Failure
        val error = failure.error as com.dsh.t.remote.model.DshApiError.Rpc
        assertEquals("subagent/catalog-diagnostic", error.code)
        assertEquals("mobile.v3.history", error.operation)
        assertEquals("{\"reason\":\"corrupt\",\"secret\":\"must not be used\"}", error.detailsJson)
    }

    @Test
    fun v3CatalogDiagnosticCodeSurvivesLegacyMissingDetails() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"type":"server-response","rpcId":"ignored","result":{"ok":false,"error":{"code":"subagent/catalog-diagnostic","message":"legacy response"}}}""",
                ),
            ),
        )

        val result = client(transport).sessionSyncV3History(session)
        val failure = result as DshApiResult.Failure
        val error = failure.error as com.dsh.t.remote.model.DshApiError.Rpc
        assertEquals("subagent/catalog-diagnostic", error.code)
        assertEquals("{}", error.detailsJson)
        assertEquals("mobile.v3.history", error.operation)
    }

    @Test
    fun v3PostHttp400PlainCatalogDiagnosticPreservesLegacyCodeWithoutReason() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    400,
                    """{"ok":false,"error":{"code":"subagent/catalog-diagnostic","message":"session unavailable","details":{}}}""",
                ),
            ),
        )

        val result = client(transport).sessionSyncV3History(session)
        val error = (result as DshApiResult.Failure).error as DshApiError.Rpc
        assertEquals("subagent/catalog-diagnostic", error.code)
        assertEquals("{}", error.detailsJson)
        assertEquals("mobile.v3.history", error.operation)
        assertNull(error.catalogDiagnosticReason())
        assertTrue(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = error.operation,
                remoteCode = error.code,
                remoteReason = error.catalogDiagnosticReason(),
            ),
        )
    }

    @Test
    fun v3GetHttp400PlainCatalogDiagnosticPreservesNewSafeReason() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    400,
                    """{"ok":false,"error":{"code":"subagent/catalog-diagnostic","message":"session unavailable","details":{"reason":"unavailable","secret":"omit"}}}""",
                ),
            ),
        )

        val result = client(transport).sessionSyncV3Description()
        val error = (result as DshApiResult.Failure).error as DshApiError.Rpc
        assertEquals("subagent/catalog-diagnostic", error.code)
        assertEquals("unavailable", error.catalogDiagnosticReason())
        assertEquals("mobile.v3.describe", error.operation)
    }

    @Test
    fun v3Http400OrdinaryRpcCodeIsRetryableAndNotQuarantined() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    400,
                    """{"ok":false,"error":{"code":"session/unavailable","message":"ordinary child failure","details":{}}}""",
                ),
            ),
        )

        val result = client(transport).sessionSyncV3History(session)
        val error = (result as DshApiResult.Failure).error as DshApiError.Rpc
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = error.operation,
                remoteCode = error.code,
                remoteReason = error.catalogDiagnosticReason(),
            ),
        )
    }

    @Test
    fun v3MalformedOrSuccessfulHttp400RemainsTransportFailure() = runBlocking {
        val malformed = client(
            QueueHttpTransport(listOf(HttpTransportResponse(400, "<html>bad gateway</html>"))),
        ).sessionSyncV3History(session)
        val malformedError = (malformed as DshApiResult.Failure).error
        assertTrue(malformedError is DshApiError.Transport)
        assertEquals(400, (malformedError as DshApiError.Transport).statusCode)

        val empty = client(
            QueueHttpTransport(listOf(HttpTransportResponse(400, ""))),
        ).sessionSyncV3History(session)
        val emptyError = (empty as DshApiResult.Failure).error
        assertTrue(emptyError is DshApiError.Transport)
        assertEquals(400, (emptyError as DshApiError.Transport).statusCode)

        val successBody = client(
            QueueHttpTransport(
                listOf(
                    HttpTransportResponse(
                        400,
                        """{"sessionId":"s-1","hasMore":false,"events":[]}""",
                    ),
                ),
            ),
        ).sessionSyncV3History(session)
        val successError = (successBody as DshApiResult.Failure).error
        assertTrue(successError is DshApiError.Transport)
        assertEquals(400, (successError as DshApiError.Transport).statusCode)
    }

    @Test
    fun v3EventsUseBoundedEncodedQueryAndDecodeBody() = runBlocking {
        val sse = RecordingSseTransport(
            flowOf(
                "data: {\"sessionId\":\"s a\",\"seq\":8,\"time\":123,\"type\":\"tool/result\",\"body\":{\"failureKind\":\"cancelled\"}}\n\n",
            ),
        )
        val api = DshMobileApiClient(host, EmptyHttpTransport, sse, Dispatchers.Unconfined)

        val event = api.sessionSyncV3Events(DshSessionRef(host, "s a"), sinceSeq = 7).take(1).toList().single()

        assertEquals("/api/mobile/v3/events?sessionId=s%20a&sinceSeq=7", sse.path)
        assertEquals("s a", event.sessionId)
        assertEquals(8L, event.seq)
        assertEquals("tool/result", event.type)
        assertTrue(event.bodyJson.orEmpty().contains("cancelled"))
    }

    @Test
    fun v3EventsRejectMalformedDataAndRetainGlobalControlWithoutSession() = runBlocking {
        val malformed = RecordingSseTransport(
            flowOf("data: {\"type\":\"tool/call\",\"body\":{}}\n\n"),
        )
        val malformedError = runCatching {
            DshMobileApiClient(host, EmptyHttpTransport, malformed, Dispatchers.Unconfined)
                .sessionSyncV3Events(session)
                .take(1)
                .toList()
        }.exceptionOrNull()
        assertTrue(malformedError is MobileSyncReadException)
        assertTrue((malformedError as MobileSyncReadException).apiError is com.dsh.t.remote.model.DshApiError.Protocol)

        val global = RecordingSseTransport(
            flowOf("data: {\"type\":\"control/stream-error\"}\n\n"),
        )
        val event = DshMobileApiClient(host, EmptyHttpTransport, global, Dispatchers.Unconfined)
            .sessionSyncV3Events()
            .take(1)
            .toList()
            .single()
        assertEquals("", event.sessionId)
        assertEquals("control/stream-error", event.type)

        val eof = RecordingSseTransport(flowOf())
        val eofError = runCatching {
            DshMobileApiClient(host, EmptyHttpTransport, eof, Dispatchers.Unconfined)
                .sessionSyncV3Events()
                .toList()
        }.exceptionOrNull()
        assertTrue(eofError is MobileSyncReadException)
    }

    @Test
    fun v3HistoryMissingEventsIsProtocolFailureNotEmptyHistory() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(HttpTransportResponse(200, "{\"sessionId\":\"s-1\",\"hasMore\":false}")),
        )
        val result = client(transport).sessionSyncV3History(session)
        assertTrue(result is DshApiResult.Failure)
        assertTrue((result as DshApiResult.Failure).error is com.dsh.t.remote.model.DshApiError.Protocol)
    }

    @Test
    fun detailWindowRejectsOverLimitBeforeTransport() = runBlocking {
        val transport = RecordingHttpTransport(HttpTransportResponse(500, "not called"))
        val result = DshMobileApiClient(host, transport, EmptySseTransport, Dispatchers.Unconfined)
            .sessionSyncV3Details(session, detailRef, offset = 0, limit = 64 * 1024 + 1)

        assertTrue(result is DshApiResult.Failure)
        assertTrue((result as DshApiResult.Failure).error.toString().contains("64 KiB"))
        assertEquals(null, transport.path)
    }

    @Test
    fun normalizerHydratesTextRefsButLeavesToolDetailsLazy() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"sessionId":"s-1","seq":8,"version":1,"field":"message.content","offset":0,"nextOffset":4,"totalBytes":4,"done":true,"text":"full"}""",
                ),
            ),
        )
        val api = client(transport)
        val normalizer = DshV3EventNormalizer(api)

        val textEntry = normalizer.toHistoryEntry(
            com.dsh.t.remote.model.DshSessionSyncV3Event(
                sessionId = "s-1",
                seq = 8,
                type = "assistant/message",
                bodyJson = """{"message":{"content":[{"type":"text","preview":"full","detailRef":{"seq":8,"version":1,"field":"message.content"}}]}}""",
            ),
        )
        val toolEntry = normalizer.toHistoryEntry(
            com.dsh.t.remote.model.DshSessionSyncV3Event(
                sessionId = "s-1",
                seq = 9,
                type = "tool/call",
                bodyJson = """{"callId":"c-1","name":"shell","detailRef":{"seq":9,"version":1,"field":"tool.call.arguments"}}""",
            ),
        )

        val content = JSONObject(textEntry.eventJson).getJSONObject("data").getJSONObject("message").getJSONArray("content").getJSONObject(0)
        assertEquals("full", content.getString("text"))
        assertFalse(content.has("detailRef"))
        assertTrue(JSONObject(toolEntry.eventJson).getJSONObject("data").has("detailRef"))
        assertEquals(1, transport.paths.size)
    }

    @Test
    fun normalizerHydratesUntypedSafeDetailTextAndRestoresHeaderConfig() = runBlocking {
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    200,
                    """{"sessionId":"s-1","seq":10,"version":1,"field":"approval.reason","offset":0,"nextOffset":8,"totalBytes":8,"done":true,"text":"complete"}""",
                ),
            ),
        )
        val api = client(transport)
        val normalizer = DshV3EventNormalizer(api)
        val approval = normalizer.toHistoryEntry(
            com.dsh.t.remote.model.DshSessionSyncV3Event(
                sessionId = "s-1",
                seq = 10,
                type = "approval/asked",
                bodyJson = """{"approvalId":"a-1","reason":{"preview":"short","detailRef":{"seq":10,"version":1,"field":"approval.reason"}}}""",
            ),
        )
        val approvalData = JSONObject(approval.eventJson).getJSONObject("data")
        assertEquals("complete", approvalData.getString("reason"))

        val header = com.dsh.t.remote.model.DshSessionSyncV3Event(
            sessionId = "s-1",
            seq = 11,
            type = "request/header",
            bodyJson = """{"model":{"provider":"p","model":"m","reasoningEffort":"high","temperature":0.2,"maxTokens":42,"stop":["END"]},"adapterDefaults":{"maxTokens":true},"reason":"selected"}""",
        ).toHistoryEntry()
        val config = JSONObject(header.eventJson).getJSONObject("data")
            .getJSONObject("header").getJSONObject("config")
        assertEquals("p", config.getString("provider"))
        assertEquals(42, config.getInt("maxTokens"))
        assertEquals("END", config.getJSONArray("stop").getString(0))
        assertEquals(
            true,
            JSONObject(header.eventJson).getJSONObject("data")
                .getJSONObject("header").getJSONObject("adapterDefaults").getBoolean("maxTokens"),
        )
    }

    private fun client(transport: HttpTransport): DshMobileApiClient = DshMobileApiClient(
        hostId = host,
        http = transport,
        sse = EmptySseTransport,
        parsingDispatcher = Dispatchers.Unconfined,
    )

    private class QueueHttpTransport(private val responses: List<HttpTransportResponse>) : HttpTransport {
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        private var index = 0

        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            return responses[index++]
        }

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            bodies += body
            return responses[index++]
        }
    }

    private class RecordingHttpTransport(private val response: HttpTransportResponse) : HttpTransport {
        var path: String? = null

        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse {
            this.path = path
            return response
        }

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse {
            this.path = path
            return response
        }
    }

    private class RecordingSseTransport(private val chunks: Flow<String>) : SseTransport {
        var path: String? = null

        override fun open(path: String, headers: Map<String, String>): Flow<String> {
            this.path = path
            return chunks
        }
    }

    private object EmptyHttpTransport : HttpTransport {
        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse = HttpTransportResponse(500, "not called")

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse = HttpTransportResponse(500, "not called")
    }

    private object EmptySseTransport : SseTransport {
        override fun open(path: String, headers: Map<String, String>): Flow<String> = flowOf()
    }
}
