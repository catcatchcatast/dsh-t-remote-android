/*
 * DSH T-remote: coordinator behavior regression coverage.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.runtime

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.AesGcmSensitiveBlobCodec
import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.data.DshHistoryEpochBaseline
import com.dsh.t.remote.data.DshHistoryEpochPreparation
import com.dsh.t.remote.data.DshHistoryPage
import com.dsh.t.remote.data.DshSensitiveBlobCodec
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.data.DshSessionSyncState
import com.dsh.t.remote.data.HISTORY_CACHE_LATEST_EVENT_LIMIT
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncSnapshotItem
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.notification.DshNotificationCenter
import com.dsh.t.remote.notification.DshSessionStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionSyncCoordinatorTest {
    private lateinit var database: ConnectBotDatabase
    private lateinit var blobRoot: File
    private lateinit var cache: DshSessionCacheRepository
    private lateinit var blobKey: SecretKeySpec

    @Test
    fun reconnectingHostKeepsRuntimeBackoffInsteadOfStartingAnotherConnection() {
        assertThat(shouldConnectForHostPhase(HostConnectionPhase.RECONNECTING)).isFalse()
        assertThat(shouldConnectForHostPhase(HostConnectionPhase.CONNECTING)).isFalse()
        assertThat(shouldConnectForHostPhase(HostConnectionPhase.ONLINE)).isFalse()
        assertThat(shouldConnectForHostPhase(HostConnectionPhase.ERROR)).isTrue()
        assertThat(shouldConnectForHostPhase(null)).isTrue()
    }

    @Test
    fun workerWakeupGate_activeTailRequestSchedulesExactlyOneFollowUp() {
        val gate = HostWorkerWakeupGate()
        val worker = Any()

        assertThat(gate.register(worker)).isTrue()
        assertThat(gate.register(Any())).isFalse()
        gate.request()
        assertThat(gate.workerFinished(worker, cancelled = false)).isTrue()
        assertThat(gate.workerFinished(worker, cancelled = false)).isFalse()
    }

    @Test
    fun workerWakeupGate_coroutineInterleaveRunsSecondRound() = runTest {
        val gate = HostWorkerWakeupGate()
        val firstWorker = Any()
        val secondWorker = Any()
        val registered = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val secondRoundStarted = CompletableDeferred<Unit>()

        val worker = launch {
            assertThat(gate.register(firstWorker)).isTrue()
            registered.complete(Unit)
            allowFinish.await()
            if (gate.workerFinished(firstWorker, cancelled = false)) {
                assertThat(gate.register(secondWorker)).isTrue()
                secondRoundStarted.complete(Unit)
                assertThat(gate.workerFinished(secondWorker, cancelled = false)).isFalse()
            }
        }

        registered.await()
        gate.request()
        allowFinish.complete(Unit)
        secondRoundStarted.await()
        worker.join()
    }

    @Test
    fun workerWakeupGate_withoutRequestDoesNotLoop() {
        val gate = HostWorkerWakeupGate()
        val worker = Any()

        assertThat(gate.register(worker)).isTrue()
        assertThat(gate.workerFinished(worker, cancelled = false)).isFalse()
        assertThat(gate.workerFinished(worker, cancelled = false)).isFalse()
    }

    @Test
    fun workerWakeupGate_hostsRemainIndependent() {
        val first = HostWorkerWakeupGate()
        val second = HostWorkerWakeupGate()
        val firstWorker = Any()
        val secondWorker = Any()

        assertThat(first.register(firstWorker)).isTrue()
        assertThat(second.register(secondWorker)).isTrue()
        first.request()

        assertThat(first.workerFinished(firstWorker, cancelled = false)).isTrue()
        assertThat(second.workerFinished(secondWorker, cancelled = false)).isFalse()
    }

    @Test
    fun workerWakeupGate_staleWorkerCannotConsumeReplacementWakeup() {
        val gate = HostWorkerWakeupGate()
        val oldWorker = Any()
        val newWorker = Any()

        assertThat(gate.register(oldWorker)).isTrue()
        assertThat(gate.workerFinished(oldWorker, cancelled = false)).isFalse()
        assertThat(gate.register(newWorker)).isTrue()
        gate.request()

        assertThat(gate.workerFinished(oldWorker, cancelled = false)).isFalse()
        assertThat(gate.workerFinished(newWorker, cancelled = false)).isTrue()
    }

    @Test
    fun workerWakeupGate_cancelAndHostRemovalDoNotReviveWorker() {
        val cancelled = HostWorkerWakeupGate()
        val cancelledWorker = Any()
        assertThat(cancelled.register(cancelledWorker)).isTrue()
        cancelled.request()
        assertThat(cancelled.workerFinished(cancelledWorker, cancelled = true)).isFalse()

        val removed = HostWorkerWakeupGate()
        val removedWorker = Any()
        assertThat(removed.register(removedWorker)).isTrue()
        removed.request()
        removed.clear()
        assertThat(removed.workerFinished(removedWorker, cancelled = false)).isFalse()
    }

    @Test
    fun baselineRetryYield_onlyWhenGenerationIsPendingAndRetryHasMatured() {
        assertThat(baselineRetryShouldYield(hostGeneration = null, generation = 2L, retryJobActive = false)).isTrue
        assertThat(baselineRetryShouldYield(hostGeneration = 1L, generation = 2L, retryJobActive = false)).isTrue
        assertThat(baselineRetryShouldYield(hostGeneration = 1L, generation = 2L, retryJobActive = true)).isFalse
        assertThat(baselineRetryShouldYield(hostGeneration = 2L, generation = 2L, retryJobActive = false)).isFalse
    }

    @Test
    fun baselineRetry_preemptsAnUnfinishedHostRound() = runTest {
        val fixture = Fixture(sessionIds = (0 until 139).map { "session-$it" })
        val unknown = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "unknown",
            observedAt = 1L,
            sessions = fixture.refs.map { DshSessionSyncSnapshotItem(it, lastSeq = 1L, authoritative = false) },
        )
        val authoritative = unknown.copy(
            snapshotId = "authoritative",
            sessions = unknown.sessions.map { it.copy(authoritative = true) },
        )
        Mockito.`when`(fixture.runtimes.sessionSyncDescription(fixture.hostId)).thenReturn(
            DshApiResult.Success(DshSessionSyncDescription(2, "mobile-session-sync-v2", 64, 4, 4)),
        )
        val snapshotCalls = AtomicInteger()
        val deltaCallsAtSecondSnapshot = AtomicInteger(-1)
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            if (snapshotCalls.incrementAndGet() == 2) {
                deltaCallsAtSecondSnapshot.set(
                    Mockito.mockingDetails(fixture.runtimes).invocations.count { it.method.name == "historyDelta" },
                )
                DshApiResult.Success(authoritative)
            } else {
                DshApiResult.Success(unknown)
            }
        }
        var retryAdvanced = false
        fixture.refs.forEach { ref ->
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = false,
                    entriesJson = entriesJson(listOf(syncEvent(0L))),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = 0L,
                    lastKnownServerSeq = 1L,
                    oldestCachedSeq = 0L,
                    historyComplete = true,
                    generation = fixture.generation,
                ),
            )
            Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenAnswer {
                if (!retryAdvanced) {
                    retryAdvanced = true
                    // Let the retry timer fire while the first network result is still in flight.
                    testScheduler.advanceTimeBy(5_000L)
                    testScheduler.runCurrent()
                }
                DshApiResult.Success(
                    DshSessionDelta(
                        entries = listOf(syncEvent(1L)),
                        acknowledgedSeq = 0L,
                        firstSeq = 1L,
                        throughSeq = 1L,
                        lastSeq = 1L,
                        caughtUp = true,
                        projectionsJson = null,
                    ),
                )
            }
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(deltaCallsAtSecondSnapshot.get()).isGreaterThanOrEqualTo(0).isLessThan(139)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun baselineRetry_preemptsContinuousDeltaPagesAfterACommittedPage() = runTest {
        val fixture = Fixture(sessionIds = listOf("long"))
        val ref = fixture.refs.single()
        val unknown = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "unknown",
            observedAt = 1L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 20L, authoritative = false)),
        )
        val authoritative = unknown.copy(
            snapshotId = "authoritative",
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 20L, authoritative = true)),
        )
        Mockito.`when`(fixture.runtimes.sessionSyncDescription(fixture.hostId)).thenReturn(
            DshApiResult.Success(DshSessionSyncDescription(2, "mobile-session-sync-v2", 64, 4, 4)),
        )
        val snapshotCalls = AtomicInteger()
        val deltaCallsAtSecondSnapshot = AtomicInteger(-1)
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            if (snapshotCalls.incrementAndGet() == 2) {
                deltaCallsAtSecondSnapshot.set(
                    Mockito.mockingDetails(fixture.runtimes).invocations.count { it.method.name == "historyDelta" },
                )
                DshApiResult.Success(authoritative)
            } else {
                DshApiResult.Success(unknown)
            }
        }
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 20L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
            ),
        )
        var retryAdvanced = false
        (1L..20L).forEach { seq ->
            val answer = DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(syncEvent(seq)),
                    acknowledgedSeq = seq - 1L,
                    firstSeq = seq,
                    throughSeq = 20L,
                    lastSeq = 20L,
                    caughtUp = seq == 20L,
                    projectionsJson = null,
                ),
            )
            if (seq == 1L) {
                Mockito.`when`(fixture.runtimes.historyDelta(ref, seq - 1L)).thenAnswer {
                    if (!retryAdvanced) {
                        retryAdvanced = true
                        // Let the retry timer fire while the first network result is still in flight.
                        testScheduler.advanceTimeBy(5_000L)
                        testScheduler.runCurrent()
                    }
                    answer
                }
            } else {
                Mockito.`when`(fixture.runtimes.historyDelta(ref, seq - 1L)).thenReturn(answer)
            }
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(deltaCallsAtSecondSnapshot.get()).isEqualTo(1)
        } finally {
            coordinator.close()
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        blobRoot = File(context.cacheDir, "dsh-session-coordinator-test").also {
            it.deleteRecursively()
            it.mkdirs()
        }
        database = Room.inMemoryDatabaseBuilder(context, ConnectBotDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        blobKey = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        cache = DshSessionCacheRepository(
            database = database,
            blobStore = DshEncryptedBlobStore(blobRoot, AesGcmSensitiveBlobCodec(blobKey)),
        )
    }

    @After
    fun tearDown() {
        database.close()
        blobRoot.deleteRecursively()
    }

    @Test
    fun snapshotFailure_doesNotBlockKnownSessionLivePersistence() = runTest {
        val fixture = Fixture(sessionIds = listOf("known"))
        fixture.stubBaseline(
            snapshot = DshApiResult.Failure(DshApiError.Transport(statusCode = 500, message = "snapshot failed")),
        )
        fixture.stubHistory(fixture.refs.single(), unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.events.emit(NativeSessionEvent(fixture.refs.single(), fixture.generation, failureEvent(0L)))
            runCurrent()

            assertThat(latestSequences(fixture.refs.single())).containsExactly(0L)
            val state = cache.getSyncState(fixture.hostId.value, fixture.refs.single().sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(0L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun snapshotTimeout_reconnectsOnlyAfterUnhealthyCurrentTransportProbe() = runTest {
        val fixture = Fixture(sessionIds = emptyList())
        fixture.stubBaseline(snapshot = DshApiResult.Failure(DshApiError.Transport(message = "timeout", cause = InterruptedIOException())))
        Mockito.`when`(fixture.runtimes.probeCurrentHostHealth(fixture.hostId, fixture.generation))
            .thenReturn(HostHealthProbeResult.Unhealthy(fixture.generation, "transport"))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            Mockito.verify(fixture.runtimes).probeCurrentHostHealth(fixture.hostId, fixture.generation)
            Mockito.verify(fixture.runtimes).requestReconnect(fixture.hostId, fixture.generation, "snapshot_transport_unhealthy", false)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun snapshotTimeout_healthyOrSupersededOrRpcProbeDoesNotReconnect() = runTest {
        for (health in listOf(
            HostHealthProbeResult.Healthy(1L),
            HostHealthProbeResult.NotCurrent,
            HostHealthProbeResult.Unhealthy(1L, "rpc"),
            HostHealthProbeResult.Unhealthy(1L, "http_401"),
            HostHealthProbeResult.Unhealthy(2L, "transport"),
        )) {
            val fixture = Fixture(sessionIds = emptyList())
            fixture.stubBaseline(snapshot = DshApiResult.Failure(DshApiError.Transport(message = "timeout", cause = InterruptedIOException())))
            Mockito.`when`(fixture.runtimes.probeCurrentHostHealth(fixture.hostId, fixture.generation)).thenReturn(health)
            val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
            try {
                coordinator.start()
                runCurrent()
                Mockito.verify(fixture.runtimes).probeCurrentHostHealth(fixture.hostId, fixture.generation)
                Mockito.verify(fixture.runtimes, Mockito.never()).requestReconnect(fixture.hostId, fixture.generation, "snapshot_transport_unhealthy", false)
            } finally {
                coordinator.close()
            }
        }
    }

    @Test
    fun snapshotHttpError_doesNotProbeOrReconnectHost() = runTest {
        val fixture = Fixture(sessionIds = emptyList())
        fixture.stubBaseline(snapshot = DshApiResult.Failure(DshApiError.Transport(statusCode = 500, message = "server error")))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            Mockito.verify(fixture.runtimes, Mockito.never()).probeCurrentHostHealth(fixture.hostId, fixture.generation)
            Mockito.verify(fixture.runtimes, Mockito.never()).requestReconnect(fixture.hostId, fixture.generation, "snapshot_transport_unhealthy", false)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun legacyLatestBeyondLiveMergeLimit_keepsTheDurableCursorAndBody() = runTest {
        val fixture = Fixture(sessionIds = listOf("legacy-large"))
        val ref = fixture.refs.single()
        val legacy = (0L..HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong()).map(::syncEvent)
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = true,
                entriesJson = entriesJson(legacy),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong(),
                lastKnownServerSeq = HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong(),
                oldestCachedSeq = 0L,
                historyComplete = false,
                generation = fixture.generation,
            ),
        )
        fixture.stubBaseline(
            snapshot = DshApiResult.Failure(DshApiError.Transport(statusCode = 500, message = "snapshot failed")),
        )
        fixture.stubHistory(ref, unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.events.emit(
                NativeSessionEvent(
                    ref = ref,
                    generation = fixture.generation,
                    entry = syncEvent(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1L),
                ),
            )
            runCurrent()

            val state = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(state.lastAppliedSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())
            assertThat(state.lastKnownServerSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())
            // Preparation can safely seal 0..127 into a canonical segment while the deferred
            // live suffix remains uncommitted. Verify the complete owner, not just latest.
            assertThat(cachedHistorySequences(ref))
                .containsExactlyElementsOf(0L..HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun preparedLegacyLatestWakesPendingLiveRetryWithoutANewEvent() = runTest {
        val fixture = Fixture(sessionIds = listOf("legacy-retry"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "legacy-retry-bootstrap",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
                ),
            ),
        )
        fixture.stubHistory(ref, history(syncEvent(0L)))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            // Finish the startup pass before creating the legacy owner so this test controls the
            // one later preparation that must wake the pending suffix itself.
            runCurrent()
            coordinator.prepareHistoryPreviewsForDiagnostics().join()
            runCurrent()
            assertThat(requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId)).lastAppliedSeq).isEqualTo(0L)
            // The bootstrap page only proves that the ordinary worker is usable. From this point
            // on, no remote response can supply sequence 257; the one live event must be retried.
            fixture.stubHistory(ref, unavailable())
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = true,
                    entriesJson = entriesJson((0L..HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong()).map(::syncEvent)),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong(),
                    lastKnownServerSeq = HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong(),
                    oldestCachedSeq = 0L,
                    historyComplete = true,
                    generation = fixture.generation,
                ),
            )

            fixture.events.emit(
                NativeSessionEvent(
                    ref = ref,
                    generation = fixture.generation,
                    entry = syncEvent(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1L),
                ),
            )
            runCurrent()
            // system/sync is deliberately batched. Advance only its local 16 ms lane delay so the
            // single emitted event reaches saveLatest and is retained pending after false.
            testScheduler.advanceTimeBy(16L)
            runCurrent()

            val deferred = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(deferred.lastAppliedSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())
            assertThat(deferred.lastKnownServerSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())
            assertThat(cachedHistorySequences(ref))
                .containsExactlyElementsOf(0L..HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong())

            coordinator.prepareHistoryPreviewsForDiagnostics().join()
            runCurrent()
            runCurrent()

            val retried = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(retried.lastAppliedSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1L)
            assertThat(retried.lastKnownServerSeq).isEqualTo(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1L)
            assertThat(cachedHistorySequences(ref))
                .containsExactlyElementsOf(0L..(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1L))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun catalogDiagnosticChildFailure_isolatedWhileOrdinarySessionContinues() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("ordinary", "child"),
            subagentSessionIds = setOf("child"),
        )
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "catalog-diagnostic",
            observedAt = 1L,
            sessions = fixture.refs.map { DshSessionSyncSnapshotItem(it, lastSeq = 0L, authoritative = true) },
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(snapshot))
        fixture.stubHistory(fixture.refs.first(), history(syncEvent(0L)))
        fixture.stubHistory(
            fixture.refs.last(),
            DshApiResult.Failure(
                DshApiError.Rpc(
                    code = "subagent/catalog-diagnostic",
                    message = "legacy catalog diagnostic",
                    detailsJson = "{}",
                    responseJson = "{}",
                    operation = "mobile.v3.history",
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            assertThat(latestSequences(fixture.refs.first())).containsExactly(0L)
            assertThat(latestSequences(fixture.refs.last())).isEmpty()
            val failures = Mockito.mockingDetails(fixture.diagnosticLog).invocations
                .filter { invocation ->
                    invocation.method.name == "record" && invocation.arguments.getOrNull(1) == "sync_content"
                }
            assertThat(failures).hasSize(1)
            assertThat(failures.single().arguments[3]).isEqualTo("1")
            assertThat(failures.single().arguments[4]).isEqualTo("child")
            Mockito.verify(fixture.runtimes, Mockito.never()).refreshAndAwait(fixture.hostId)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun sessionStreamFailure_catalogChildQuarantinesOnlyThatGenerationAndOrdinaryLiveEventsContinue() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("ordinary", "child"),
            subagentSessionIds = setOf("child"),
        )
        val ordinary = fixture.refs.first()
        val child = fixture.refs.last()
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "stream-failure",
            observedAt = 1L,
            sessions = fixture.refs.map { DshSessionSyncSnapshotItem(it, lastSeq = 0L, authoritative = true) },
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(snapshot))
        fixture.stubHistory(ordinary, history(syncEvent(0L)))
        fixture.stubHistory(child, history(syncEvent(0L)))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.streamFailures.emit(
                NativeSessionStreamFailure(
                    ref = child,
                    generation = fixture.generation,
                    failureKind = "session-follow",
                    action = "retry-session",
                    source = "subagent/catalog-diagnostic",
                ),
            )
            runCurrent()

            assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "unavailableSessionGenerations"))
                .containsEntry(child, fixture.generation)
            assertThat(readCoordinatorMap<DshSessionRef, Any>(coordinator, "sessionRetryJobs"))
                .doesNotContainKey(child)
            Mockito.verify(fixture.runtimes, Mockito.never()).requestReconnect(
                fixture.hostId,
                fixture.generation,
                "session_stream_failure",
                true,
            )

            fixture.events.emit(
                NativeSessionEvent(
                    ref = ordinary,
                    generation = fixture.generation,
                    entry = syncEvent(1L),
                ),
            )
            runCurrent()
            testScheduler.advanceTimeBy(16L)
            runCurrent()
            assertThat(latestSequences(ordinary)).containsExactly(0L, 1L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun ordinarySessionStreamFailure_forcesOneDeltaAfterCursorWasAlreadyCaughtUp() = runTest {
        val fixture = Fixture(sessionIds = listOf("ordinary"))
        val ref = fixture.refs.single()
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "stream-retry",
            observedAt = 1L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(snapshot))
        fixture.stubHistory(ref, history(syncEvent(0L)))
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 0L,
                    firstSeq = 0L,
                    throughSeq = 0L,
                    lastSeq = 0L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            Mockito.clearInvocations(fixture.runtimes)

            fixture.streamFailures.emit(
                NativeSessionStreamFailure(
                    ref = ref,
                    generation = fixture.generation,
                    failureKind = "session-follow",
                    action = "retry-session",
                    source = "temporary-follow-failure",
                ),
            )
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()

            Mockito.verify(fixture.runtimes).historyDelta(ref, 0L)
            Mockito.verify(fixture.runtimes, Mockito.never()).requestReconnect(
                fixture.hostId,
                fixture.generation,
                "session_stream_failure",
                true,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun sessionStreamFailure_unknownRefOrOldGenerationCannotAffectCurrentSession() = runTest {
        val fixture = Fixture(sessionIds = listOf("ordinary"))
        val ref = fixture.refs.single()
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "stream-identity",
            observedAt = 1L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(snapshot))
        fixture.stubHistory(ref, history(syncEvent(0L)))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            fixture.streamFailures.emit(
                NativeSessionStreamFailure(
                    ref = DshSessionRef(fixture.hostId, "forged"),
                    generation = fixture.generation,
                    failureKind = "session-follow",
                    action = "retry-session",
                    source = "subagent/catalog-diagnostic",
                ),
            )
            fixture.streamFailures.emit(
                NativeSessionStreamFailure(
                    ref = ref,
                    generation = fixture.generation - 1L,
                    failureKind = "session-follow",
                    action = "retry-session",
                    source = "subagent/catalog-diagnostic",
                ),
            )
            runCurrent()

            assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "unavailableSessionGenerations"))
                .doesNotContainKey(ref)
            assertThat(readCoordinatorMap<DshSessionRef, Any>(coordinator, "sessionRetryJobs"))
                .doesNotContainKey(ref)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun newGenerationStreamFailure_survivesDelayedSnapshotGenerationCleanup() = runTest {
        val fixture = Fixture(sessionIds = listOf("ordinary", "child"), subagentSessionIds = setOf("child"))
        val ordinary = fixture.refs.first()
        val child = fixture.refs.last()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    "generation-race",
                    1L,
                    fixture.refs.map { DshSessionSyncSnapshotItem(it, 0L, true) },
                ),
            ),
        )
        fixture.stubHistory(ordinary, history(syncEvent(0L)))
        fixture.stubHistory(child, history(syncEvent(0L)))
        Mockito.`when`(fixture.runtimes.historyDelta(ordinary, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 0L,
                    firstSeq = 0L,
                    throughSeq = 0L,
                    lastSeq = 0L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val dispatch = SessionSyncCoordinator::class.java.getDeclaredMethod(
            "dispatchSessionStreamFailure",
            NativeSessionStreamFailure::class.java,
        ).apply { isAccessible = true }
        try {
            coordinator.start()
            runCurrent()
            val owner = coordinatorMutex(coordinator, ordinary)
            owner.lock()
            try {
                fixture.reconnect(2L)
                // Deliver the new mux frame before the queued snapshot collector runs.
                dispatch.invoke(
                    coordinator,
                    NativeSessionStreamFailure(
                        child,
                        2L,
                        "session-follow",
                        "retry-session",
                        "subagent/catalog-diagnostic",
                    ),
                )
                dispatch.invoke(
                    coordinator,
                    NativeSessionStreamFailure(
                        ordinary,
                        2L,
                        "session-follow",
                        "retry-session",
                        "temporary-follow-failure",
                    ),
                )
                runCurrent()
                assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "unavailableSessionGenerations"))
                    .containsEntry(child, 2L)
                assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "forcedSessionSyncGenerations"))
                    .containsEntry(ordinary, 2L)
                assertThat(readCoordinatorMap<DshSessionRef, Any>(coordinator, "sessionRetryJobs"))
                    .containsKey(ordinary)
            } finally {
                owner.unlock()
            }
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            Mockito.verify(fixture.runtimes).historyDelta(ordinary, 0L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun partialV3CatalogDiagnosticUnknownChild_doesNotKeepHostCheckingOrAdvanceChildBaseline() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("ordinary", "child"),
            subagentSessionIds = setOf("child"),
        )
        val ordinary = fixture.refs.first()
        val child = fixture.refs.last()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "partial-catalog-diagnostic",
                    observedAt = 1L,
                    sessions = listOf(
                        DshSessionSyncSnapshotItem(ordinary, lastSeq = 0L, authoritative = true),
                        DshSessionSyncSnapshotItem(child, lastSeq = -1L, authoritative = false),
                    ),
                    partial = true,
                ),
            ),
        )
        fixture.stubHistory(ordinary, history(syncEvent(0L)))
        fixture.stubHistory(
            child,
            DshApiResult.Failure(
                DshApiError.Rpc(
                    code = "subagent/catalog-diagnostic",
                    message = "safe diagnostic failure",
                    detailsJson = "{\"reason\":\"corrupt\"}",
                    responseJson = "{\"redacted\":true}",
                    operation = "mobile.v3.history",
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            runCurrent()

            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
            assertThat(cache.getSyncState(ordinary.hostId.value, ordinary.sessionId)?.baselineEstablished).isTrue
            assertThat(cache.getSyncState(child.hostId.value, child.sessionId)?.baselineEstablished).isFalse

            fixture.events.emit(NativeSessionEvent(ordinary, fixture.generation, completedEvent(1L, turn = 1L)))
            advanceUntilIdle()
            assertThat(stageNotifications(fixture, ordinary, DshSessionStage.FINAL)).hasSize(1)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun partialV3UnknownHealthyChild_doesNotStartHistory() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("child"),
            subagentSessionIds = setOf("child"),
        )
        val child = fixture.refs.single()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "partial-healthy-child",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(child, lastSeq = -1L, authoritative = false)),
                    partial = true,
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.history(child, null)).thenReturn(unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
            assertThat(cache.getSyncState(child.hostId.value, child.sessionId)?.baselineEstablished).isFalse
            Mockito.verify(fixture.runtimes, Mockito.never()).history(child, null)

            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            Mockito.verify(fixture.runtimes, Mockito.never()).history(child, null)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun partialV3SnapshotMissingRuntimeSession_remainsPending() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("ordinary", "child"),
            subagentSessionIds = setOf("child"),
        )
        val ordinary = fixture.refs.first()
        val child = fixture.refs.last()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "partial-incomplete",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ordinary, lastSeq = 0L, authoritative = true)),
                    partial = true,
                ),
            ),
        )
        fixture.stubHistory(ordinary, history(syncEvent(0L)))
        fixture.stubHistory(child, history(syncEvent(0L)))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.CHECKING)

            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.CHECKING)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun reconnectKeepsColdUnknownChildDeferredWithoutHistory() = runTest {
        val fixture = Fixture(
            sessionIds = listOf("ordinary", "child"),
            subagentSessionIds = setOf("child"),
        )
        val ordinary = fixture.refs.first()
        val child = fixture.refs.last()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "partial-reconnect",
                    observedAt = 1L,
                    sessions = listOf(
                        DshSessionSyncSnapshotItem(ordinary, lastSeq = 0L, authoritative = true),
                        DshSessionSyncSnapshotItem(child, lastSeq = -1L, authoritative = false),
                    ),
                    partial = true,
                ),
            ),
        )
        fixture.stubHistory(ordinary, history(syncEvent(0L)))
        Mockito.`when`(fixture.runtimes.history(child, null)).thenReturn(unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)

            fixture.reconnect(2L)
            runCurrent()
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
            Mockito.verify(fixture.runtimes, Mockito.never()).history(child, null)

            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
            Mockito.verify(fixture.runtimes, Mockito.never()).history(child, null)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun v3ColdUnknownWithoutCache_doesNotStartHistory() = runTest {
        val fixture = Fixture(sessionIds = listOf("cold"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "cold-unknown",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = -1L, authoritative = false)),
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenReturn(unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()

            Mockito.verify(fixture.runtimes, Mockito.never()).history(ref, null)
            val state = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(state.lastAppliedSeq).isEqualTo(-1L)
            assertThat(state.lastKnownServerSeq).isEqualTo(-1L)
            assertThat(state.baselineEstablished).isFalse
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun v3UnknownCachedCaughtUpSessions_completeBothHostBaselinesWithoutHistory() = runTest {
        val fixture = Fixture(
            sessionIds = emptyList(),
            hostSessionIds = mapOf(
                "1" to listOf("cached-90"),
                "2" to listOf("cached-199"),
            ),
        )
        val lastSeqBySession = mapOf("cached-90" to 90L, "cached-199" to 199L)
        fixture.hostIds.forEach { hostId ->
            val ref = fixture.refs.single { it.hostId == hostId }
            val lastSeq = lastSeqBySession.getValue(ref.sessionId)
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = false,
                    entriesJson = entriesJson(listOf(syncEvent(lastSeq))),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = lastSeq,
                    lastKnownServerSeq = lastSeq,
                    oldestCachedSeq = lastSeq,
                    historyComplete = true,
                    generation = fixture.generation,
                    baselineEstablished = false,
                ),
            )
            fixture.stubBaselineFor(
                hostId = hostId,
                description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
                snapshot = DshApiResult.Success(
                    DshSessionSyncSnapshot(
                        protocolVersion = 3,
                        snapshotId = "cached-unknown-${hostId.value}",
                        observedAt = 1L,
                        sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = -1L, authoritative = false)),
                        partial = true,
                    ),
                ),
            )
            Mockito.`when`(fixture.runtimes.history(ref, null)).thenReturn(unavailable())
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            fixture.hostIds.forEach { hostId ->
                assertThat(coordinator.pluginStatuses.value[hostId]?.phase)
                    .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
            }
            fixture.refs.forEach { ref ->
                Mockito.verify(fixture.runtimes, Mockito.never()).history(ref, null)
                val state = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
                assertThat(state.lastAppliedSeq).isEqualTo(lastSeqBySession.getValue(ref.sessionId))
                assertThat(state.lastKnownServerSeq).isEqualTo(lastSeqBySession.getValue(ref.sessionId))
                assertThat(state.baselineSeq).isEqualTo(-1L)
                assertThat(state.baselineEstablished).isFalse
            }
            assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "deferredColdUnknownSessionGenerations"))
                .containsEntry(fixture.refs.first { it.sessionId == "cached-90" }, fixture.generation)
                .containsEntry(fixture.refs.first { it.sessionId == "cached-199" }, fixture.generation)

            val selectedRef = fixture.refs.first { it.sessionId == "cached-199" }
            coordinator.setConversation(selectedRef)
            runCurrent()
            assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "deferredColdUnknownSessionGenerations"))
                .doesNotContainKey(selectedRef)
                .containsEntry(fixture.refs.first { it.sessionId == "cached-90" }, fixture.generation)

            val liveRef = fixture.refs.first { it.sessionId == "cached-90" }
            fixture.events.emit(NativeSessionEvent(liveRef, fixture.generation, syncEvent(91L)))
            runCurrent()
            testScheduler.advanceTimeBy(16L)
            runCurrent()
            assertThat(latestSequences(liveRef)).containsExactly(90L, 91L)
            assertThat(readCoordinatorMap<DshSessionRef, Long>(coordinator, "deferredColdUnknownSessionGenerations"))
                .doesNotContainKey(liveRef)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun v3ColdUnknownLiveGap_backfillsOnlyTheAffectedSession() = runTest {
        val fixture = Fixture(sessionIds = listOf("cold", "other"))
        val cold = fixture.refs.first()
        val other = fixture.refs.last()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "cold-gap",
                    observedAt = 1L,
                    sessions = fixture.refs.map { ref ->
                        DshSessionSyncSnapshotItem(ref, lastSeq = -1L, authoritative = false)
                    },
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.history(cold, null)).thenReturn(history(syncEvent(0L), syncEvent(1L)))
        Mockito.`when`(fixture.runtimes.history(other, null)).thenReturn(unavailable())
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            Mockito.verify(fixture.runtimes, Mockito.never()).history(cold, null)
            Mockito.verify(fixture.runtimes, Mockito.never()).history(other, null)

            fixture.events.emit(NativeSessionEvent(cold, fixture.generation, syncEvent(2L)))
            advanceUntilIdle()

            Mockito.verify(fixture.runtimes).history(cold, null)
            Mockito.verify(fixture.runtimes, Mockito.never()).history(other, null)
            assertThat(latestSequences(cold)).containsExactly(0L, 1L, 2L)
            assertThat(latestSequences(other)).isEmpty()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun v3ColdUnknownLiveNotification_isEmittedWhileHistoryBackfillStaysSilent() = runTest {
        val fixture = Fixture(sessionIds = listOf("cold"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            description = DshApiResult.Success(DshSessionSyncDescription(3, "mobile-session-sync-v3", 64, 4, 4)),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "cold-notification",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = -1L, authoritative = false)),
                ),
            ),
        )
        // The historical terminal event must remain silent. The later real live terminal event
        // carries the generation/sequence marker and is the only event eligible to notify.
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenReturn(
            history(syncEvent(0L), completedEvent(1L, turn = 1L)),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            Mockito.verify(fixture.runtimes, Mockito.never()).history(ref, null)

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, completedEvent(2L, turn = 2L)))
            advanceUntilIdle()

            assertThat(latestSequences(ref)).containsExactly(0L, 1L, 2L)
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).hasSize(1)
            Mockito.verify(fixture.runtimes).history(ref, null)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun unknownSnapshotBaseline_doesNotNotifyHistoricalFailure() = runTest {
        val fixture = Fixture(sessionIds = listOf("unknown"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "snapshot-unknown",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = false)),
                ),
            ),
        )
        fixture.stubHistory(ref, history(failureEvent(0L)))
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            val state = cache.getSyncState(fixture.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.baselineEstablished).isFalse
            assertThat(state.lastAppliedSeq).isEqualTo(0L)
            assertThat(state.lastNotifiedSeq).isEqualTo(-1L)
            assertThat(
                Mockito.mockingDetails(fixture.notifications).invocations
                    .filter { it.method.name == "showSessionStage" && it.arguments[2] == ref },
            ).isEmpty()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun assistantProgressWaitsForCompletedTurnAndDeduplicatesTerminalEvents() = runTest {
        val fixture = Fixture(sessionIds = listOf("terminal"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "terminal-baseline", 1L, listOf(DshSessionSyncSnapshotItem(ref, 0L))),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(emptyList(), 0L, 1L, 0L, 0L, caughtUp = true, projectionsJson = null),
            ),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 1L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(emptyList(), 1L, 2L, 1L, 1L, caughtUp = true, projectionsJson = null),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, progressEvent(1L)))
            runCurrent()
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).isEmpty()

            val completed = completedEvent(2L, turn = 1L)
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, completed))
            runCurrent()
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, completed))
            runCurrent()
            advanceUntilIdle()

            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastAppliedSeq).isEqualTo(2L)
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).hasSize(1)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastNotifiedSeq).isEqualTo(2L)

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, progressEvent(3L)))
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, completedEvent(4L, turn = 2L)))
            advanceUntilIdle()
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).hasSize(2)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastNotifiedSeq).isEqualTo(4L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun cancelledTurnDoesNotClaimCompletionAndErrorNotifiesOnce() = runTest {
        val fixture = Fixture(sessionIds = listOf("terminal-outcomes"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "outcome-baseline", 1L, listOf(DshSessionSyncSnapshotItem(ref, 0L))),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                ref.hostId.value,
                ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(DshSessionDelta(emptyList(), 0L, 1L, 0L, 0L, caughtUp = true, projectionsJson = null)),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 1L)).thenReturn(
            DshApiResult.Success(DshSessionDelta(emptyList(), 1L, 2L, 1L, 1L, caughtUp = true, projectionsJson = null)),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, terminalEvent(1L, 1L, "cancel")))
            runCurrent()
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).isEmpty()
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FAILED)).isEmpty()

            val failed = terminalEvent(2L, 2L, "error")
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failed))
            runCurrent()
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failed))
            runCurrent()
            advanceUntilIdle()

            assertThat(stageNotifications(fixture, ref, DshSessionStage.FAILED)).hasSize(1)
            assertThat(stageNotifications(fixture, ref, DshSessionStage.FINAL)).isEmpty()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun subagentTerminalIsSilentWhileMainTerminalNotifies() = runTest {
        val fixture = Fixture(sessionIds = listOf("main", "child"), subagentSessionIds = setOf("child"))
        val snapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "notification-ownership",
            observedAt = 1L,
            sessions = fixture.refs.map { DshSessionSyncSnapshotItem(it, lastSeq = 0L) },
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(snapshot))
        fixture.refs.forEach { ref ->
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = false,
                    entriesJson = entriesJson(listOf(syncEvent(0L))),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = 0L,
                    lastKnownServerSeq = 0L,
                    oldestCachedSeq = 0L,
                    historyComplete = true,
                    generation = fixture.generation,
                    baselineSeq = 0L,
                    baselineEstablished = true,
                ),
            )
            Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
                DshApiResult.Success(DshSessionDelta(emptyList(), 0L, 1L, 0L, 0L, caughtUp = true, projectionsJson = null)),
            )
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            fixture.refs.forEach { ref ->
                fixture.events.emit(NativeSessionEvent(ref, fixture.generation, completedEvent(1L, turn = 1L)))
            }
            advanceUntilIdle()

            assertThat(stageNotifications(fixture, fixture.refs.first { it.sessionId == "main" }, DshSessionStage.FINAL)).hasSize(1)
            assertThat(stageNotifications(fixture, fixture.refs.first { it.sessionId == "child" }, DshSessionStage.FINAL)).isEmpty()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun newOverflowDuringSnapshot_isRecoveredWithoutAdvancingNotificationBaseline() = runTest {
        val fixture = Fixture(sessionIds = listOf("recovery-race"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "initial", 1L, listOf(DshSessionSyncSnapshotItem(ref, 0L))),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value, sessionId = ref.sessionId,
                lastAppliedSeq = 0L, lastKnownServerSeq = 0L, oldestCachedSeq = 0L,
                historyComplete = true, generation = fixture.generation,
                baselineSeq = 0L, baselineEstablished = true,
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val remember = coordinator.javaClass.declaredMethods.single { it.name == "rememberOverflow" }
            .apply { isAccessible = true }
        val generations = coordinator.javaClass.getDeclaredField("hostGenerations").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val hostGenerations = generations.get(coordinator) as MutableMap<HostId, Long>
        fun overflowAtSnapshotBoundary() {
            // Pin the live lane's mark+drain interleaving at the RPC return boundary,
            // without relying on wall-clock sleeps or widening the production API.
            remember.invoke(coordinator, DshSessionRef(ref.hostId, "new-session"), fixture.generation, null)
            hostGenerations.remove(ref.hostId)
        }
        val snapshotCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            val call = snapshotCalls.incrementAndGet()
            if (call > 4) {
                coordinator.close()
                throw AssertionError("snapshot recovery did not converge")
            }
            if (call == 2) overflowAtSnapshotBoundary()
            DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    "snapshot-$call",
                    call.toLong(),
                    listOf(DshSessionSyncSnapshotItem(ref, if (call >= 3) 1L else 0L)),
                ),
            )
        }
        Mockito.`when`(fixture.runtimes.refreshAndAwait(fixture.hostId)).thenReturn(HostRefreshResult.SUCCESS)
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(finalEvent(1L)),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 1L,
                    lastSeq = 1L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        try {
            coordinator.start()
            runCurrent()
            overflowAtSnapshotBoundary()
            // rememberOverflow already registered a follow-up worker; it observes the drain
            // invalidation when this scheduler next runs.
            testScheduler.advanceTimeBy(100L)
            runCurrent()
            assertThat(snapshotCalls.get()).isEqualTo(3)
            Mockito.verify(fixture.runtimes, Mockito.times(2)).refreshAndAwait(fixture.hostId)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.baselineSeq).isEqualTo(0L)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastAppliedSeq).isEqualTo(1L)
            assertThat(
                Mockito.mockingDetails(fixture.notifications).invocations
                    .filter { it.method.name == "showSessionStage" && it.arguments[2] == ref && it.arguments[3] == DshSessionStage.FINAL },
            ).hasSize(1)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun currentGenerationHostStreamGapCoalescesAndRecoversFromPersistedCursor() = runTest {
        val fixture = Fixture(sessionIds = listOf("gap"), generation = 2L)
        val ref = fixture.refs.single()
        val initialSnapshot = DshSessionSyncSnapshot(
            2,
            "gap-initial",
            1L,
            listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
        )
        val recoveredSnapshot = initialSnapshot.copy(
            snapshotId = "gap-recovered",
            observedAt = 2L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 1L, authoritative = true)),
        )
        fixture.stubBaseline(snapshot = DshApiResult.Success(initialSnapshot))
        fixture.stubHistory(ref, history(syncEvent(0L)))
        val snapshotCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            DshApiResult.Success(if (snapshotCalls.incrementAndGet() == 1) initialSnapshot else recoveredSnapshot)
        }
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(syncEvent(1L)),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 1L,
                    lastSeq = 1L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.refreshAndAwait(fixture.hostId)).thenReturn(HostRefreshResult.SUCCESS)
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            advanceUntilIdle()

            fixture.hostStreamGaps.emit(NativeHostStreamGap(fixture.hostId, fixture.generation))
            fixture.hostStreamGaps.emit(NativeHostStreamGap(fixture.hostId, fixture.generation))
            fixture.hostStreamGaps.emit(NativeHostStreamGap(fixture.hostId, fixture.generation - 1L))
            advanceUntilIdle()

            Mockito.verify(fixture.runtimes, Mockito.times(1)).refreshAndAwait(fixture.hostId)
            Mockito.verify(fixture.runtimes, Mockito.times(1)).historyDelta(ref, 0L)
            assertThat(snapshotCalls.get()).isEqualTo(2)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastAppliedSeq).isEqualTo(1L)
            assertThat(
                Mockito.mockingDetails(fixture.runtimes).invocations
                    .filter { it.method.name == "requestReconnect" },
            ).isEmpty()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun partialEmptySnapshot_retriesBeforeEstablishingBaseline() = runTest {
        val fixture = Fixture(sessionIds = listOf("partial"))
        val ref = fixture.refs.single()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "partial-empty",
                    observedAt = 1L,
                    sessions = emptyList(),
                    partial = true,
                ),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineEstablished = false,
            ),
        )
        val fullSnapshot = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "complete",
            observedAt = 2L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
            partial = false,
        )
        val snapshotCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            if (snapshotCalls.incrementAndGet() == 1) {
                DshApiResult.Success(
                    DshSessionSyncSnapshot(
                        protocolVersion = 2,
                        snapshotId = "partial-empty",
                        observedAt = 1L,
                        sessions = emptyList(),
                        partial = true,
                    ),
                )
            } else {
                DshApiResult.Success(fullSnapshot)
            }
        }
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 0L,
                    lastSeq = 0L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            assertThat(snapshotCalls.get()).isEqualTo(1)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.baselineEstablished).isFalse

            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.baselineEstablished).isTrue
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun busyBaselineRefDoesNotBlockOtherSessionBaselineOrTerminalNotification() = runTest {
        val fixture = Fixture(sessionIds = listOf("busy", "healthy"))
        val busy = fixture.refs.first()
        val healthy = fixture.refs.last()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "busy-baseline",
                    observedAt = 1L,
                    sessions = listOf(
                        DshSessionSyncSnapshotItem(busy, lastSeq = 0L, authoritative = true),
                        DshSessionSyncSnapshotItem(healthy, lastSeq = 0L, authoritative = true),
                    ),
                ),
            ),
        )
        fixture.stubHistory(busy, history(syncEvent(0L)))
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = healthy.hostId.value,
                sessionId = healthy.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = healthy.hostId.value,
                sessionId = healthy.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineEstablished = false,
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val busyMutex = coordinatorMutex(coordinator, busy)
        try {
            busyMutex.lock()
            coordinator.start()
            runCurrent()
            runCurrent()

            assertThat(cache.getSyncState(healthy.hostId.value, healthy.sessionId)?.baselineEstablished).isTrue
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.CHECKING)

            fixture.events.emit(NativeSessionEvent(healthy, fixture.generation, completedEvent(1L, turn = 1L)))
            runCurrent()
            runCurrent()
            testScheduler.advanceTimeBy(16L)
            runCurrent()
            val healthyAfterEvent = requireNotNull(cache.getSyncState(healthy.hostId.value, healthy.sessionId))
            assertThat(latestSequences(healthy)).containsExactly(0L, 1L)
            assertThat(healthyAfterEvent.baselineEstablished).isTrue
            assertThat(healthyAfterEvent.baselineSeq).isEqualTo(0L)
            assertThat(healthyAfterEvent.lastAppliedSeq).isEqualTo(1L)
            assertThat(stageNotifications(fixture, healthy, DshSessionStage.FINAL)).hasSize(1)
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.CHECKING)

            busyMutex.unlock()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            runCurrent()

            assertThat(cache.getSyncState(busy.hostId.value, busy.sessionId)?.baselineEstablished).isTrue
            assertThat(coordinator.pluginStatuses.value[fixture.hostId]?.phase)
                .isEqualTo(SessionSyncPluginPhase.AVAILABLE)
        } finally {
            if (busyMutex.isLocked) busyMutex.unlock()
            coordinator.close()
        }
    }

    @Test
    fun oneSessionPersistenceFailure_doesNotStopGlobalLiveConsumer() = runTest {
        val fixture = Fixture(sessionIds = listOf("broken", "healthy"))
        fixture.stubBaseline(
            snapshot = DshApiResult.Failure(DshApiError.Transport(statusCode = 500, message = "snapshot failed")),
        )
        fixture.refs.forEach { fixture.stubHistory(it, unavailable()) }
        val failingCache = DshSessionCacheRepository(
            database = database,
            blobStore = DshEncryptedBlobStore(
                blobRoot,
                FailingBlobCodec(AesGcmSensitiveBlobCodec(blobKey), marker = "broken-session-write"),
            ),
        )
        val coordinator = fixture.coordinator(failingCache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.events.emit(
                NativeSessionEvent(
                    fixture.refs[0],
                    fixture.generation,
                    failureEvent(0L, marker = "broken-session-write"),
                ),
            )
            runCurrent()
            fixture.events.emit(NativeSessionEvent(fixture.refs[1], fixture.generation, failureEvent(0L)))
            runCurrent()

            assertThat(latestSequences(fixture.refs[0])).isEmpty()
            assertThat(latestSequences(fixture.refs[1])).containsExactly(0L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun slowHostRef_doesNotBlockOtherHostLiveCacheOrWatermark() = runTest {
        val fixture = Fixture(
            sessionIds = emptyList(),
            hostSessionIds = mapOf("1" to emptyList(), "2" to emptyList()),
        )
        fixture.hostIds.forEach { hostId ->
            fixture.stubBaselineFor(
                hostId,
                snapshot = DshApiResult.Success(
                    DshSessionSyncSnapshot(2, "empty-${hostId.value}", 1L, sessions = emptyList()),
                ),
            )
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val slowRef = DshSessionRef(HostId("1"), "slow")
        val healthyRef = DshSessionRef(HostId("2"), "healthy")
        val slowMutex = coordinatorMutex(coordinator, slowRef)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            slowMutex.lock()
            fixture.events.emit(NativeSessionEvent(slowRef, fixture.generation, failureEvent(0L)))
            runCurrent()

            fixture.events.emit(NativeSessionEvent(healthyRef, fixture.generation, failureEvent(0L)))
            fixture.watermarks.emit(NativeSessionWatermark(healthyRef, fixture.generation, lastSeq = 7L))
            runCurrent()

            assertThat(latestSequences(healthyRef)).containsExactly(0L)
            assertThat(cache.getSyncState(healthyRef.hostId.value, healthyRef.sessionId)?.lastKnownServerSeq)
                .isEqualTo(7L)
        } finally {
            if (slowMutex.isLocked) slowMutex.unlock()
            coordinator.close()
        }
    }

    @Test
    fun busyRepairRefDoesNotBlockHealthyTailOrTerminalNotification() = runTest {
        val fixture = Fixture(sessionIds = listOf("busy-repair", "healthy"))
        val busyRef = fixture.refs.first()
        val healthyRef = fixture.refs.last()
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "repair-lock-baseline",
                    observedAt = 1L,
                    sessions = fixture.refs.map { ref ->
                        DshSessionSyncSnapshotItem(ref, lastSeq = 1L, authoritative = true)
                    },
                ),
            ),
        )
        fixture.refs.forEach { ref ->
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = false,
                    entriesJson = entriesJson(listOf(syncEvent(0L))),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = 0L,
                    lastKnownServerSeq = 1L,
                    oldestCachedSeq = 0L,
                    historyComplete = true,
                    generation = fixture.generation,
                    baselineSeq = 0L,
                    baselineEstablished = true,
                ),
            )
        }
        Mockito.`when`(fixture.runtimes.historyDelta(healthyRef, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(finalEvent(1L)),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 1L,
                    lastSeq = 1L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val busyMutex = coordinatorMutex(coordinator, busyRef)
        val interactive = coordinator.acquireInteractiveRequest(fixture.hostId)
        try {
            coordinator.start()
            runCurrent()
            putCoordinatorMap(coordinator, "hostGenerations", fixture.hostId, fixture.generation)
            putCoordinatorMap(coordinator, "baselineReadyGenerations", busyRef, fixture.generation)
            putCoordinatorMap(coordinator, "baselineReadyGenerations", healthyRef, fixture.generation)
            busyMutex.lock()
            interactive.close()
            runCurrent()
            runCurrent()

            assertThat(latestSequences(healthyRef)).containsExactly(0L, 1L)
            assertThat(cache.getSyncState(healthyRef.hostId.value, healthyRef.sessionId)?.lastAppliedSeq)
                .isEqualTo(1L)
            assertThat(stageNotifications(fixture, healthyRef, DshSessionStage.FINAL)).hasSize(1)
        } finally {
            interactive.close()
            if (busyMutex.isLocked) busyMutex.unlock()
            coordinator.close()
        }
    }

    @Test
    fun fullHostLane_recoversHighestOverflowSeqAndNotifiesFinalOnce() = runTest {
        val fixture = Fixture(
            sessionIds = emptyList(),
            hostSessionIds = mapOf("1" to listOf("overflow")),
        )
        val ref = fixture.refs.single()
        fixture.stubBaselineFor(
            fixture.hostId,
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    "overflow-baseline",
                    1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
                ),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        (0L..96L).forEach { cursor ->
            val entries = ((cursor + 1L)..96L).map { seq ->
                if (seq == 96L) finalEvent(seq) else syncEvent(seq)
            }
            Mockito.`when`(fixture.runtimes.historyDelta(ref, cursor)).thenReturn(
                DshApiResult.Success(
                    DshSessionDelta(
                        entries = entries,
                        acknowledgedSeq = cursor,
                        firstSeq = cursor + 1L,
                        throughSeq = 96L,
                        lastSeq = 96L,
                        caughtUp = true,
                        projectionsJson = null,
                    ),
                ),
            )
        }
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val locked = coordinatorMutex(coordinator, ref)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()
            locked.lock()

            val producer = launch {
                (1L..96L).forEach { seq ->
                    fixture.events.emit(
                        NativeSessionEvent(
                            ref,
                            fixture.generation,
                            if (seq == 96L) finalEvent(seq) else syncEvent(seq),
                        ),
                    )
                }
            }
            runCurrent()
            producer.join()
            locked.unlock()
            advanceUntilIdle()

            assertThat(latestSequences(ref)).containsExactlyElementsOf(0L..96L)
            val state = cache.getSyncState(ref.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(96L)
            assertThat(state.lastKnownServerSeq).isEqualTo(96L)
            assertThat(state.lastNotifiedSeq).isEqualTo(96L)
            assertThat(
                Mockito.mockingDetails(fixture.notifications).invocations
                    .filter { it.method.name == "showSessionStage" && it.arguments[2] == ref && it.arguments[3] == DshSessionStage.FINAL },
            ).hasSize(1)
        } finally {
            if (locked.isLocked) locked.unlock()
            coordinator.close()
        }
    }

    @Test
    fun fullHostLane_oldGenerationOverflowDoesNotApplyAfterReconnect() = runTest {
        val fixture = Fixture(
            sessionIds = emptyList(),
            generation = 2L,
            hostSessionIds = mapOf("1" to listOf("generation-overflow")),
        )
        val ref = fixture.refs.single()
        fixture.stubBaselineFor(
            fixture.hostId,
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    "generation-baseline",
                    1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true)),
                ),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val locked = coordinatorMutex(coordinator, ref)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()
            locked.lock()
            val producer = launch {
                (1L..96L).forEach { seq ->
                    fixture.events.emit(
                        NativeSessionEvent(ref, generation = 1L, entry = syncEvent(seq)),
                    )
                }
            }
            runCurrent()
            producer.join()
            locked.unlock()
            advanceUntilIdle()

            assertThat(latestSequences(ref)).containsExactly(0L)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastAppliedSeq).isEqualTo(0L)
        } finally {
            if (locked.isLocked) locked.unlock()
            coordinator.close()
        }
    }

    @Test
    fun unknownOrUnsequencedOverflow_retriesFailedDirectoryAndUsesAuthoritativeTarget() = runTest {
        val fixture = Fixture(sessionIds = listOf("known"))
        val knownRef = fixture.refs.single()
        val unknownRef = DshSessionRef(fixture.hostId, "not-yet-listed")
        fixture.stubBaselineFor(
            fixture.hostId,
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    "initial-directory",
                    1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(knownRef, lastSeq = 0L, authoritative = true)),
                ),
            ),
        )
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = knownRef.hostId.value,
                sessionId = knownRef.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = knownRef.hostId.value,
                sessionId = knownRef.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 0L,
                oldestCachedSeq = 0L,
                historyComplete = true,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        val snapshotCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            val target = if (snapshotCalls.incrementAndGet() == 1) 0L else 96L
            DshApiResult.Success(
                DshSessionSyncSnapshot(
                    2,
                    if (target == 0L) "initial-directory" else "authoritative-directory",
                    target + 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(knownRef, lastSeq = target, authoritative = true)),
                ),
            )
        }
        val deltaCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.historyDelta(knownRef, 0L)).thenAnswer {
            deltaCalls.incrementAndGet()
            DshApiResult.Success(
                DshSessionDelta(
                    entries = (1L..96L).map(::syncEvent),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 96L,
                    lastSeq = 96L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            )
        }

        Mockito.`when`(fixture.runtimes.refreshAndAwait(fixture.hostId)).thenReturn(
            HostRefreshResult.FAILED,
            HostRefreshResult.SUCCESS,
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val locked = coordinatorMutex(coordinator, unknownRef)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()
            locked.lock()
            val producer = launch {
                repeat(96) {
                    fixture.events.emit(
                        NativeSessionEvent(unknownRef, fixture.generation, noSequenceEvent()),
                    )
                }
            }
            runCurrent()
            producer.join()
            locked.unlock()
            testScheduler.advanceTimeBy(10_000L)
            runCurrent()

            Mockito.verify(fixture.runtimes, Mockito.atLeast(2)).refreshAndAwait(fixture.hostId)
            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(deltaCalls.get()).isEqualTo(1)
            assertThat(cache.getSyncState(unknownRef.hostId.value, unknownRef.sessionId)).isNull()
            assertThat(cache.getSyncState(knownRef.hostId.value, knownRef.sessionId)?.lastAppliedSeq).isEqualTo(96L)
        } finally {
            if (locked.isLocked) locked.unlock()
            coordinator.close()
        }
    }

    @Test
    fun overflowAcrossMoreThanHintCapacity_usesHostRecoveryForAuthoritativeCatchup() = runTest {
        val sessionIds = (0 until 65).map { index -> "many-$index" }
        val fixture = Fixture(
            sessionIds = emptyList(),
            hostSessionIds = mapOf("1" to sessionIds),
        )
        val targetRef = fixture.refs.first()
        val initialSnapshot = DshSessionSyncSnapshot(
            2,
            "many-initial",
            1L,
            sessions = fixture.refs.map { ref -> DshSessionSyncSnapshotItem(ref, lastSeq = 0L, authoritative = true) },
        )
        val authoritativeSnapshot = initialSnapshot.copy(
            snapshotId = "many-authoritative",
            observedAt = 2L,
            sessions = fixture.refs.map { ref ->
                DshSessionSyncSnapshotItem(ref, lastSeq = if (ref == targetRef) 65L else 0L, authoritative = true)
            },
        )
        fixture.stubBaselineFor(fixture.hostId, snapshot = DshApiResult.Success(initialSnapshot))
        fixture.refs.forEach { ref ->
            cache.saveHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "latest",
                    hasMore = false,
                    entriesJson = entriesJson(listOf(syncEvent(0L))),
                ),
            )
            cache.saveSyncState(
                DshSessionSyncState(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    lastAppliedSeq = 0L,
                    lastKnownServerSeq = 0L,
                    oldestCachedSeq = 0L,
                    historyComplete = true,
                    generation = fixture.generation,
                    baselineSeq = 0L,
                    baselineEstablished = true,
                ),
            )
        }
        val snapshotCalls = AtomicInteger()
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            if (snapshotCalls.incrementAndGet() == 1) {
                DshApiResult.Success(initialSnapshot)
            } else {
                DshApiResult.Success(authoritativeSnapshot)
            }
        }
        val targetDeltaCalls = AtomicInteger()
        (0L..65L).forEach { cursor ->
            Mockito.`when`(fixture.runtimes.historyDelta(targetRef, cursor)).thenAnswer {
                if (snapshotCalls.get() <= 1) {
                    DshApiResult.Success(
                        DshSessionDelta(
                            entries = emptyList(),
                            acknowledgedSeq = cursor,
                            firstSeq = cursor + 1L,
                            throughSeq = cursor,
                            lastSeq = cursor,
                            caughtUp = true,
                            projectionsJson = null,
                        ),
                    )
                } else {
                    targetDeltaCalls.incrementAndGet()
                    DshApiResult.Success(
                        DshSessionDelta(
                            entries = ((cursor + 1L)..65L).map(::syncEvent),
                            acknowledgedSeq = cursor,
                            firstSeq = cursor + 1L,
                            throughSeq = 65L,
                            lastSeq = 65L,
                            caughtUp = true,
                            projectionsJson = null,
                        ),
                    )
                }
            }
        }
        fixture.refs.filterNot { it == targetRef }.forEach { ref ->
            Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
                DshApiResult.Success(
                    DshSessionDelta(
                        entries = emptyList(),
                        acknowledgedSeq = 0L,
                        firstSeq = 1L,
                        throughSeq = 0L,
                        lastSeq = 0L,
                        caughtUp = true,
                        projectionsJson = null,
                    ),
                ),
            )
        }
        Mockito.`when`(fixture.runtimes.refreshAndAwait(fixture.hostId)).thenReturn(HostRefreshResult.SUCCESS)
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val locked = coordinatorMutex(coordinator, targetRef)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()
            locked.lock()
            val producer = launch {
                repeat(2) {
                    fixture.refs.forEach { ref ->
                        fixture.events.emit(NativeSessionEvent(ref, fixture.generation, syncEvent(1L)))
                    }
                }
            }
            runCurrent()
            producer.join()
            locked.unlock()
            advanceUntilIdle()

            Mockito.verify(fixture.runtimes, Mockito.atLeastOnce()).refreshAndAwait(fixture.hostId)
            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(targetDeltaCalls.get()).isGreaterThanOrEqualTo(1)
            assertThat(cache.getSyncState(targetRef.hostId.value, targetRef.sessionId)?.lastAppliedSeq).isEqualTo(65L)
        } finally {
            if (locked.isLocked) locked.unlock()
            coordinator.close()
        }
    }

    @Test
    fun close_fullHostLaneDoesNotResurrectQueuedWork() = runTest {
        val fixture = Fixture(sessionIds = emptyList())
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "close", 1L, sessions = emptyList()),
            ),
        )
        val ref = DshSessionRef(fixture.hostId, "closed")
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        val locked = coordinatorMutex(coordinator, ref)
        try {
            coordinator.start()
            runCurrent()
            runCurrent()
            locked.lock()
            val producer = launch {
                (0L..96L).forEach { seq ->
                    fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failureEvent(seq)))
                }
            }
            runCurrent()
            producer.join()
            coordinator.close()
            locked.unlock()
            advanceUntilIdle()

            assertThat(latestSequences(ref)).isEmpty()
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)).isNull()
        } finally {
            if (locked.isLocked) locked.unlock()
            coordinator.close()
        }
    }

    @Test
    fun metadataWatermark_doesNotRegressAlreadyAppliedSequence() = runTest {
        val fixture = Fixture(sessionIds = emptyList())
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "empty", 1L, sessions = emptyList()),
            ),
        )
        val ref = DshSessionRef(fixture.hostId, "metadata")
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failureEvent(0L)))
            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failureEvent(1L)))
            runCurrent()
            fixture.watermarks.emit(NativeSessionWatermark(ref, fixture.generation, lastSeq = 0L))
            runCurrent()

            val state = cache.getSyncState(fixture.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(1L)
            assertThat(state.lastKnownServerSeq).isEqualTo(1L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun oldGenerationEvents_areIgnoredAfterRuntimeGenerationChanges() = runTest {
        val fixture = Fixture(sessionIds = emptyList(), generation = 2L)
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(2, "empty", 1L, sessions = emptyList()),
            ),
        )
        val ref = DshSessionRef(fixture.hostId, "generation")
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            fixture.events.emit(NativeSessionEvent(ref, fixture.generation, failureEvent(0L)))
            runCurrent()
            fixture.events.emit(NativeSessionEvent(ref, generation = 1L, entry = failureEvent(1L)))
            runCurrent()

            val state = cache.getSyncState(fixture.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(0L)
            assertThat(latestSequences(ref)).containsExactly(0L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun emptyTerminalBackfillKeepsHistoryAndMarksTheSessionComplete() = runTest {
        val fixture = Fixture(sessionIds = listOf("empty-terminal"))
        val ref = fixture.refs.single()
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = true,
                entriesJson = entriesJson(listOf(syncEvent(7L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 7L,
                lastKnownServerSeq = 7L,
                oldestCachedSeq = 7L,
                historyComplete = false,
                generation = fixture.generation,
                baselineSeq = 7L,
                baselineEstablished = true,
            ),
        )
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "empty-terminal-snapshot",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 7L, authoritative = true)),
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.history(ref, 7)).thenReturn(
            history(emptyList<DshHistoryEntry>(), hasMore = false),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            coordinator.setConversation(ref)
            assertThat(coordinator.refreshLatestHistory(ref, fixture.generation)).isTrue
            runCurrent()

            val state = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(state.historyComplete).isTrue
            assertThat(latestSequences(ref)).containsExactly(7L)
            assertThat(cache.listHistoryPageHeaders(ref.hostId.value, ref.sessionId).map { it.pageKey })
                .containsExactly("latest")
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun multiPageRecovery_doesNotRegressFinalNotificationWatermark() = runTest {
        val fixture = Fixture(sessionIds = listOf("recover"))
        val ref = fixture.refs.single()
        val initial = listOf(syncEvent(0L))
        val newestRecoveryPage = (65L..128L).map(::syncEvent)
        val oldestRecoveryPage = (1L..64L).map { seq -> if (seq == 60L) finalEvent(seq) else syncEvent(seq) }

        // Seed the real Room cache at the exact recovery boundary: seq 0 is applied, the
        // authoritative snapshot is only through 40, and a watermark already knows about 128.
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = true,
                entriesJson = entriesJson(initial),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 128L,
                oldestCachedSeq = 0L,
                historyComplete = false,
                generation = fixture.generation,
                baselineSeq = 40L,
                baselineEstablished = true,
            ),
        )
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "snapshot-recovery",
                    observedAt = 1L,
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 40L, authoritative = true)),
                ),
            ),
        )
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenReturn(
            history(newestRecoveryPage, hasMore = true),
        )
        Mockito.`when`(fixture.runtimes.history(ref, 65)).thenReturn(
            history(oldestRecoveryPage, hasMore = false),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 128L,
                    lastSeq = 128L,
                    caughtUp = false,
                    scanLimitReached = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            val state = cache.getSyncState(ref.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(128L)
            assertThat(state.lastKnownServerSeq).isEqualTo(128L)
            assertThat(state.baselineSeq).isEqualTo(40L)
            assertThat(state.lastNotifiedSeq).isEqualTo(60L)
            assertThat(state.historyComplete).isTrue
            assertThat(
                Mockito.mockingDetails(fixture.notifications).invocations
                    .filter { it.method.name == "showSessionStage" && it.arguments[2] == ref && it.arguments[3] == DshSessionStage.FINAL },
            ).hasSize(1)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun baselineRetryDuringRecoverySpooling_reusesDurableSpoolAndFinishes() = runTest {
        val fixture = Fixture(sessionIds = listOf("recover-retry"))
        val ref = fixture.refs.single()
        val unknown = DshSessionSyncSnapshot(
            protocolVersion = 2,
            snapshotId = "unknown-recovery",
            observedAt = 1L,
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 19L, authoritative = false)),
        )
        val authoritative = unknown.copy(
            snapshotId = "authoritative-recovery",
            sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 19L, authoritative = true)),
        )
        Mockito.`when`(fixture.runtimes.sessionSyncDescription(fixture.hostId)).thenReturn(
            DshApiResult.Success(DshSessionSyncDescription(2, "mobile-session-sync-v2", 64, 4, 4)),
        )
        val snapshotCalls = AtomicInteger()
        val historyCallsAtSecondSnapshot = AtomicInteger(-1)
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(fixture.hostId)).thenAnswer {
            if (snapshotCalls.incrementAndGet() == 2) {
                historyCallsAtSecondSnapshot.set(
                    Mockito.mockingDetails(fixture.runtimes).invocations.count { it.method.name == "history" },
                )
                DshApiResult.Success(authoritative)
            } else {
                DshApiResult.Success(unknown)
            }
        }
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = true,
                entriesJson = entriesJson(listOf(syncEvent(0L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 0L,
                lastKnownServerSeq = 19L,
                oldestCachedSeq = 0L,
                historyComplete = false,
                generation = fixture.generation,
                baselineSeq = 0L,
                baselineEstablished = true,
            ),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 0L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 0L,
                    firstSeq = 1L,
                    throughSeq = 19L,
                    lastSeq = 19L,
                    caughtUp = false,
                    scanLimitReached = true,
                    projectionsJson = null,
                ),
            ),
        )
        var retryAdvanced = false
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenAnswer {
            if (!retryAdvanced) {
                retryAdvanced = true
                // The first spool page is returned while the baseline retry reaches its deadline.
                testScheduler.advanceTimeBy(5_000L)
                testScheduler.runCurrent()
            }
            history((10L..19L).map(::syncEvent), hasMore = true)
        }
        Mockito.`when`(fixture.runtimes.history(ref, 10)).thenReturn(
            history((1L..9L).map(::syncEvent), hasMore = false),
        )

        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            // The second baseline must wake before the first worker fetches the older page; the
            // already durable first page is then reused instead of being fetched again.
            assertThat(snapshotCalls.get()).isGreaterThanOrEqualTo(2)
            assertThat(historyCallsAtSecondSnapshot.get()).isEqualTo(1)
            assertThat(
                Mockito.mockingDetails(fixture.runtimes).invocations.count {
                    it.method.name == "history" && it.arguments[1] == null
                },
            ).isEqualTo(1)
            assertThat(
                Mockito.mockingDetails(fixture.runtimes).invocations.count {
                    it.method.name == "history" && it.arguments[1] == 10
                },
            ).isEqualTo(1)
            val state = cache.getSyncState(ref.hostId.value, ref.sessionId)
            assertThat(state).isNotNull
            assertThat(state!!.lastAppliedSeq).isEqualTo(19L)
            assertThat(latestSequences(ref)).containsExactlyElementsOf(0L..19L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun historyEpochReplacementLeavesOneCachedSessionAndOneHundredColdUnknownSessionsWithinTwoHistoryReads() = runTest {
        val warmSession = "warm"
        val coldSessions = (0 until 100).map { index -> "cold-$index" }
        val fixture = Fixture(sessionIds = listOf(warmSession) + coldSessions)
        val warmRef = fixture.refs.first { it.sessionId == warmSession }
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = warmRef.hostId.value,
                sessionId = warmRef.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(1L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = warmRef.hostId.value,
                sessionId = warmRef.sessionId,
                lastAppliedSeq = 1L,
                lastKnownServerSeq = 1L,
                oldestCachedSeq = 1L,
                historyComplete = true,
                generation = fixture.generation,
                snapshotId = "snapshot-a",
                baselineSeq = 1L,
                baselineEstablished = true,
                lastNotifiedSeq = 1L,
            ),
        )
        fixture.stubBaseline(
            description = DshApiResult.Success(
                DshSessionSyncDescription(
                    protocolVersion = 3,
                    capability = "mobile-session-sync-v3",
                    maxEvents = 64,
                    scanPageMessages = 4,
                    maxScanPages = 4,
                    historyEpoch = "epoch-b",
                    historyEpochMode = "epoch",
                ),
            ),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "snapshot-b",
                    observedAt = 1L,
                    partial = true,
                    historyEpoch = "epoch-b",
                    historyEpochMode = "epoch",
                    sessions = fixture.refs.map { ref ->
                        DshSessionSyncSnapshotItem(
                            ref = ref,
                            lastSeq = if (ref == warmRef) 11L else 0L,
                            authoritative = ref == warmRef,
                        )
                    },
                ),
            ),
        )
        fixture.stubHistory(warmRef, history(syncEvent(10L), syncEvent(11L)))
        Mockito.`when`(fixture.runtimes.historyDelta(warmRef, 11L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = emptyList(),
                    acknowledgedSeq = 11L,
                    firstSeq = null,
                    throughSeq = 11L,
                    lastSeq = 11L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()
            runCurrent()

            val historyCalls = Mockito.mockingDetails(fixture.runtimes).invocations.count { it.method.name == "history" }
            assertThat(historyCalls).isLessThanOrEqualTo(2)
            coldSessions.forEach { sessionId ->
                val ref = DshSessionRef(fixture.hostId, sessionId)
                Mockito.verify(fixture.runtimes, Mockito.never()).history(ref, null)
                assertThat(cache.getSyncState(fixture.hostId.value, sessionId)).isNull()
                assertThat(cache.hasHistoryPage(fixture.hostId.value, sessionId, "latest")).isFalse()
            }
            assertThat(cache.activeHistoryEpoch(fixture.hostId.value)).isEqualTo("epoch-b")
            assertThat(cache.getSyncState(fixture.hostId.value, warmSession)?.lastAppliedSeq).isEqualTo(11L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun historyResponseThatReturnsAfterEpochReplacementBeginsCannotPersistAnOldCursor() = runTest {
        val fixture = Fixture(sessionIds = listOf("late"))
        val ref = fixture.refs.single()
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenAnswer {
            // The request began under legacy. The server has now announced a replacement before
            // its old response is returned, so the response must be rejected before persistence.
            putCoordinatorMap(coordinator, "pendingHistoryEpochs", fixture.hostId, PendingHistoryEpoch(fixture.generation, "epoch-b"))
            history(syncEvent(7L))
        }
        try {
            assertThat(coordinator.refreshLatestHistory(ref, fixture.generation)).isFalse()
            assertThat(cache.hasHistoryPage(ref.hostId.value, ref.sessionId, "latest")).isFalse()
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)).isNull()
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun baselineRetryAfterNegotiatedEpochSnapshotFailureDoesNotUseLegacyCursorOrPersistHistory() = runTest {
        val fixture = Fixture(sessionIds = listOf("legacy"))
        val ref = fixture.refs.single()
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(49_522L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 49_522L,
                lastKnownServerSeq = 49_523L,
                oldestCachedSeq = 49_522L,
                historyComplete = true,
                generation = fixture.generation,
            ),
        )
        fixture.stubBaseline(
            description = DshApiResult.Success(
                DshSessionSyncDescription(
                    protocolVersion = 3,
                    capability = "mobile-session-sync-v3",
                    maxEvents = 64,
                    scanPageMessages = 4,
                    maxScanPages = 4,
                    historyEpoch = "epoch-b",
                    historyEpochMode = "epoch",
                ),
            ),
            snapshot = DshApiResult.Failure(
                DshApiError.Transport(statusCode = 500, message = "snapshot failed"),
            ),
        )
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 49_522L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(syncEvent(49_523L)),
                    acknowledgedSeq = 49_522L,
                    firstSeq = 49_523L,
                    throughSeq = 49_523L,
                    lastSeq = 49_523L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        coordinator.setConversation(ref)
        try {
            coordinator.start()
            runCurrent()

            Mockito.verify(fixture.runtimes, Mockito.never()).historyDelta(ref, 49_522L)
            assertThat(cache.activeHistoryEpoch(fixture.hostId.value)).isEqualTo("legacy")
            assertThat(latestSequences(ref)).containsExactly(49_522L)
            val state = requireNotNull(cache.getSyncState(ref.hostId.value, ref.sessionId))
            assertThat(state.lastAppliedSeq).isEqualTo(49_522L)
            assertThat(state.lastKnownServerSeq).isEqualTo(49_523L)
            assertThat(cache.listHistoryPageHeaders(ref.hostId.value, ref.sessionId).map { it.pageKey })
                .containsExactly("latest")
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun reconnectingGenerationClearsOlderPendingEpochWhenAuthoritativeEpochIsAlreadyActive() = runTest {
        val fixture = Fixture(sessionIds = emptyList(), generation = 1L)
        val hostId = fixture.hostId
        val activeEpoch = "epoch-a"
        val preparation = requireNotNull(cache.beginHistoryEpochReplacement(hostId.value, activeEpoch))
        assertThat(cache.stageHistoryEpochBaseline(preparation, emptyList())).isTrue()
        assertThat(cache.commitHistoryEpochBaseline(preparation)).isTrue()

        val generationOneDescription = DshApiResult.Success(
            DshSessionSyncDescription(
                protocolVersion = 2,
                capability = "mobile-session-sync-v2",
                maxEvents = 64,
                scanPageMessages = 4,
                maxScanPages = 4,
                historyEpoch = "epoch-b",
                historyEpochMode = "epoch",
            ),
        )
        val generationTwoDescription = DshApiResult.Success(
            DshSessionSyncDescription(
                protocolVersion = 2,
                capability = "mobile-session-sync-v2",
                maxEvents = 64,
                scanPageMessages = 4,
                maxScanPages = 4,
                historyEpoch = activeEpoch,
                historyEpochMode = "epoch",
            ),
        )
        val generationTwoSnapshot = DshApiResult.Success(
            DshSessionSyncSnapshot(
                protocolVersion = 2,
                snapshotId = "snapshot-a",
                observedAt = 2L,
                sessions = emptyList(),
                historyEpoch = activeEpoch,
                historyEpochMode = "epoch",
            ),
        )
        Mockito.`when`(fixture.runtimes.sessionSyncDescription(hostId)).thenAnswer {
            if (fixture.runtimeFlow.value.hosts.getValue(hostId).generation == 1L) {
                generationOneDescription
            } else {
                generationTwoDescription
            }
        }
        Mockito.`when`(fixture.runtimes.sessionSyncSnapshot(hostId)).thenAnswer {
            if (fixture.runtimeFlow.value.hosts.getValue(hostId).generation == 1L) {
                DshApiResult.Failure(DshApiError.Transport(statusCode = 500, message = "generation one snapshot failed"))
            } else {
                generationTwoSnapshot
            }
        }

        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        try {
            coordinator.start()
            runCurrent()

            assertThat(readCoordinatorMap<HostId, PendingHistoryEpoch>(coordinator, "pendingHistoryEpochs"))
                .containsEntry(hostId, PendingHistoryEpoch(1L, "epoch-b"))
            readCoordinatorMap<HostId, Job>(coordinator, "baselineRetryJobs")[hostId]?.cancel()
            runCurrent()

            fixture.reconnect(2L)
            runCurrent()
            runCurrent()

            assertThat(readCoordinatorMap<HostId, PendingHistoryEpoch>(coordinator, "pendingHistoryEpochs"))
                .doesNotContainKey(hostId)
            assertThat(readCoordinatorMap<HostId, Long>(coordinator, "hostGenerations"))
                .containsEntry(hostId, 2L)
            assertThat(cache.activeHistoryEpoch(hostId.value)).isEqualTo(activeEpoch)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun failedEpochBaselineStageKeepsLegacyCursorFencedUntilReplacementCanCommit() = runTest {
        val fixture = Fixture(sessionIds = listOf("legacy"))
        val ref = fixture.refs.single()
        cache.saveHistoryPage(
            DshHistoryPage(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(listOf(syncEvent(49_522L))),
            ),
        )
        cache.saveSyncState(
            DshSessionSyncState(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                lastAppliedSeq = 49_522L,
                lastKnownServerSeq = 49_523L,
                oldestCachedSeq = 49_522L,
                historyComplete = true,
                generation = fixture.generation,
            ),
        )
        fixture.stubBaseline(
            description = DshApiResult.Success(
                DshSessionSyncDescription(
                    protocolVersion = 3,
                    capability = "mobile-session-sync-v3",
                    maxEvents = 64,
                    scanPageMessages = 4,
                    maxScanPages = 4,
                    historyEpoch = "epoch-b",
                    historyEpochMode = "epoch",
                ),
            ),
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 3,
                    snapshotId = "snapshot-b",
                    observedAt = 1L,
                    historyEpoch = "epoch-b",
                    historyEpochMode = "epoch",
                    sessions = listOf(DshSessionSyncSnapshotItem(ref, lastSeq = 49_523L, authoritative = true)),
                ),
            ),
        )
        fixture.stubHistory(ref, history(syncEvent(49_523L)))
        Mockito.`when`(fixture.runtimes.historyDelta(ref, 49_522L)).thenReturn(
            DshApiResult.Success(
                DshSessionDelta(
                    entries = listOf(syncEvent(49_523L)),
                    acknowledgedSeq = 49_522L,
                    firstSeq = 49_523L,
                    throughSeq = 49_523L,
                    lastSeq = 49_523L,
                    caughtUp = true,
                    projectionsJson = null,
                ),
            ),
        )
        val stagedCache = Mockito.spy(cache)
        Mockito.doReturn(false).`when`(stagedCache).stageHistoryEpochBaseline(
            any<DshHistoryEpochPreparation>(),
            any<List<DshHistoryEpochBaseline>>(),
        )
        val coordinator = fixture.coordinator(stagedCache, StandardTestDispatcher(testScheduler))
        coordinator.setConversation(ref)
        try {
            coordinator.start()
            runCurrent()

            Mockito.verify(stagedCache).stageHistoryEpochBaseline(
                any<DshHistoryEpochPreparation>(),
                any<List<DshHistoryEpochBaseline>>(),
            )
            Mockito.verify(fixture.runtimes, Mockito.never()).historyDelta(ref, 49_522L)
            assertThat(cache.activeHistoryEpoch(fixture.hostId.value)).isEqualTo("legacy")
            assertThat(latestSequences(ref)).containsExactly(49_522L)
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)?.lastAppliedSeq).isEqualTo(49_522L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun baselineWithActiveEpochDoesNotClearNewerPendingEpochGate() = runTest {
        val fixture = Fixture(sessionIds = emptyList())
        fixture.stubBaseline(
            snapshot = DshApiResult.Success(
                DshSessionSyncSnapshot(
                    protocolVersion = 2,
                    snapshotId = "legacy-retry",
                    observedAt = 1L,
                    sessions = emptyList(),
                ),
            ),
        )
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        putCoordinatorMap(coordinator, "pendingHistoryEpochs", fixture.hostId, PendingHistoryEpoch(fixture.generation, "epoch-new"))
        try {
            coordinator.start()
            runCurrent()

            assertThat(readCoordinatorMap<HostId, PendingHistoryEpoch>(coordinator, "pendingHistoryEpochs"))
                .containsEntry(fixture.hostId, PendingHistoryEpoch(fixture.generation, "epoch-new"))
            assertThat(readCoordinatorMap<HostId, Long>(coordinator, "hostGenerations"))
                .doesNotContainKey(fixture.hostId)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun repositoryEpochFenceRejectsHistoryResponseWhenCoordinatorGateIsMissing() = runTest {
        val fixture = Fixture(sessionIds = listOf("late"))
        val ref = fixture.refs.single()
        val coordinator = fixture.coordinator(cache, StandardTestDispatcher(testScheduler))
        Mockito.`when`(fixture.runtimes.history(ref, null)).thenReturn(
            history(syncEvent(7L)),
        )
        try {
            assertThat(cache.beginHistoryEpochReplacement(fixture.hostId.value, "epoch-b")).isNotNull()

            assertThat(coordinator.refreshLatestHistory(ref, fixture.generation)).isFalse()
            assertThat(cache.hasHistoryPage(ref.hostId.value, ref.sessionId, "latest")).isFalse()
            assertThat(cache.getSyncState(ref.hostId.value, ref.sessionId)).isNull()
        } finally {
            coordinator.close()
        }
    }

    private fun stageNotifications(fixture: Fixture, ref: DshSessionRef, stage: DshSessionStage) = Mockito.mockingDetails(fixture.notifications).invocations.filter {
        it.method.name == "showSessionStage" && it.arguments[2] == ref && it.arguments[3] == stage
    }

    private suspend fun latestSequences(ref: DshSessionRef): List<Long> {
        val page = cache.getHistoryPage(ref.hostId.value, ref.sessionId, "latest") ?: return emptyList()
        return historySequences(page.entriesJson)
    }

    private suspend fun cachedHistorySequences(ref: DshSessionRef): List<Long> = cache
        .listHistoryPages(ref.hostId.value, ref.sessionId)
        .flatMap { page -> historySequences(page.entriesJson) }
        .sorted()

    private fun historySequences(entriesJson: String): List<Long> {
        val rows = JSONArray(entriesJson)
        return buildList {
            for (index in 0 until rows.length()) {
                val event = JSONObject(rows.getJSONObject(index).getString("event"))
                event.optLong("seq", Long.MIN_VALUE).takeUnless { it == Long.MIN_VALUE }?.let(::add)
            }
        }
    }

    private class Fixture(
        sessionIds: List<String>,
        val generation: Long = 1L,
        hostSessionIds: Map<String, List<String>>? = null,
        subagentSessionIds: Set<String> = emptySet(),
    ) {
        val hostIds = (hostSessionIds?.keys ?: listOf("1")).map(::HostId)
        val hostId = hostIds.first()
        val hostsById = hostIds.associateWith { id ->
            Host(
                id = id.value.toLongOrNull() ?: error("test host id must be numeric"),
                nickname = "sync-test-host-${id.value}",
                protocol = "ssh",
                username = "tester",
                hostname = "example-${id.value}.test",
                dshBackgroundSync = true,
            )
        }
        val host = hostsById.getValue(hostId)
        val refs = if (hostSessionIds == null) {
            sessionIds.map { DshSessionRef(hostId, it) }
        } else {
            hostSessionIds.flatMap { (rawHostId, ids) -> ids.map { DshSessionRef(HostId(rawHostId), it) } }
        }
        private val summaries = refs.map { ref ->
            DshSessionSummary(
                ref = ref,
                updatedAt = 1L,
                running = false,
                blank = false,
                parentSessionId = if (ref.sessionId in subagentSessionIds) "parent" else null,
                origin = if (ref.sessionId in subagentSessionIds) "subagent" else null,
                cwd = null,
                agentPreset = null,
                rawJson = "{}",
            )
        }
        val hosts = Mockito.mock(HostRepository::class.java)
        val runtimes = Mockito.mock(HostRuntimeRegistry::class.java)
        val notifications = Mockito.mock(DshNotificationCenter::class.java)
        val diagnosticLog = Mockito.mock(SafeDiagnosticLog::class.java)
        private val hostFlow = MutableStateFlow(hostsById.values.toList())
        val runtimeFlow = MutableStateFlow(
            NativeRuntimeSnapshot(
                hosts = hostIds.associateWith { id ->
                    NativeHostRuntimeSnapshot(
                        hostId = id,
                        phase = com.dsh.t.remote.connection.HostConnectionPhase.ONLINE,
                        generation = generation,
                        sessions = summaries.filter { it.ref.hostId == id },
                    )
                },
            ),
        )
        val events = MutableSharedFlow<NativeSessionEvent>(extraBufferCapacity = 64)
        val watermarks = MutableSharedFlow<NativeSessionWatermark>(extraBufferCapacity = 64)
        val streamFailures = MutableSharedFlow<NativeSessionStreamFailure>(extraBufferCapacity = 64)
        val hostStreamGaps = MutableSharedFlow<NativeHostStreamGap>(extraBufferCapacity = 64)

        init {
            Mockito.`when`(hosts.observeHosts()).thenReturn(hostFlow)
            Mockito.`when`(runtimes.snapshot).thenReturn(runtimeFlow)
            Mockito.`when`(runtimes.sessionEvents).thenReturn(events)
            Mockito.`when`(runtimes.sessionWatermarks).thenReturn(watermarks)
            Mockito.`when`(runtimes.sessionStreamFailures).thenReturn(streamFailures)
            Mockito.`when`(runtimes.hostStreamGaps).thenReturn(hostStreamGaps)
        }

        suspend fun stubBaseline(
            description: DshApiResult<DshSessionSyncDescription> = DshApiResult.Success(
                DshSessionSyncDescription(2, "mobile-session-sync-v2", 64, 4, 4),
            ),
            snapshot: DshApiResult<DshSessionSyncSnapshot>,
        ) {
            Mockito.`when`(runtimes.sessionSyncDescription(hostId)).thenReturn(description)
            Mockito.`when`(runtimes.sessionSyncSnapshot(hostId)).thenReturn(snapshot)
        }

        suspend fun stubBaselineFor(
            hostId: HostId,
            description: DshApiResult<DshSessionSyncDescription> = DshApiResult.Success(
                DshSessionSyncDescription(2, "mobile-session-sync-v2", 64, 4, 4),
            ),
            snapshot: DshApiResult<DshSessionSyncSnapshot>,
        ) {
            Mockito.`when`(runtimes.sessionSyncDescription(hostId)).thenReturn(description)
            Mockito.`when`(runtimes.sessionSyncSnapshot(hostId)).thenReturn(snapshot)
        }

        suspend fun stubHistory(ref: DshSessionRef, result: DshApiResult<DshSessionHistory>) {
            Mockito.`when`(runtimes.history(ref, null)).thenReturn(result)
        }

        fun coordinator(cache: DshSessionCacheRepository, dispatcher: CoroutineDispatcher): SessionSyncCoordinator = SessionSyncCoordinator(
            context = ApplicationProvider.getApplicationContext<Context>(),
            hosts = hosts,
            runtimes = runtimes,
            cache = cache,
            notifications = notifications,
            diagnosticLog = diagnosticLog,
            dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
        )

        fun reconnect(nextGeneration: Long) {
            runtimeFlow.value = NativeRuntimeSnapshot(
                hosts = runtimeFlow.value.hosts.mapValues { (_, runtime) ->
                    runtime.copy(generation = nextGeneration, phase = HostConnectionPhase.ONLINE)
                },
            )
        }
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun <K, V> readCoordinatorMap(coordinator: SessionSyncCoordinator, fieldName: String): Map<K, V> {
            val field = SessionSyncCoordinator::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            return (field.get(coordinator) as Map<K, V>).toMap()
        }

        @Suppress("UNCHECKED_CAST")
        fun <K, V> putCoordinatorMap(coordinator: SessionSyncCoordinator, fieldName: String, key: K, value: V) {
            val field = SessionSyncCoordinator::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            (field.get(coordinator) as MutableMap<K, V>)[key] = value
        }

        fun coordinatorMutex(coordinator: SessionSyncCoordinator, ref: DshSessionRef): Mutex {
            val method = SessionSyncCoordinator::class.java.getDeclaredMethod("mutex", DshSessionRef::class.java)
            method.isAccessible = true
            return method.invoke(coordinator, ref) as Mutex
        }

        fun failureEvent(seq: Long, marker: String? = null): DshHistoryEntry {
            val data = JSONObject().put("reason", JSONObject().put("kind", "error"))
            marker?.let { data.put("testMarker", it) }
            return DshHistoryEntry(
                eventJson = JSONObject()
                    .put("seq", seq)
                    .put("type", "turn/end")
                    .put("data", data)
                    .toString(),
                viewJson = null,
            )
        }

        fun syncEvent(seq: Long): DshHistoryEntry = DshHistoryEntry(
            eventJson = JSONObject().put("seq", seq).put("type", "system/sync").toString(),
            viewJson = null,
        )

        fun noSequenceEvent(): DshHistoryEntry = DshHistoryEntry(
            eventJson = JSONObject().put("type", "system/sync").toString(),
            viewJson = null,
        )

        fun progressEvent(seq: Long): DshHistoryEntry = DshHistoryEntry(
            eventJson = JSONObject()
                .put("seq", seq)
                .put("type", "assistant/message")
                .put("data", JSONObject().put("content", "final answer"))
                .toString(),
            viewJson = null,
        )

        fun terminalEvent(seq: Long, turn: Long, reason: String): DshHistoryEntry = DshHistoryEntry(
            eventJson = JSONObject()
                .put("seq", seq)
                .put("type", "turn/end")
                .put("data", JSONObject().put("turn", turn).put("reason", JSONObject().put("kind", reason)))
                .toString(),
            viewJson = null,
        )

        fun completedEvent(seq: Long, turn: Long): DshHistoryEntry = terminalEvent(seq, turn, "completed")

        fun finalEvent(seq: Long): DshHistoryEntry = completedEvent(seq, turn = seq)

        fun history(vararg entries: DshHistoryEntry): DshApiResult<DshSessionHistory> = DshApiResult.Success(
            DshSessionHistory(entries.toList(), hasMore = false, projectionsJson = null),
        )

        fun history(entries: List<DshHistoryEntry>, hasMore: Boolean): DshApiResult<DshSessionHistory> = DshApiResult.Success(DshSessionHistory(entries, hasMore, projectionsJson = null))

        fun entriesJson(entries: List<DshHistoryEntry>): String = JSONArray().apply {
            entries.forEach { entry ->
                put(JSONObject().put("event", entry.eventJson).put("view", entry.viewJson))
            }
        }.toString()

        fun unavailable(): DshApiResult<DshSessionHistory> = DshApiResult.Failure(
            DshApiError.Transport(statusCode = 503, message = "history unavailable"),
        )
    }

    /** Test-only codec seam that fails one marked payload while leaving all other cache writes real. */
    private class FailingBlobCodec(
        private val delegate: DshSensitiveBlobCodec,
        private val marker: String,
    ) : DshSensitiveBlobCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            if (plaintext.toString(Charsets.UTF_8).contains(marker)) {
                throw IllegalStateException("marked session write failed")
            }
            return delegate.encrypt(plaintext, associatedData)
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = delegate.decrypt(ciphertext, associatedData)
    }
}
