package com.dsh.t.remote.runtime

import com.dsh.t.remote.data.DshHistoryPageHeader
import com.dsh.t.remote.data.DshSessionSyncState
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncSnapshotItem
import com.dsh.t.remote.model.HostId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionSyncPolicyTest {
    @Test
    fun notificationStageRequiresTerminalTurnEndReason() {
        assertNull(notificationStageFor(DshHistoryEntry("""{"seq":1,"type":"assistant/message","data":{"content":"still working"}}""", null)))
        assertEquals(
            com.dsh.t.remote.notification.DshSessionStage.FINAL,
            notificationStageFor(DshHistoryEntry("""{"seq":2,"type":"turn/end","data":{"reason":{"kind":"completed"}}}""", null)),
        )
        assertEquals(
            com.dsh.t.remote.notification.DshSessionStage.FAILED,
            notificationStageFor(DshHistoryEntry("""{"seq":3,"type":"turn/end","data":{"reason":{"kind":"error"}}}""", null)),
        )
        assertNull(notificationStageFor(DshHistoryEntry("""{"seq":4,"type":"turn/end","data":{"reason":{"kind":"cancel"}}}""", null)))
    }

    @Test
    fun terminalNotificationRequiresKnownNonSubagentSession() {
        val host = HostId("host")
        fun summary(id: String, origin: String?, parentSessionId: String? = null) = DshSessionSummary(
            ref = DshSessionRef(host, id),
            updatedAt = 1L,
            running = false,
            blank = false,
            parentSessionId = parentSessionId,
            origin = origin,
            cwd = null,
            agentPreset = null,
            rawJson = "{}",
        )

        assertTrue(shouldNotifySessionStage(summary("main", origin = null)))
        assertFalse(shouldNotifySessionStage(summary("child", origin = "subagent", parentSessionId = "main")))
        assertTrue(shouldNotifySessionStage(summary("fork", origin = null, parentSessionId = "main")))
        assertFalse(shouldNotifySessionStage(null))
    }

    @Test
    fun pendingInteractionUsesItsOwnOriginNotTheLatestConversationEvent() {
        val state = DshSessionSyncState("h", "s", baselineEstablished = true, baselineSeq = 20, lastAppliedSeq = 40)
        assertFalse(isInteractionOriginEligible(state, null))
        assertFalse(isInteractionOriginEligible(state, 10))
        assertFalse(isInteractionOriginEligible(state, 41))
        assertTrue(isInteractionOriginEligible(state, 21))
    }

    @Test
    fun validSubagentRowsAreNotFilteredFromBackgroundSync() {
        val host = HostId("host")
        fun summary(id: String, origin: String?) = DshSessionSummary(
            ref = DshSessionRef(host, id),
            updatedAt = 1L,
            running = false,
            blank = false,
            parentSessionId = if (origin == "subagent") "parent" else null,
            origin = origin,
            cwd = null,
            agentPreset = null,
            rawJson = "{}",
        )

        val ordinary = summary("ordinary", null)
        val child = summary("child", "subagent")
        val unknownOrigin = summary("unknown-origin", "other")

        assertEquals(
            listOf(ordinary, child, unknownOrigin),
            orderSessionsForTailSync(listOf(ordinary, child, unknownOrigin), selected = null),
        )
    }

    @Test
    fun onlyExplicitCatalogDiagnosticRpcFailuresAreQuarantined() {
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = 400,
                operation = "mobile.v3.history",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = 400,
                operation = "mobile.v3.delta",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = 500,
                operation = "mobile.v3.history",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = null,
                parentSessionId = null,
                statusCode = 400,
                operation = "mobile.v3.history",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = 400,
                operation = "mobile.v3.details",
            ),
        )
    }

    @Test
    fun explicitCatalogDiagnosticCodeIsSufficientForRpcQuarantine() {
        assertTrue(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = "mobile.v3.history",
                remoteCode = "subagent/catalog-diagnostic",
                remoteReason = "corrupt",
            ),
        )
        assertTrue(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = "mobile.v3.history",
                remoteCode = "subagent/catalog-diagnostic",
                remoteReason = "other",
            ),
        )
        assertTrue(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = "mobile.v3.history",
                remoteCode = "subagent/catalog-diagnostic",
            ),
        )
        assertTrue(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = "mobile.v3.stream",
                remoteCode = "subagent/catalog-diagnostic",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = null,
                operation = "mobile.v3.stream",
                remoteCode = "catalog-corrupt",
            ),
        )
        assertFalse(
            shouldQuarantineSubagentSyncFailure(
                origin = "subagent",
                parentSessionId = "parent",
                statusCode = 400,
                operation = "mobile.v3.history",
                remoteCode = "subagent/catalog-diagnostic",
            ),
        )
        assertNull(
            DshApiError.Rpc(
                code = "subagent/catalog-diagnostic",
                message = "safe server message",
                detailsJson = "{}",
                responseJson = "{}",
            ).catalogDiagnosticReason(),
        )
        assertEquals(
            "unavailable",
            DshApiError.Rpc(
                code = "subagent/catalog-diagnostic",
                message = "safe server message",
                detailsJson = "{\"reason\":\"unavailable\",\"secret\":\"omit\"}",
                responseJson = "{\"secret\":\"omit\"}",
            ).catalogDiagnosticReason(),
        )
    }

    @Test
    fun partialV3SnapshotIsReadyOnlyWhenCoverageAndSameGenerationIsolationAreProven() {
        val host = HostId("host")
        fun summary(id: String) = DshSessionSummary(
            ref = DshSessionRef(host, id),
            updatedAt = 1L,
            running = false,
            blank = false,
            parentSessionId = if (id == "child") "parent" else null,
            origin = if (id == "child") "subagent" else null,
            cwd = null,
            agentPreset = null,
            rawJson = "{}",
        )
        val ordinary = summary("ordinary")
        val child = summary("child")
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 3,
            snapshotId = "partial",
            observedAt = 1L,
            sessions = listOf(
                DshSessionSyncSnapshotItem(ordinary.ref, lastSeq = 4L, authoritative = true),
                DshSessionSyncSnapshotItem(child.ref, lastSeq = -1L, authoritative = false),
            ),
            partial = true,
        )

        assertTrue(
            canEstablishHostWithIsolatedUnknowns(
                protocolVersion = 3,
                capability = "mobile-session-sync-v3",
                snapshot = snapshot,
                runtimeSessions = listOf(ordinary, child),
                archivedSessionIds = emptySet(),
                generation = 7L,
                isIsolated = { ref, generation -> ref == child.ref && generation == 7L },
            ),
        )
        assertFalse(
            canEstablishHostWithIsolatedUnknowns(
                protocolVersion = 3,
                capability = "mobile-session-sync-v3",
                snapshot = snapshot,
                runtimeSessions = listOf(ordinary, child),
                archivedSessionIds = emptySet(),
                generation = 8L,
                isIsolated = { ref, generation -> ref == child.ref && generation == 7L },
            ),
        )
        assertFalse(
            canEstablishHostWithIsolatedUnknowns(
                protocolVersion = 3,
                capability = "mobile-session-sync-v3",
                snapshot = snapshot,
                runtimeSessions = listOf(ordinary),
                archivedSessionIds = emptySet(),
                generation = 7L,
                isIsolated = { ref, _ -> ref == child.ref },
            ),
        )
    }

    @Test
    fun unknownSnapshotDoesNotArmHistoricalNotifications() {
        val state = DshSessionSyncState("h", "s", lastAppliedSeq = 40)
            .withSnapshotBaseline(1, "snapshot", -1, false, false)
        assertFalse(state.baselineEstablished)
        assertFalse(shouldNotifyStage(state, 41))
    }

    @Test
    fun retryingPartialSnapshotDoesNotMoveOtherSessionsNotificationBaseline() {
        val state = DshSessionSyncState("h", "s", baselineSeq = 12, baselineEstablished = true)
            .withSnapshotBaseline(1, "retry", 30, true, true)
        assertEquals(12L, state.baselineSeq)
        assertTrue(shouldNotifyStage(state, 20))
    }

    @Test
    fun confirmedEmptySnapshotAllowsTheFirstNewStage() {
        val state = DshSessionSyncState("h", "s")
            .withSnapshotBaseline(1, "snapshot", -1, true, false)
        assertTrue(state.baselineEstablished)
        assertTrue(shouldNotifyStage(state, 0))
    }

    @Test
    fun scanLimitRequiresCoreHistoryRecoveryInsteadOfFatalPaginationError() {
        val delta = DshSessionDelta(
            entries = emptyList(),
            acknowledgedSeq = 40,
            firstSeq = null,
            throughSeq = 40,
            lastSeq = 10_000,
            caughtUp = false,
            scanLimitReached = true,
            projectionsJson = null,
        )

        assertTrue(delta.requiresHistoryRecovery())
        assertFalse(delta.copy(scanLimitReached = false).requiresHistoryRecovery())
    }

    @Test
    fun contiguousSequenceRequiresEveryServerSequenceInOrder() {
        assertTrue(isContiguous(listOf(entry(6), entry(7), entry(8)), afterSeq = 5))
        assertFalse(isContiguous(listOf(entry(6), entry(8)), afterSeq = 5))
        assertFalse(isContiguous(listOf(entry(6), entry(6)), afterSeq = 5))
        assertFalse(isContiguous(listOf(DshHistoryEntry("{\"type\":\"status\"}", null)), afterSeq = 5))
    }

    @Test
    fun snapshotBaselineSilencesHistoryAndAllowsOnlyNewUnnotifiedStages() {
        val state = DshSessionSyncState(
            hostId = "host-a",
            sessionId = "same-session",
            baselineSeq = 12,
            baselineEstablished = true,
            lastNotifiedSeq = 14,
        )

        assertFalse(shouldNotifyStage(state, 12))
        assertFalse(shouldNotifyStage(state, 14))
        assertTrue(shouldNotifyStage(state, 15))
    }

    @Test
    fun caughtUpRequiresEstablishedBaselineAndAppliedWatermark() {
        assertFalse(DshSessionSyncState("h", "s", lastAppliedSeq = 4, lastKnownServerSeq = 4).isCaughtUp())
        assertTrue(
            DshSessionSyncState(
                "h",
                "s",
                lastAppliedSeq = 4,
                lastKnownServerSeq = 4,
                baselineEstablished = true,
            ).isCaughtUp(),
        )
    }

    @Test
    fun sparseLegacyCacheCannotResumeMerelyBecauseItContainsSequenceZero() {
        val legacy = DshSessionSyncState(
            hostId = "host-a",
            sessionId = "session-a",
            lastAppliedSeq = 5618,
            lastKnownServerSeq = 5618,
            oldestCachedSeq = 0,
            historyComplete = false,
            baselineEstablished = true,
        )

        assertFalse(legacy.isHistoryCacheTrusted(firstSeq = 0, lastSeq = 5618))
    }

    @Test
    fun authoritativeCompleteCacheCanResumeFromItsTail() {
        val verified = DshSessionSyncState(
            hostId = "host-a",
            sessionId = "session-a",
            lastAppliedSeq = 5618,
            lastKnownServerSeq = 5620,
            oldestCachedSeq = 0,
            historyComplete = true,
            baselineEstablished = true,
        )

        assertTrue(verified.isHistoryCacheTrusted(firstSeq = 0, lastSeq = 5618))
        assertFalse(verified.isHistoryCacheTrusted(firstSeq = 1, lastSeq = 5618))
        assertFalse(verified.isHistoryCacheTrusted(firstSeq = 0, lastSeq = 5617))
    }

    @Test
    fun backgroundHistoryBackfillUsesOldestCachedSequenceUntilComplete() {
        val partial = DshSessionSyncState("h", "s", oldestCachedSeq = 420, historyComplete = false)

        assertEquals(420, partial.nextHistoryBackfillCursor())
        assertNull(partial.copy(historyComplete = true).nextHistoryBackfillCursor())
        assertNull(partial.copy(oldestCachedSeq = null).nextHistoryBackfillCursor())
    }

    @Test
    fun largeDeltaIsSplitIntoFixedSegmentsAndABoundedLatestPage() {
        val entries = (1L..768L).map(::entry)

        val (sealed, latest) = splitHistoryEventSegments(entries, segmentSize = 128, latestWindow = 256)

        assertEquals(listOf(128, 128, 128, 128), sealed.map { it.size })
        assertEquals(256, latest.size)
        assertEquals(entries, sealed.flatten() + latest)
    }

    @Test
    fun canonicalHistoryLayoutCanBeAcceptedWithoutReadingSealedSegments() {
        val state = DshSessionSyncState(
            hostId = "host-a",
            sessionId = "session-a",
            lastAppliedSeq = 511,
            lastKnownServerSeq = 511,
            oldestCachedSeq = 0,
            historyComplete = true,
            baselineEstablished = true,
        )
        val headers = listOf(
            header("segment:0:127", beforeSeq = 0, hasMore = true),
            header("segment:128:255", beforeSeq = 128, hasMore = true),
            header("latest", beforeSeq = null, hasMore = false),
        )

        assertTrue(
            isCanonicalHistoryCacheLayout(
                state = state,
                headers = headers,
                latestEntries = (256L..511L).map(::entry),
                segmentSize = 128,
            ),
        )
    }

    @Test
    fun cachedHistoryPagingSelectsOnlyTheNearestOlderSealedSegment() {
        val headers = listOf(
            header("segment:0:127", beforeSeq = 0, hasMore = true),
            header("segment:128:255", beforeSeq = 128, hasMore = true),
            header("segment:256:383", beforeSeq = 256, hasMore = true),
            header("latest", beforeSeq = null, hasMore = false),
        )

        assertEquals(
            CachedHistorySegment("segment:256:383", hasMore = true),
            previousCachedHistorySegment(headers, beforeSeq = 500),
        )
        assertEquals(
            CachedHistorySegment("segment:0:127", hasMore = false),
            previousCachedHistorySegment(headers, beforeSeq = 128),
        )
        assertNull(previousCachedHistorySegment(headers, beforeSeq = 0))
    }

    @Test
    fun cachedHistoryPagingReadsLegacyBeforeAndNumericCursorsWithoutSkippingOlderPages() {
        val headers = listOf(
            header("before:100", beforeSeq = 100, hasMore = true),
            header("50", beforeSeq = 50, hasMore = false),
            header("latest", beforeSeq = null, hasMore = true),
        )

        assertEquals(
            CachedHistorySegment("before:100", hasMore = true),
            previousCachedHistorySegment(headers, beforeSeq = 100),
        )
        assertEquals(
            CachedHistorySegment("50", hasMore = false),
            previousCachedHistorySegment(headers, beforeSeq = 50),
        )
        assertEquals(
            CachedHistorySegment("before:100", hasMore = true),
            previousCachedHistorySegment(
                headers = listOf(header("before:100", beforeSeq = 100, hasMore = true)),
                beforeSeq = 100,
            ),
        )
    }

    @Test
    fun nonCanonicalHistoryLayoutStillRequiresFullCompaction() {
        val state = DshSessionSyncState(
            hostId = "host-a",
            sessionId = "session-a",
            lastAppliedSeq = 383,
            lastKnownServerSeq = 383,
            oldestCachedSeq = 0,
            historyComplete = true,
            baselineEstablished = true,
        )
        val latest = (256L..383L).map(::entry)

        assertFalse(
            isCanonicalHistoryCacheLayout(
                state,
                listOf(header("before:256", 256, true), header("latest", null, false)),
                latest,
                128,
            ),
        )
        assertFalse(
            isCanonicalHistoryCacheLayout(
                state,
                listOf(header("segment:0:127", 0, true), header("segment:192:255", 192, true), header("latest", null, false)),
                latest,
                128,
            ),
        )
        assertFalse(
            isCanonicalHistoryCacheLayout(
                state.copy(lastAppliedSeq = 384, lastKnownServerSeq = 384),
                listOf(header("segment:0:127", 0, true), header("segment:128:255", 128, true), header("latest", null, false)),
                latest,
                128,
            ),
        )
    }

    @Test
    fun selectedConversationOnlyChangesPriorityAndNeverFiltersTailSync() {
        val selected = summary("selected", updatedAt = 1, running = false)
        val running = summary("running", updatedAt = 2, running = true)
        val background = summary("background", updatedAt = 3, running = false)

        val ordered = orderSessionsForTailSync(
            sessions = listOf(background, running, selected),
            selected = selected.ref,
        )

        assertEquals(listOf("selected", "running", "background"), ordered.map { it.ref.sessionId })
    }

    @Test
    fun transientBaselineFailureRetriesWithoutWaitingForANewGeneration() {
        assertEquals(
            SessionSyncBaselineFailure.RETRY,
            DshApiError.Transport(message = "timeout").sessionSyncBaselineFailure(),
        )
        assertEquals(
            SessionSyncBaselineFailure.MISSING,
            DshApiError.Transport(statusCode = 404, message = "missing").sessionSyncBaselineFailure(),
        )
    }

    @Test
    fun repeatedBaselineTimeoutsUseBoundedExponentialBackoff() {
        assertEquals(5_000L, baselineRetryDelayMillis(1))
        assertEquals(10_000L, baselineRetryDelayMillis(2))
        assertEquals(20_000L, baselineRetryDelayMillis(3))
        assertEquals(40_000L, baselineRetryDelayMillis(4))
        assertEquals(60_000L, baselineRetryDelayMillis(5))
        assertEquals(60_000L, baselineRetryDelayMillis(20))
    }

    @Test
    fun viewModelLegacySyncRunsOnlyAfterCoordinatorConfirmsPluginIsUnavailable() {
        assertFalse((null as SessionSyncPluginPhase?).usesLegacyVisibleSync())
        assertFalse(SessionSyncPluginPhase.CHECKING.usesLegacyVisibleSync())
        assertFalse(SessionSyncPluginPhase.ERROR.usesLegacyVisibleSync())
        assertFalse(SessionSyncPluginPhase.AVAILABLE.usesLegacyVisibleSync())
        assertTrue(SessionSyncPluginPhase.MISSING.usesLegacyVisibleSync())
        assertTrue(SessionSyncPluginPhase.INCOMPATIBLE.usesLegacyVisibleSync())
    }

    private fun summary(id: String, updatedAt: Long, running: Boolean) = DshSessionSummary(
        ref = DshSessionRef(HostId("host-a"), id),
        updatedAt = updatedAt,
        running = running,
        blank = false,
        parentSessionId = null,
        origin = null,
        cwd = null,
        agentPreset = null,
        rawJson = "{}",
    )

    private fun entry(seq: Long) = DshHistoryEntry("{\"seq\":$seq,\"type\":\"assistant/chunk\"}", null)

    private fun header(pageKey: String, beforeSeq: Long?, hasMore: Boolean) = DshHistoryPageHeader(
        hostId = "host-a",
        sessionId = "session-a",
        pageKey = pageKey,
        beforeSeq = beforeSeq,
        hasMore = hasMore,
        fetchedAt = 1,
    )
}
