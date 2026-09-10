package com.dsh.t.remote.runtime


import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HistoryRepairSchedulerTest {
    @Test
    fun executesOnlyOneOwnerAtATimeAndLetsReadyOwnerProceedAfterRetry() = runTest {
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val attempts = mutableMapOf<String, Int>()
        val completed = mutableListOf<String>()
        val scheduler = HistoryRepairScheduler(
            scope = this,
            backoffMillis = { 0L },
            execute = { request ->
                val now = active.incrementAndGet()
                maximum.updateAndGet { previous -> maxOf(previous, now) }
                try {
                    val count = (attempts[request.ref.sessionId] ?: 0) + 1
                    attempts[request.ref.sessionId] = count
                    if (request.ref.sessionId == "busy" && count == 1) {
                        HistoryRepairAttemptResult.RETRY
                    } else {
                        completed += request.ref.sessionId
                        HistoryRepairAttemptResult.COMPLETED
                    }
                } finally {
                    active.decrementAndGet()
                }
            },
        )
        try {
            scheduler.enqueue(HistoryRepairRequest(DshSessionRef(HostId("1"), "busy"), generation = 1L))
            scheduler.enqueue(HistoryRepairRequest(DshSessionRef(HostId("1"), "ready"), generation = 1L, priority = 1))
            runCurrent()
            advanceUntilIdle()

            assertThat(maximum.get()).isEqualTo(1)
            assertThat(completed).containsExactly("ready", "busy")
            assertThat(attempts).containsEntry("busy", 2)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun cancellationStopsOnlyTheOwnerAndDoesNotRequeueIt() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val scheduler = HistoryRepairScheduler(
            scope = this,
            execute = {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        val ref = DshSessionRef(HostId("1"), "cancelled")
        try {
            scheduler.enqueue(HistoryRepairRequest(ref, generation = 1L))
            runCurrent()
            entered.await()
            scheduler.cancel(ref)
            runCurrent()
            cancelled.await()
            assertThat(cancelled.isCompleted).isTrue()
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun retryIsBoundedAndReportsExhaustion() = runTest {
        var attempts = 0
        var exhausted: HistoryRepairRequest? = null
        val scheduler = HistoryRepairScheduler(
            scope = this,
            maxAttempts = 3,
            backoffMillis = { 0L },
            execute = {
                attempts++
                HistoryRepairAttemptResult.RETRY
            },
            onExhausted = { exhausted = it },
        )
        try {
            scheduler.enqueue(HistoryRepairRequest(DshSessionRef(HostId("1"), "retry"), generation = 1L))
            advanceUntilIdle()

            assertThat(attempts).isEqualTo(3)
            assertThat(exhausted?.ref?.sessionId).isEqualTo("retry")
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun forceEvidenceArrivingDuringAnActiveAttemptIsRetainedForTheNextAttempt() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val forceFlags = mutableListOf<Boolean>()
        val scheduler = HistoryRepairScheduler(
            scope = this,
            execute = { request ->
                forceFlags += request.forceRepair
                if (forceFlags.size == 1) {
                    firstEntered.complete(Unit)
                    release.await()
                }
                HistoryRepairAttemptResult.COMPLETED
            },
        )
        val ref = DshSessionRef(HostId("1"), "upgrade")
        try {
            scheduler.enqueue(HistoryRepairRequest(ref, generation = 1L))
            runCurrent()
            firstEntered.await()
            scheduler.enqueue(HistoryRepairRequest(ref, generation = 1L, forceRepair = true, forceIntegrityCheck = true))
            release.complete(Unit)
            advanceUntilIdle()

            assertThat(forceFlags).containsExactly(false, true)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun repeatedNormalEnqueuePreservesRetryAttemptAndDeadline() = runTest {
        var now = 0L
        var attempts = 0
        val scheduler = HistoryRepairScheduler(
            scope = this,
            backoffMillis = { 100L },
            nowMillis = { now },
            execute = {
                attempts++
                if (attempts == 1) HistoryRepairAttemptResult.RETRY else HistoryRepairAttemptResult.COMPLETED
            },
        )
        val request = HistoryRepairRequest(DshSessionRef(HostId("1"), "deadline"), generation = 1L)
        try {
            scheduler.enqueue(request)
            runCurrent()
            repeat(5) { scheduler.enqueue(request) }
            runCurrent()
            assertThat(attempts).isEqualTo(1)

            now = 100L
            scheduler.enqueue(request)
            runCurrent()
            assertThat(attempts).isEqualTo(2)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun repeatedForceEnqueueDuringForceAttemptDoesNotCreateFollowUp() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var executions = 0
        val scheduler = HistoryRepairScheduler(
            scope = this,
            execute = {
                executions++
                entered.complete(Unit)
                release.await()
                HistoryRepairAttemptResult.COMPLETED
            },
        )
        val request = HistoryRepairRequest(
            DshSessionRef(HostId("1"), "force"),
            generation = 1L,
            forceRepair = true,
            forceIntegrityCheck = true,
        )
        try {
            scheduler.enqueue(request)
            runCurrent()
            entered.await()
            repeat(4) { scheduler.enqueue(request) }
            release.complete(Unit)
            advanceUntilIdle()

            assertThat(executions).isEqualTo(1)
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun newerGenerationQueuedDuringCancellationRunsAfterOldOwnerStops() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val generations = mutableListOf<Long>()
        val scheduler = HistoryRepairScheduler(
            scope = this,
            execute = { request ->
                generations += request.generation
                if (request.generation == 1L) {
                    firstEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        firstCancelled.complete(Unit)
                    }
                }
                HistoryRepairAttemptResult.COMPLETED
            },
        )
        val ref = DshSessionRef(HostId("1"), "generation")
        try {
            scheduler.enqueue(HistoryRepairRequest(ref, generation = 1L))
            runCurrent()
            firstEntered.await()
            scheduler.cancel(ref)
            scheduler.enqueue(HistoryRepairRequest(ref, generation = 2L))
            runCurrent()
            firstCancelled.await()
            advanceUntilIdle()

            assertThat(generations).containsExactly(1L, 2L)
        } finally {
            scheduler.close()
        }
    }
}
