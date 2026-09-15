/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_CAPABILITY
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_MODE
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshResponseResult
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3Delta
import com.dsh.t.remote.model.DshSessionSyncV3Description
import com.dsh.t.remote.model.DshSessionSyncV3Event
import com.dsh.t.remote.model.DshSessionSyncV3HistoryPage
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercises the public protocol-selection seam rather than private negotiation state.
 * ; history:
 */
@RunWith(RobolectricTestRunner::class)
class NegotiatedDshMobileApiTest {
    private val host = HostId("host-a")
    private val session = DshSessionRef(host, "session-1")

    @Test
    fun partialSnapshotRemainsPartialEvenWithNoUnknownItems() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        Mockito.`when`(delegate.sessionSyncV3Snapshot()).thenReturn(
            DshApiResult.Success(
                com.dsh.t.remote.model.DshSessionSyncV3Snapshot(
                    protocolVersion = 3,
                    snapshotId = "partial-directory",
                    observedAt = 1L,
                    partial = true,
                    sessions = emptyList(),
                ),
            ),
        )
        val result = negotiated(delegate).sessionSyncSnapshot() as DshApiResult.Success
        assertTrue(result.value.partial)
    }

    @Test
    fun concurrentMuxAndHistory_shareOneNegotiation() = runBlocking<Unit> {
        val delegate = mockDelegate()
        val descriptionCalls = AtomicInteger()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenAnswer {
            descriptionCalls.incrementAndGet()
            Thread.sleep(20)
            DshApiResult.Success(v3Description())
        }
        Mockito.`when`(delegate.sessionSyncV3History(session, null, null)).thenReturn(
            DshApiResult.Success(
                DshSessionSyncV3HistoryPage(
                    sessionId = session.sessionId,
                    hasMore = false,
                    events = listOf(v3Event(seq = 1L)),
                ),
            ),
        )
        Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(flowOf(v3Event(seq = 2L)))
        val api = negotiated(delegate)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)

        val history = async(Dispatchers.Default) {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            api.history(session)
        }
        val mux = async(Dispatchers.Default) {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            api.muxEvents().toList()
        }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()

        val historyResult = history.await()
        val muxEvents = mux.await()
        assertTrue(historyResult is DshApiResult.Success)
        assertEquals(1, (historyResult as DshApiResult.Success).value.entries.size)
        assertEquals(1, muxEvents.size)
        assertEquals(1, descriptionCalls.get())
        Mockito.verify(delegate).sessionSyncV3Description()
    }

    @Test
    fun v3Negotiation_routesHistoryDeltaAndLiveEvents() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        Mockito.`when`(delegate.sessionSyncV3History(session, 17L, 128)).thenReturn(
            DshApiResult.Success(
                DshSessionSyncV3HistoryPage(
                    sessionId = session.sessionId,
                    hasMore = true,
                    nextBeforeSeq = 11L,
                    projectionsJson = "{\"history\":true}",
                    events = listOf(v3Event(seq = 12L, type = "user/message")),
                ),
            ),
        )
        Mockito.`when`(delegate.sessionSyncV3Delta(session, 12L, 128)).thenReturn(
            DshApiResult.Success(
                DshSessionSyncV3Delta(
                    sessionId = session.sessionId,
                    acknowledgedSeq = 12L,
                    firstSeq = 13L,
                    throughSeq = 14L,
                    lastSeq = 14L,
                    caughtUp = true,
                    projectionsJson = "{\"delta\":true}",
                    events = listOf(v3Event(seq = 13L, type = "assistant/message")),
                ),
            ),
        )
        Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(
            flowOf(v3Event(seq = 15L, type = "tool/result")),
        )
        val api = negotiated(delegate)

        val historyResult = api.history(session, beforeSeq = 17, maxMessages = 200)
        val deltaResult = api.historyDelta(session, afterSeq = 12L, maxEvents = 200)
        val liveEvents = api.muxEvents().toList()

        assertTrue(historyResult is DshApiResult.Success)
        val history = (historyResult as DshApiResult.Success).value
        assertTrue(history.hasMore)
        assertEquals("{\"history\":true}", history.projectionsJson)
        assertEquals(12L, JSONObject(history.entries.single().eventJson).getLong("seq"))

        assertTrue(deltaResult is DshApiResult.Success)
        val delta = (deltaResult as DshApiResult.Success).value
        assertEquals(12L, delta.acknowledgedSeq)
        assertEquals(14L, delta.lastSeq)
        assertTrue(delta.caughtUp)
        assertEquals("{\"delta\":true}", delta.projectionsJson)
        assertEquals(13L, JSONObject(delta.entries.single().eventJson).getLong("seq"))

        val live = liveEvents.single() as DshMuxEvent.SessionEvent
        assertEquals(session.sessionId, live.sessionId)
        assertEquals(15L, JSONObject(live.eventJson).getLong("seq"))

        Mockito.verify(delegate).sessionSyncV3History(session, 17L, 128)
        Mockito.verify(delegate).sessionSyncV3Delta(session, 12L, 128)
        Mockito.verify(delegate).sessionSyncV3Events()
        Mockito.verify(delegate).sessionSyncV3Description()
    }

    @Test
    fun missingV3With404_fallsBackForMuxAndHistory() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(
            DshApiResult.Failure(DshApiError.Transport(statusCode = 404, message = "missing")),
        )
        val legacyEvent = DshMuxEvent.Raw("legacy-rpc", "session/queue", "{}", "{}")
        Mockito.`when`(delegate.muxEvents()).thenReturn(flowOf(legacyEvent))
        val legacyHistory = DshApiResult.Success(DshSessionHistory(emptyList(), false, null))
        Mockito.`when`(delegate.history(session, null, null)).thenReturn(legacyHistory)
        val api = negotiated(delegate)

        val muxEvents = api.muxEvents().toList()
        val history = api.history(session)

        assertEquals(listOf(legacyEvent), muxEvents)
        assertEquals(legacyHistory, history)
        Mockito.verify(delegate).muxEvents()
        Mockito.verify(delegate).history(session, null, null)
        Mockito.verify(delegate, Mockito.never()).sessionSyncV3Events()
        Mockito.verify(delegate, Mockito.never()).sessionSyncV3History(session, null, null)
        Mockito.verify(delegate).sessionSyncV3Description()
    }

    @Test
    fun epochBoundV3HistoryCarriesBaselineAndMuxForwardsOnlyAssistantFrames() = runBlocking<Unit> {
        val delegate = mockDelegate()
        val epoch = "epoch-1"
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(
            DshApiResult.Success(
                v3Description().copy(
                    capabilities = listOf(DSH_HISTORY_EPOCH_CAPABILITY),
                    historyEpoch = epoch,
                    historyEpochMode = DSH_HISTORY_EPOCH_MODE,
                ),
            ),
        )
        val baseline = DshAssistantStreamBaseline(revision = 4)
        Mockito.`when`(delegate.sessionSyncV3History(session, null, null, epoch)).thenReturn(
            DshApiResult.Success(
                DshSessionSyncV3HistoryPage(
                    sessionId = session.sessionId,
                    hasMore = false,
                    events = emptyList(),
                    historyEpoch = epoch,
                    historyEpochMode = DSH_HISTORY_EPOCH_MODE,
                    assistantStream = baseline,
                ),
            ),
        )
        Mockito.`when`(delegate.muxEvents()).thenReturn(
            flowOf(
                DshMuxEvent.AssistantStream(
                    rpcId = "live-1",
                    sessionId = session.sessionId,
                    historyEpoch = epoch,
                    frame = DshAssistantStreamFrame.Baseline(baseline),
                ),
                DshMuxEvent.Raw("ignored", "session/event", "{}", "{}"),
            ),
        )
        Mockito.`when`(delegate.sessionSyncV3Events(expectedHistoryEpoch = epoch)).thenReturn(
            flowOf(
                DshSessionSyncV3Event(
                    sessionId = session.sessionId,
                    type = "control/history-baseline",
                    bodyJson = JSONObject()
                        .put("historyEpoch", epoch)
                        .put("historyEpochMode", DSH_HISTORY_EPOCH_MODE)
                        .put("baselineRequired", false)
                        .toString(),
                    historyEpoch = epoch,
                    historyEpochMode = DSH_HISTORY_EPOCH_MODE,
                ),
            ),
        )

        val api = negotiated(delegate)
        val history = api.history(session) as DshApiResult.Success
        val events = api.muxEvents().toList()

        assertEquals(baseline, history.value.assistantStream)
        assertEquals(1, events.size)
        assertTrue(events.single() is DshMuxEvent.AssistantStream)
    }

    @Test
    fun transient503_doesNotFallBackToLegacyHistory() = runBlocking<Unit> {
        val delegate = mockDelegate()
        val failure = DshApiResult.Failure(
            DshApiError.Transport(statusCode = 503, message = "temporary"),
        )
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(failure)
        Mockito.`when`(delegate.history(session, null, null)).thenReturn(
            DshApiResult.Success(DshSessionHistory(emptyList(), false, null)),
        )
        val api = negotiated(delegate)

        val result = api.history(session)

        assertEquals(failure, result)
        Mockito.verify(delegate, Mockito.never()).history(session, null, null)
        Mockito.verify(delegate, Mockito.never()).sessionSyncV3History(session, null, null)
    }

    @Test
    fun timeoutCancellation_doesNotFallBackToLegacyMux() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.doThrow(CancellationException("v3 timeout"))
            .`when`(delegate)
            .sessionSyncV3Description()
        Mockito.`when`(delegate.muxEvents()).thenReturn(
            flowOf(DshMuxEvent.Raw("legacy-rpc", "session/event", "{}", "{}")),
        )
        val api = negotiated(delegate)

        try {
            api.muxEvents().toList()
            fail("timeout must not be downgraded to the legacy mux")
        } catch (cancelled: CancellationException) {
            assertEquals("v3 timeout", cancelled.message)
        }
        Mockito.verify(delegate, Mockito.never()).muxEvents()
    }

    @Test
    fun streamOverflow_controlIsAReconnectSignalNotRawMuxData() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(
            flowOf(
                DshSessionSyncV3Event(
                    sessionId = session.sessionId,
                    seq = null,
                    time = null,
                    type = "control/stream-overflow",
                    bodyJson = "{}",
                ),
            ),
        )
        val api = negotiated(delegate)

        try {
            api.muxEvents().toList()
            fail("stream overflow must not be emitted as a generic Raw mux event")
        } catch (failure: MobileSyncReadException) {
            assertTrue(failure.apiError is DshApiError.Protocol)
            assertEquals("stream-overflow", (failure.apiError as DshApiError.Protocol).message)
        }
        Mockito.verify(delegate, Mockito.never()).muxEvents()
    }

    @Test
    fun sessionStreamError_isScopedAndDoesNotEndTheMux() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(
            flowOf(
                DshSessionSyncV3Event(
                    sessionId = session.sessionId,
                    seq = null,
                    time = null,
                    type = "control/stream-error",
                    bodyJson = JSONObject()
                        .put("failureKind", "session-follow")
                        .put("action", "retry-session")
                        .put("source", "subagent/catalog-diagnostic")
                        .toString(),
                ),
                v3Event(seq = 3L),
            ),
        )
        val events = negotiated(delegate).muxEvents().toList()

        assertEquals(2, events.size)
        val failure = events[0] as DshMuxEvent.SessionStreamFailure
        assertEquals(session.sessionId, failure.sessionId)
        assertEquals("session-follow", failure.failureKind)
        assertEquals("retry-session", failure.action)
        assertEquals("subagent/catalog-diagnostic", failure.source)
        assertEquals(3L, JSONObject((events[1] as DshMuxEvent.SessionEvent).eventJson).getLong("seq"))
    }

    @Test
    fun unclassifiedOrBlankSessionStreamError_remainsAReconnectSignal() = runBlocking<Unit> {
        val cases = listOf(
            DshSessionSyncV3Event(
                sessionId = session.sessionId,
                type = "control/stream-error",
                bodyJson = JSONObject().put("failureKind", "session-follow").toString(),
            ),
            DshSessionSyncV3Event(
                sessionId = "",
                type = "control/stream-error",
                bodyJson = JSONObject()
                    .put("failureKind", "session-follow")
                    .put("action", "retry-session")
                    .toString(),
            ),
        )
        cases.forEach { control ->
            val delegate = mockDelegate()
            Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
            Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(flowOf(control))

            val failure = runCatching { negotiated(delegate).muxEvents().toList() }.exceptionOrNull()
            val streamFailure = failure as? MobileSyncReadException
            assertTrue(streamFailure != null)
            assertTrue(streamFailure?.apiError is DshApiError.Protocol)
            assertEquals("stream-error", (streamFailure?.apiError as DshApiError.Protocol).message)
        }
    }

    @Test
    fun v3History_rejectsHostMismatchBeforeReadingHistory() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        val foreignSession = DshSessionRef(HostId("host-b"), session.sessionId)
        val api = negotiated(delegate)

        val result = api.history(foreignSession)

        assertTrue(result is DshApiResult.Failure)
        val error = (result as DshApiResult.Failure).error
        assertTrue(error is DshApiError.HostMismatch)
        val mismatch = error as DshApiError.HostMismatch
        assertEquals(host, mismatch.expected)
        assertEquals(foreignSession.hostId, mismatch.actual)
        Mockito.verify(delegate, Mockito.never()).sessionSyncV3History(foreignSession, null, null)
    }

    @Test
    fun v3History_rejectsReturnedSessionMismatch() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        Mockito.`when`(delegate.sessionSyncV3History(session, null, null)).thenReturn(
            DshApiResult.Success(
                DshSessionSyncV3HistoryPage(
                    sessionId = "different-session",
                    hasMore = false,
                    events = emptyList(),
                ),
            ),
        )
        val api = negotiated(delegate)

        val result = api.history(session)

        assertTrue(result is DshApiResult.Failure)
        val error = (result as DshApiResult.Failure).error
        assertTrue(error is DshApiError.Protocol)
        assertEquals("invalid mobile v3 response", (error as DshApiError.Protocol).message)
        Mockito.verify(delegate).sessionSyncV3History(session, null, null)
    }

    @Test
    fun controlEvents_preserveApprovalAndQuestionRpcRouting() = runBlocking<Unit> {
        val delegate = mockDelegate()
        Mockito.`when`(delegate.sessionSyncV3Description()).thenReturn(DshApiResult.Success(v3Description()))
        val approvalBody = JSONObject()
            .put("requestRpcId", "approval-rpc")
            .put("approvalId", "approval-1")
            .put("toolName", "shell")
            .put("callId", "call-1")
            .put("reason", "confirm command")
            .put("originSeq", 41L)
        val questions = JSONArray().put(JSONObject().put("id", "q-1").put("text", "Proceed?"))
        val questionBody = JSONObject()
            .put("questionRpcId", "question-rpc")
            .put("questions", questions)
            .put("originSeq", 42L)
        Mockito.`when`(delegate.sessionSyncV3Events()).thenReturn(
            flowOf(
                DshSessionSyncV3Event(session.sessionId, null, null, "control/approval/requested", approvalBody.toString()),
                DshSessionSyncV3Event(session.sessionId, null, null, "control/question/requested", questionBody.toString()),
            ),
        )
        val approvalResponse = DshResponseResult.Success(mapOf("approved" to true))
        val questionResponse = DshResponseResult.Success(mapOf("answers" to listOf("yes")))
        val approvalReceipt = DshApiResult.Success(DshRpcReceipt(accepted = true))
        val questionReceipt = DshApiResult.Success(DshRpcReceipt(accepted = true))
        Mockito.`when`(delegate.respond("approval-rpc", approvalResponse)).thenReturn(approvalReceipt)
        Mockito.`when`(delegate.respond("question-rpc", questionResponse)).thenReturn(questionReceipt)
        val api = negotiated(delegate)

        val events = api.muxEvents().toList()
        val approval = events[0] as DshMuxEvent.ApprovalRequested
        val question = events[1] as DshMuxEvent.QuestionRequested
        assertEquals("approval-rpc", approval.rpcId)
        assertEquals("approval-1", approval.approvalId)
        assertEquals(41L, approval.originSeq)
        assertEquals("question-rpc", question.rpcId)
        assertEquals(questions.toString(), question.questionsJson)
        assertEquals(42L, question.originSeq)

        assertEquals(approvalReceipt, api.respond("approval-rpc", approvalResponse))
        assertEquals(questionReceipt, api.respond("question-rpc", questionResponse))
        Mockito.verify(delegate).respond("approval-rpc", approvalResponse)
        Mockito.verify(delegate).respond("question-rpc", questionResponse)
    }

    private fun mockDelegate(): DshMobileApi = Mockito.mock(DshMobileApi::class.java).also { delegate ->
        Mockito.`when`(delegate.hostId).thenReturn(host)
        Mockito.`when`(delegate.muxEvents()).thenReturn(emptyFlow())
    }

    private fun negotiated(delegate: DshMobileApi): NegotiatedDshMobileApi = NegotiatedDshMobileApi(delegate) { event ->
        DshHistoryEntry(
            eventJson = JSONObject()
                .put("seq", event.seq)
                .put("type", event.type)
                .toString(),
            viewJson = "view:${event.type}",
        )
    }

    private fun v3Description() = DshSessionSyncV3Description(
        protocolVersion = 3,
        capability = "mobile-session-sync-v3",
        maxRequestBytes = 65_536,
        maxEvents = 128,
        maxBytes = 524_288,
        maxInlineBytes = 16_384,
        maxDetailChunkBytes = 65_536,
        maxHistoryPages = 64,
    )

    private fun v3Event(
        seq: Long,
        type: String = "assistant/message",
    ) = DshSessionSyncV3Event(
        sessionId = session.sessionId,
        seq = seq,
        time = 100L + seq,
        type = type,
        bodyJson = "{}",
    )
}
