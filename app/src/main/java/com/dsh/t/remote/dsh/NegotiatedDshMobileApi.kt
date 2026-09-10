/*
 * DSH T-remote: one per-Host capability decision for all mobile read paths.
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh

import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncMode
import com.dsh.t.remote.model.DshSessionSyncNegotiation
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncSnapshotItem
import com.dsh.t.remote.model.DshSessionSyncV3Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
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
                DshSessionSyncNegotiation(DshSessionSyncMode.V3, v3 = result.value)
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

    override suspend fun sessionSyncDescription(): DshApiResult<DshSessionSyncDescription> = guarded {
        when (val result = negotiation()) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                val v3 = result.value.v3
                if (v3 == null) {
                    delegate.sessionSyncDescription()
                } else {
                    DshApiResult.Success(
                        DshSessionSyncDescription(3, v3.capability, v3.maxEvents, v3.maxEvents, v3.maxHistoryPages),
                    )
                }
            }
        }
    }

    override suspend fun sessionSyncSnapshot(): DshApiResult<DshSessionSyncSnapshot> = guarded {
        if (!usesV3()) return@guarded delegate.sessionSyncSnapshot()
        when (val result = delegate.sessionSyncV3Snapshot()) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> DshApiResult.Success(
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
                ),
            )
        }
    }

    override suspend fun history(session: DshSessionRef, beforeSeq: Int?, maxMessages: Int?): DshApiResult<DshSessionHistory> = guarded {
        if (!usesV3()) return@guarded delegate.history(session, beforeSeq, maxMessages)
        requireHost(session)
        when (val result = delegate.sessionSyncV3History(session, beforeSeq?.toLong(), maxMessages?.coerceIn(1, 128))) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                require(result.value.sessionId == session.sessionId) { "history session mismatch" }
                val entries = result.value.events.map { event ->
                    requireSession(event, session)
                    normalize(event)
                }
                DshApiResult.Success(DshSessionHistory(entries, result.value.hasMore, result.value.projectionsJson))
            }
        }
    }

    override suspend fun historyDelta(session: DshSessionRef, afterSeq: Long, maxEvents: Int?): DshApiResult<DshSessionDelta> = guarded {
        if (!usesV3()) return@guarded delegate.historyDelta(session, afterSeq, maxEvents)
        requireHost(session)
        when (val result = delegate.sessionSyncV3Delta(session, afterSeq, maxEvents?.coerceIn(1, 128))) {
            is DshApiResult.Failure -> result

            is DshApiResult.Success -> {
                val delta = result.value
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

    override fun muxEvents(): Flow<DshMuxEvent> = flow {
        if (!usesV3()) {
            emitAll(delegate.muxEvents())
            return@flow
        }
        delegate.sessionSyncV3Events().collect { event ->
            if (!event.type.startsWith("control/")) {
                require(event.seq != null) { "missing durable event sequence" }
                val entry = normalize(event)
                emit(
                    DshMuxEvent.SessionEvent(
                        "mobile-v3-stream",
                        event.sessionId,
                        entry.eventJson,
                        entry.viewJson,
                        "{}",
                        "{}",
                    ),
                )
            } else {
                decodeControl(event)?.let { emit(it) }
            }
        }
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
