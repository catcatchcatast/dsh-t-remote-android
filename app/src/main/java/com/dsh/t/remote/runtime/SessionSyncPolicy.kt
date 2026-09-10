/*
 * DSH T-remote: deterministic session synchronization policy.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.runtime

import com.dsh.t.remote.data.DshHistoryPageHeader
import com.dsh.t.remote.data.DshSessionSyncState
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import org.json.JSONObject

internal fun DshSessionSyncState.isCaughtUp(): Boolean = baselineEstablished && lastAppliedSeq >= lastKnownServerSeq

internal fun DshSessionSyncState.nextHistoryBackfillCursor(): Int? = if (historyComplete) {
    null
} else {
    oldestCachedSeq?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
}

internal fun DshSessionDelta.requiresHistoryRecovery(): Boolean = scanLimitReached

/**
 * A cache can resume from its tail only after an authoritative history pagination pass marked it
 * complete. Sequence zero by itself is not proof: legacy writers could persist sequence zero next
 * to a sparse live suffix and permanently hide the middle of the conversation.
 */
internal fun DshSessionSyncState.isHistoryCacheTrusted(firstSeq: Long?, lastSeq: Long?): Boolean = historyComplete &&
    oldestCachedSeq == 0L &&
    firstSeq == 0L &&
    lastSeq == lastAppliedSeq &&
    lastAppliedSeq <= lastKnownServerSeq

internal fun DshHistoryEntry.serverSeq(): Long? = runCatching {
    JSONObject(eventJson).optLong("seq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
}.getOrNull()

internal fun isContiguous(entries: List<DshHistoryEntry>, afterSeq: Long): Boolean {
    var expected = afterSeq + 1L
    for (entry in entries) {
        if (entry.serverSeq() != expected) return false
        expected += 1L
    }
    return true
}

/**
 * Proves that a completed cache already uses the canonical fixed-segment layout. Only the bounded
 * latest page must be decrypted; sealed segment ranges are encoded in their client-owned keys.
 */
internal fun isCanonicalHistoryCacheLayout(
    state: DshSessionSyncState,
    headers: List<DshHistoryPageHeader>,
    latestEntries: List<DshHistoryEntry>,
    segmentSize: Int,
): Boolean {
    if (segmentSize <= 0 || !state.historyComplete || headers.isEmpty()) return false
    if (headers.any { it.hostId != state.hostId || it.sessionId != state.sessionId }) return false

    val latest = headers.singleOrNull { it.pageKey == "latest" } ?: return false
    if (latest.beforeSeq != null || latest.hasMore) return false
    val segmentHeaders = headers.filterNot { it.pageKey == "latest" }
    if (segmentHeaders.size + 1 != headers.size) return false

    if (latestEntries.isEmpty()) {
        return segmentHeaders.isEmpty() && state.lastAppliedSeq < 0L && state.oldestCachedSeq == null
    }
    if (latestEntries.size > segmentSize * 2) return false

    var expectedFirst = 0L
    val segments = segmentHeaders.map { header ->
        val match = SEGMENT_PAGE_KEY.matchEntire(header.pageKey) ?: return false
        val first = match.groupValues[1].toLongOrNull() ?: return false
        val last = match.groupValues[2].toLongOrNull() ?: return false
        if (!header.hasMore || header.beforeSeq != first || last < first || last - first + 1L != segmentSize.toLong()) {
            return false
        }
        Triple(first, last, header)
    }.sortedBy { it.first }
    for ((first, last) in segments) {
        if (first != expectedFirst) return false
        expectedFirst = last + 1L
    }

    if (!isContiguous(latestEntries, afterSeq = expectedFirst - 1L)) return false
    return state.isHistoryCacheTrusted(firstSeq = 0L, lastSeq = latestEntries.last().serverSeq())
}

internal data class CachedHistorySegment(
    val pageKey: String,
    val hasMore: Boolean,
)

/** Selects one sealed cache segment immediately before the currently visible history suffix. */
internal fun previousCachedHistorySegment(
    headers: List<DshHistoryPageHeader>,
    beforeSeq: Long,
): CachedHistorySegment? {
    data class Candidate(
        val pageKey: String,
        val firstSeq: Long?,
        val lastSeq: Long,
        val hasMore: Boolean,
        val canonical: Boolean,
    )

    val candidates = headers.mapNotNull { header ->
        if (header.pageKey == "latest") return@mapNotNull null
        val segment = SEGMENT_PAGE_KEY.matchEntire(header.pageKey)
        if (segment != null) {
            val first = segment.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val last = segment.groupValues[2].toLongOrNull() ?: return@mapNotNull null
            if (last < first || last >= beforeSeq) return@mapNotNull null
            return@mapNotNull Candidate(
                pageKey = header.pageKey,
                firstSeq = first,
                lastSeq = last,
                hasMore = header.hasMore,
                canonical = true,
            )
        }

        val cursor = LEGACY_BEFORE_PAGE_KEY.matchEntire(header.pageKey)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?: header.beforeSeq
            ?: return@mapNotNull null
        // A `before:<cursor>` page contains entries strictly older than its cursor. Treat the
        // cursor as an exclusive end so an old page can be selected next to a sealed segment.
        val last = cursor - 1L
        if (last >= beforeSeq) return@mapNotNull null
        Candidate(
            pageKey = header.pageKey,
            firstSeq = null,
            lastSeq = last,
            hasMore = header.hasMore,
            canonical = false,
        )
    }
    val selected = candidates.maxWithOrNull(
        compareBy<Candidate> { it.lastSeq }
            .thenBy { if (it.canonical) 1 else 0 },
    ) ?: return null
    return CachedHistorySegment(
        pageKey = selected.pageKey,
        // Canonical segment keys encode their lower boundary, so their page bit is not a reliable
        // continuation signal. Legacy cursor keys do not encode that boundary; retain their page
        // bit so an offline page can still expose the server's remaining older history.
        hasMore = (!selected.canonical && selected.hasMore) || candidates.any { candidate ->
            when {
                selected.firstSeq != null -> candidate.lastSeq < selected.firstSeq
                else -> candidate.lastSeq < selected.lastSeq
            }
        },
    )
}

internal fun shouldNotifyStage(state: DshSessionSyncState, seq: Long): Boolean = state.baselineEstablished && seq > state.baselineSeq && seq > state.lastNotifiedSeq

/** Only a known non-subagent runtime session may emit a terminal background notification. */
internal fun shouldNotifySessionStage(summary: DshSessionSummary?): Boolean {
    return summary != null && summary.origin != "subagent"
}

internal enum class SessionSyncBaselineFailure { MISSING, RETRY }

internal fun DshApiError.sessionSyncBaselineFailure(): SessionSyncBaselineFailure = if (this is DshApiError.Transport && statusCode == 404) {
    SessionSyncBaselineFailure.MISSING
} else {
    SessionSyncBaselineFailure.RETRY
}

/** Legacy visible-session sync is used only after the application coordinator cannot own it. */
internal fun SessionSyncPluginPhase?.usesLegacyVisibleSync(): Boolean = when (this) {
    SessionSyncPluginPhase.MISSING,
    SessionSyncPluginPhase.INCOMPATIBLE,
    SessionSyncPluginPhase.INSTALLING,
    SessionSyncPluginPhase.RESTART_REQUIRED,
    -> true

    else -> false
}

internal fun baselineRetryDelayMillis(attempt: Int): Long {
    val shift = (attempt - 1).coerceIn(0, 4)
    return (5_000L shl shift).coerceAtMost(60_000L)
}

private val SEGMENT_PAGE_KEY = Regex("segment:(\\d+):(\\d+)")
private val LEGACY_BEFORE_PAGE_KEY = Regex("(?:before:)?(-?\\d+)")

/** The visible conversation is a priority hint, never a filter for background tail sync. */
internal fun orderSessionsForTailSync(
    sessions: List<DshSessionSummary>,
    selected: DshSessionRef?,
): List<DshSessionSummary> = sessions.sortedWith(
    compareByDescending<DshSessionSummary> { it.ref == selected }
        .thenByDescending { it.running }
        .thenByDescending { it.updatedAt },
)

/**
 * A diagnostic child is a catalog entry, not an addressable subagent session. The v3 adapter
 * already resolves valid child rows through the parent's official subagent address, so the
 * background worker must not filter every [DshSessionSummary] whose origin is `subagent`.
 *
 * Android receives the safe HTTP operation and the protocol-owned RPC classification from the
 * negotiated API. Only the explicit `subagent/catalog-diagnostic` code proves that a child row is
 * a catalog diagnostic; an HTTP status alone remains retryable and is never quarantined.
 */
internal fun shouldQuarantineSubagentSyncFailure(
    origin: String?,
    parentSessionId: String?,
    statusCode: Int?,
    operation: String?,
    remoteCode: String? = null,
    remoteReason: String? = null,
): Boolean = origin == "subagent" &&
    !parentSessionId.isNullOrBlank() &&
    operation in CATALOG_DIAGNOSTIC_OPERATIONS &&
    statusCode == null &&
    remoteCode == "subagent/catalog-diagnostic"

/** Reads only the bounded, protocol-owned reason used by catalog-diagnostic failures. */
internal fun DshApiError.Rpc.catalogDiagnosticReason(): String? = runCatching {
    JSONObject(detailsJson).optString("reason").takeIf { it in CATALOG_DIAGNOSTIC_REASONS }
}.getOrNull()

/**
 * A partial v3 snapshot can establish Host readiness only when every unknown row is an explicitly
 * isolated child and the snapshot still covers all non-archived runtime rows. Unknown rows remain
 * without a content or notification baseline; this predicate only gates Host-level readiness.
 */
internal fun canEstablishHostWithIsolatedUnknowns(
    protocolVersion: Int,
    capability: String,
    snapshot: DshSessionSyncSnapshot,
    runtimeSessions: List<DshSessionSummary>,
    archivedSessionIds: Set<String>,
    generation: Long,
    isIsolated: (DshSessionRef, Long) -> Boolean,
): Boolean {
    if (
        protocolVersion != 3 || capability != "mobile-session-sync-v3" ||
        snapshot.protocolVersion != 3 || !snapshot.partial
    ) {
        return false
    }
    val runtimeRefs = runtimeSessions
        .filterNot { it.ref.sessionId in archivedSessionIds }
        .mapTo(linkedSetOf()) { it.ref }
    val snapshotRefs = snapshot.sessions.mapTo(linkedSetOf()) { it.ref }
    if (!snapshotRefs.containsAll(runtimeRefs)) return false
    val unknownRefs = snapshot.sessions.filterNot { it.authoritative }.mapTo(linkedSetOf()) { it.ref }
    return unknownRefs.isNotEmpty() && unknownRefs.all { it in runtimeRefs && isIsolated(it, generation) }
}

private val CATALOG_DIAGNOSTIC_OPERATIONS = setOf(
    "mobile.v3.history",
    "mobile.v3.delta",
    "mobile.v3.stream",
    "session.history",
    "session.delta",
)

private val CATALOG_DIAGNOSTIC_REASONS = setOf("corrupt", "unsupported", "unavailable")


/** Snapshot knowledge is independent of content delivery; an unknown tail is never an empty log. */
internal fun DshSessionSyncState.withSnapshotBaseline(
    generation: Long,
    snapshotId: String,
    lastSeq: Long,
    authoritative: Boolean,
    alreadyEstablishedThisRun: Boolean,
): DshSessionSyncState = copy(
    generation = generation,
    snapshotId = if (alreadyEstablishedThisRun) this.snapshotId else snapshotId,
    lastKnownServerSeq = if (authoritative) maxOf(lastKnownServerSeq, lastSeq) else lastKnownServerSeq,
    baselineSeq = if (alreadyEstablishedThisRun) {
        baselineSeq
    } else if (authoritative) {
        lastSeq
    } else {
        -1L
    },
    baselineEstablished = alreadyEstablishedThisRun || authoritative,
)

/** A later conversation event never proves that an older interaction is new. */
internal fun isInteractionOriginEligible(state: DshSessionSyncState, originSeq: Long?): Boolean = state.baselineEstablished && originSeq != null && originSeq > state.baselineSeq && originSeq <= state.lastAppliedSeq
