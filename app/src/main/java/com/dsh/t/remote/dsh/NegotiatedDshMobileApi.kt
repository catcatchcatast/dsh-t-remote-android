/*
 * DSH T-remote: one per-Host capability decision for all mobile read paths.
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh

import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_CAPABILITY
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_LEGACY
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_MODE
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_MODE_LEGACY
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncMode
import com.dsh.t.remote.model.DshSessionSyncNegotiation
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncSnapshotItem
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.DshSessionSyncV3Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Keeps startup mux, latest/history and recovery on the same negotiated protocol. */
class NegotiatedDshMobileApi(
    private val delegate: DshMobileApi,
    private val normalize: suspend (DshSessionSyncV3Event) -> DshHistoryEntry = DshV3EventNormalizer(delegate)::toHistoryEntry,
) : DshMobileApi by delegate {
    private val negotiationMutex = Mutex()
    private var selected: DshSessionSyncNegotiation? = null

    private suspend fun negotiation(): DshApiResult<DshSessionSyncNegotiation> = negotiationMutex.withLock {
        selected?.let { return@withLock DshApiResult.Success(it) }
        val selection = when (val result = delegate.sessionSyncV3Description()) {
            is DshApiResult.Success -> {
                if (result.value.protocolVersion != 3 || result.value.capability != "mobile-session-sync-v3") {
                    return@withLock DshApiResult.Failure(DshApiError.Protocol("incompatible mobile v3 capability"))
                }
                val supportsHistoryEpoch = DSH_HISTORY_EPOCH_CAPABILITY in result.value.capabilities
                if (supportsHistoryEpoch) {
                    val epoch = result.value.historyEpoch
                    if (epoch.isNullOrBlank() || result.value.historyEpochMode != DSH_HISTORY_EPOCH_MODE) {
                        return@withLock DshApiResult.Failure(DshApiError.Protocol("history-epoch-unavailable"))
                    }
                    DshSessionSyncNegotiation(
                        mode = DshSessionSyncMode.V3,
                        v3 = result.value,
                        historyEpoch = epoch,
                        historyEpochMode = DSH_HISTORY_EPOCH_MODE,
                        requiresHistoryEpoch = true,
                    )
                } else {
                    val epochIsLegacy = result.value.historyEpoch == null || result.value.historyEpoch == DSH_HISTORY_EPOCH_LEGACY
                    val modeIsLegacy = result.value.historyEpochMode == null || result.value.historyEpochMode == DSH_HISTORY_EPOCH_MODE_LEGACY
                    if (!epochIsLegacy || !modeIsLegacy) {
                        return@withLock DshApiResult.Failure(DshApiError.Protocol("history-epoch-unavailable"))
                    }
                    DshSessionSyncNegotiation(
                        mode = DshSessionSyncMode.V3,
                        v3 = result.value,
                        historyEpoch = DSH_HISTORY_EPOCH_LEGACY,
                        historyEpochMode = DSH_HISTORY_EPOCH_MODE_LEGACY,
                    )
                }
            }

            is DshApiResult.Failure -> {
                val absent = when (val error = result.error) {
                    is DshApiError.Transport -> error.statusCode == 404
                    is DshApiError.Protocol -> error.message == "mobile-session-sync-v3 is unavailable"
                    else -> false
                }
                if (!absent) return@withLock result
                // Missing sync plugins never prevent the ordinary v2 mux/session UI from working.
                DshSessionSyncNegotiation(DshSessionSyncMode.LEGACY_V2)
            }
        }
        selected = selection
        DshApiResult.Success(selection)
    }

    private suspend fun usesV3(): Boolean = when (val result = negotiation()) {
        is DshApiResult.Success -> result.value.mode == DshSessionSyncMode.V3
        is DshApiResult.Failure -> throw MobileSyncReadException(result.error)
    }

    private suspend fun currentNegotiation(): DshSessionSyncNegotiation = when (val result = negotiation()) {
        is DshApiResult.Success -> result.value
        is DshApiResult.Failure -> throw MobileSyncReadException(result.error)
    }

    private suspend fun invalidateNegotiation() {
        negotiationMutex.withLock { selected = null }
    }

    private suspend fun requireBoundHistoryEpoch(
        negotiation: DshSessionSyncNegotiation,
        historyEpoch: String?,
        historyEpochMode: String?,
    ) {
        val code = when {
            negotiation.requiresHistoryEpoch && (historyEpoch.isNullOrBlank() || historyEpochMode != DSH_HISTORY_EPOCH_MODE) ->
                "history-epoch-unavailable"

            negotiation.requiresHistoryEpoch && historyEpoch != negotiation.historyEpoch -> "history-epoch-mismatch"

            !negotiation.requiresHistoryEpoch && historyEpoch != null && historyEpoch != DSH_HISTORY_EPOCH_LEGACY ->
                "history-epoch-unavailable"

            !negotiation.requiresHistoryEpoch && historyEpochMode != null && historyEpochMode != DSH_HISTORY_EPOCH_MODE_LEGACY ->
                "history-epoch-unavailable"

            else -> null
        }
        if (code != null) {
            invalidateNegotiation()
            throw MobileSyncReadException(DshApiError.Protocol(code))
        }
    }

    /** Every v3 stateful route is bound to the epoch selected by the description handshake. */
    private fun boundHistoryEpoch(negotiation: DshSessionSyncNegotiation): String? =
        negotiation.historyEpoch.takeIf { negotiation.requiresHistoryEpoch }

    private fun boundDetailEpoch(
        negotiation: DshSessionSyncNegotiation,
        ref: DshDetailsRef,
        requested: String?,
    ): String? {
        if (!negotiation.requiresHistoryEpoch) return null
        if (ref.historyEpoch != null && ref.historyEpoch != negotiation.historyEpoch) {
            throw MobileSyncReadException(DshApiError.Protocol("history-epoch-mismatch"))
        }
        if (requested != null && requested != negotiation.historyEpoch) {
            throw MobileSyncReadException(DshApiError.Protocol("history-epoch-mismatch"))
        }
        return negotiation.historyEpoch
    }

    override suspend fun sessionSyncDescription(): DshApiResult<DshSessionSyncDescription> = guarded {
        when (val result = negotiation()) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                val v3 = result.value.v3
                if (v3 == null) {
                    when (val legacy = delegate.sessionSyncDescription()) {
                        is DshApiResult.Success -> DshApiResult.Success(
                            legacy.value.copy(
                                historyEpoch = DSH_HISTORY_EPOCH_LEGACY,
                                historyEpochMode = DSH_HISTORY_EPOCH_MODE_LEGACY,
                            ),
                            legacy.rawEnvelope,
                        )

                        is DshApiResult.Failure -> legacy
                    }
                } else {
                    DshApiResult.Success(
                        DshSessionSyncDescription(
                            protocolVersion = 3,
                            capability = v3.capability,
                            maxEvents = v3.maxEvents,
                            scanPageMessages = v3.maxEvents,
                            maxScanPages = v3.maxHistoryPages,
                            historyEpoch = result.value.historyEpoch,
                            historyEpochMode = result.value.historyEpochMode,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun sessionSyncSnapshot(): DshApiResult<DshSessionSyncSnapshot> = guarded {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) {
            return@guarded when (val legacy = delegate.sessionSyncSnapshot()) {
                is DshApiResult.Success -> DshApiResult.Success(
                    legacy.value.copy(
                        historyEpoch = DSH_HISTORY_EPOCH_LEGACY,
                        historyEpochMode = DSH_HISTORY_EPOCH_MODE_LEGACY,
                    ),
                    legacy.rawEnvelope,
                )

                is DshApiResult.Failure -> legacy
            }
        }
        when (val result = delegate.sessionSyncV3Snapshot(boundHistoryEpoch(negotiation))) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                requireBoundHistoryEpoch(negotiation, result.value.historyEpoch, result.value.historyEpochMode)
                DshApiResult.Success(
                    DshSessionSyncSnapshot(
                        result.value.protocolVersion,
                        result.value.snapshotId,
                        result.value.observedAt,
                        result.value.sessions.map { item ->
                            DshSessionSyncSnapshotItem(
                                item.ref,
                                item.lastSeq ?: -1L,
                                item.authoritative && !item.unknown && item.lastSeq != null,
                            )
                        },
                        partial = result.value.partial,
                        historyEpoch = negotiation.historyEpoch,
                        historyEpochMode = negotiation.historyEpochMode,
                    ),
                )
            }
        }
    }

    override suspend fun history(session: DshSessionRef, beforeSeq: Int?, maxMessages: Int?): DshApiResult<DshSessionHistory> = guarded {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) return@guarded delegate.history(session, beforeSeq, maxMessages)
        requireHost(session)
        when (
            val result = delegate.sessionSyncV3History(
                session,
                beforeSeq?.toLong(),
                maxMessages?.coerceIn(1, 128),
                boundHistoryEpoch(negotiation),
            )
        ) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                requireBoundHistoryEpoch(negotiation, result.value.historyEpoch, result.value.historyEpochMode)
                require(result.value.sessionId == session.sessionId) { "history session mismatch" }
                val entries = result.value.events.map { event ->
                    requireSession(event, session)
                    normalize(event)
                }
                DshApiResult.Success(
                    DshSessionHistory(
                        entries = entries,
                        hasMore = result.value.hasMore,
                        projectionsJson = result.value.projectionsJson,
                        historyEpoch = negotiation.historyEpoch,
                        assistantStream = result.value.assistantStream,
                    ),
                )
            }
        }
    }

    override suspend fun historyDelta(session: DshSessionRef, afterSeq: Long, maxEvents: Int?): DshApiResult<DshSessionDelta> = guarded {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) return@guarded delegate.historyDelta(session, afterSeq, maxEvents)
        requireHost(session)
        when (
            val result = delegate.sessionSyncV3Delta(
                session,
                afterSeq,
                maxEvents?.coerceIn(1, 128),
                boundHistoryEpoch(negotiation),
            )
        ) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                val delta = result.value
                requireBoundHistoryEpoch(negotiation, delta.historyEpoch, delta.historyEpochMode)
                require(delta.sessionId == session.sessionId) { "delta session mismatch" }
                val entries = delta.events.map { event ->
                    requireSession(event, session)
                    normalize(event)
                }
                DshApiResult.Success(
                    DshSessionDelta(
                        entries,
                        delta.acknowledgedSeq,
                        delta.firstSeq,
                        delta.throughSeq,
                        delta.lastSeq ?: delta.throughSeq,
                        delta.caughtUp && delta.lastSeqKnown,
                        delta.scanLimitReached,
                        delta.projectionsJson,
                    ),
                )
            }
        }
    }

    override fun muxEvents(): Flow<DshMuxEvent> = channelFlow {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) {
            delegate.muxEvents().collect(::send)
            return@channelFlow
        }
        // The v3 durable stream remains authoritative for history and cursor progression. The
        // legacy mux carrier is retained only for cursorless assistant presentation frames.
        launch {
            delegate.muxEvents().collect { event ->
                if (event !is DshMuxEvent.AssistantStream) return@collect
                if (!negotiation.requiresHistoryEpoch) return@collect
                if (event.historyEpoch != negotiation.historyEpoch) {
                    invalidateNegotiation()
                    throw MobileSyncReadException(DshApiError.Protocol("history-epoch-mismatch"))
                }
                send(event)
            }
        }
        var awaitingBaseline = negotiation.requiresHistoryEpoch
        delegate.sessionSyncV3Events(expectedHistoryEpoch = boundHistoryEpoch(negotiation)).collect { event ->
            if (awaitingBaseline) {
                if (event.type != "control/history-baseline") {
                    invalidateNegotiation()
                    throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
                }
                requireBoundHistoryEpoch(negotiation, event.historyEpoch, event.historyEpochMode)
                requireHistoryBaselineBody(event, negotiation)
                awaitingBaseline = false
                return@collect
            }
            if (negotiation.requiresHistoryEpoch) {
                requireBoundHistoryEpoch(negotiation, event.historyEpoch, event.historyEpochMode)
            } else if (event.type == "control/history-baseline") {
                requireLegacyHistoryBaseline(event)
                return@collect
            }
            if (!event.type.startsWith("control/")) {
                require(event.seq != null) { "missing durable event sequence" }
                val entry = normalize(event)
                send(
                    DshMuxEvent.SessionEvent(
                        "mobile-v3-stream",
                        event.sessionId,
                        entry.eventJson,
                        entry.viewJson,
                        "{}",
                        "{}",
                        event.historyEpoch,
                    ),
                )
            } else {
                decodeControl(event)?.let { send(it) }
            }
        }
        if (awaitingBaseline) throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
    }

    override suspend fun sessionSyncV3Details(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int,
        limit: Int,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3DetailChunk> = guarded {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) {
            return@guarded delegate.sessionSyncV3Details(session, ref, offset, limit, expectedHistoryEpoch)
        }
        requireHost(session)
        val expected = boundDetailEpoch(negotiation, ref, expectedHistoryEpoch)
        when (val result = delegate.sessionSyncV3Details(session, ref, offset, limit, expected)) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                requireBoundHistoryEpoch(negotiation, result.value.historyEpoch, result.value.historyEpochMode)
                if (negotiation.requiresHistoryEpoch && result.value.ref.historyEpoch != negotiation.historyEpoch) {
                    throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
                }
                DshApiResult.Success(result.value, result.rawEnvelope)
            }
        }
    }

    override suspend fun sessionSyncV3DetailsPost(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int,
        limit: Int,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3DetailChunk> = guarded {
        val negotiation = currentNegotiation()
        if (negotiation.mode != DshSessionSyncMode.V3) {
            return@guarded delegate.sessionSyncV3DetailsPost(session, ref, offset, limit, expectedHistoryEpoch)
        }
        requireHost(session)
        val expected = boundDetailEpoch(negotiation, ref, expectedHistoryEpoch)
        when (val result = delegate.sessionSyncV3DetailsPost(session, ref, offset, limit, expected)) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                requireBoundHistoryEpoch(negotiation, result.value.historyEpoch, result.value.historyEpochMode)
                if (negotiation.requiresHistoryEpoch && result.value.ref.historyEpoch != negotiation.historyEpoch) {
                    throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
                }
                DshApiResult.Success(result.value, result.rawEnvelope)
            }
        }
    }

    private suspend fun requireHistoryBaselineBody(
        event: DshSessionSyncV3Event,
        negotiation: DshSessionSyncNegotiation,
    ) {
        val body = runCatching { JSONObject(event.bodyJson ?: "") }.getOrNull()
        val matches = body != null &&
            body.optString("historyEpoch") == negotiation.historyEpoch &&
            body.optString("historyEpochMode") == DSH_HISTORY_EPOCH_MODE &&
            body.opt("baselineRequired") == false
        if (!matches) {
            invalidateNegotiation()
            throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
        }
    }

    private fun requireLegacyHistoryBaseline(event: DshSessionSyncV3Event) {
        val body = runCatching { JSONObject(event.bodyJson ?: "") }.getOrNull()
        val valid = body != null &&
            (event.historyEpoch == null || event.historyEpoch == DSH_HISTORY_EPOCH_LEGACY) &&
            (event.historyEpochMode == null || event.historyEpochMode == DSH_HISTORY_EPOCH_MODE_LEGACY) &&
            (body.optString("historyEpoch").isEmpty() || body.optString("historyEpoch") == DSH_HISTORY_EPOCH_LEGACY) &&
            (body.optString("historyEpochMode").isEmpty() || body.optString("historyEpochMode") == DSH_HISTORY_EPOCH_MODE_LEGACY)
        if (!valid) throw MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable"))
    }

    private fun requireHost(session: DshSessionRef) {
        if (session.hostId != hostId) throw MobileSyncReadException(DshApiError.HostMismatch(hostId, session.hostId))
    }

    private fun requireSession(event: DshSessionSyncV3Event, session: DshSessionRef) {
        require(event.sessionId == session.sessionId && event.seq != null) { "invalid history event identity" }
    }

    private fun decodeControl(event: DshSessionSyncV3Event): DshMuxEvent? {
        if (!event.type.startsWith("control/")) return null
        if (event.type == "control/stream-error") {
            val body = runCatching { JSONObject(event.bodyJson ?: "{}") }.getOrNull()
            val sessionFailureBody = body?.takeIf {
                event.sessionId.isNotBlank() &&
                    it.optString("failureKind") == "session-follow" &&
                    it.optString("action") == "retry-session"
            }
            if (sessionFailureBody != null) {
                val payloadJson = sessionFailureBody.toString()
                return DshMuxEvent.SessionStreamFailure(
                    rpcId = "mobile-v3-stream",
                    sessionId = event.sessionId,
                    failureKind = "session-follow",
                    action = "retry-session",
                    source = sessionFailureBody.optString("source").takeIf { it.isNotBlank() },
                    payloadJson = payloadJson,
                    rawJson = payloadJson,
                )
            }
            // A global, malformed, or otherwise unclassified stream error must restart from
            // durable cursors. Only the explicit session-follow/retry-session pair is local.
            throw MobileSyncReadException(DshApiError.Protocol("stream-error"))
        }
        if (event.type == "control/stream-overflow") {
            // A bounded-buffer overflow must restart from durable cursors.
            throw MobileSyncReadException(DshApiError.Protocol("stream-overflow"))
        }
        val method = when (val kind = event.type.removePrefix("control/")) {
            "session-subscribed" -> "session/subscribed"
            "session-projection" -> "session/projection"
            else -> kind
        }
        val payload = JSONObject(event.bodyJson ?: "{}").put("sessionId", event.sessionId)
        val rpcId = when (method) {
            "approval/requested" -> payload.optString("requestRpcId")
            "question/requested" -> payload.optString("questionRpcId")
            else -> "mobile-v3-stream"
        }
        require(rpcId.isNotBlank()) { "missing interaction request identity" }
        val frame = JSONObject().put("type", "server-request").put("rpcId", rpcId)
            .put("method", method).put("payload", payload).toString()
        return DshMuxEventParser.parse(DshSseEvent(null, null, frame))
            ?: throw IllegalArgumentException("invalid mobile control event")
    }

    private suspend fun <T> guarded(block: suspend () -> DshApiResult<T>): DshApiResult<T> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: MobileSyncReadException) {
        DshApiResult.Failure(failure.apiError)
    } catch (_: Exception) {
        DshApiResult.Failure(DshApiError.Protocol("invalid mobile v3 response"))
    }
}

/** Carries classified transport failure without placing host content in exception text. */
class MobileSyncReadException(val apiError: DshApiError) : Exception("mobile sync read failed")
