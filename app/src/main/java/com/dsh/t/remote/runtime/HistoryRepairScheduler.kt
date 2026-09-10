/*
 * DSH T-remote: bounded background history repair scheduling.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.runtime


import com.dsh.t.remote.model.DshSessionRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.io.Closeable
import kotlin.coroutines.coroutineContext

internal data class HistoryRepairRequest(
    val ref: DshSessionRef,
    val generation: Long,
    val forceRepair: Boolean = false,
    val forceIntegrityCheck: Boolean = forceRepair,
    val priority: Int = 0,
    internal val attempt: Int = 0,
    internal val notBeforeMillis: Long = 0L,
)

internal enum class HistoryRepairAttemptResult {
    COMPLETED,
    RETRY,
    SKIPPED,
}

/**
 * Owns the single global repair lane. A busy owner never blocks another owner: the caller reports
 * it as RETRY and this lane moves on after a bounded delay. Cancellation removes queued work and
 * cancels only that owner's active network attempt.
 */
internal class HistoryRepairScheduler(
    private val scope: CoroutineScope,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val backoffMillis: (Int) -> Long = ::historyRepairBackoffMillis,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val execute: suspend (HistoryRepairRequest) -> HistoryRepairAttemptResult,
    private val onExhausted: (HistoryRepairRequest) -> Unit = {},
) : Closeable {
    init {
        require(maxAttempts > 0) { "history repair max attempts must be positive" }
    }

    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val stateLock = Any()
    private val pending = linkedMapOf<DshSessionRef, HistoryRepairRequest>()
    private val active = mutableMapOf<DshSessionRef, Job>()
    private val activeRequests = mutableMapOf<DshSessionRef, HistoryRepairRequest>()
    private val activeForceRequests = mutableMapOf<DshSessionRef, Boolean>()
    private val activeForceUpgrades = mutableSetOf<DshSessionRef>()
    private val cancelled = mutableSetOf<DshSessionRef>()
    private var closed = false
    private val worker = scope.launch { runLoop() }

    fun enqueue(request: HistoryRepairRequest) {
        var wakeup = false
        synchronized(stateLock) {
            if (closed) return
            val activeRequest = activeRequests[request.ref]
            if (activeRequest != null && request.ref !in cancelled && request.generation == activeRequest.generation) {
                if (request.forceRepair && activeForceRequests[request.ref] != true) activeForceUpgrades += request.ref
                return
            }
            if (activeRequest != null) {
                // A generation change, or a new request after cancellation, must remain queued
                // behind the old job's cancellation rather than being mistaken for its force
                // upgrade. The old job cannot requeue over this newer request.
                cancelled += request.ref
                activeForceUpgrades.remove(request.ref)
                active[request.ref]?.cancel()
                pending.remove(request.ref)
                pending[request.ref] = request
                wakeup = true
            } else {
                cancelled.remove(request.ref)
                val previous = pending[request.ref]
                val generationChanged = previous != null && previous.generation != request.generation
                val forceUpgrade = request.forceRepair && previous?.forceRepair != true
                pending[request.ref] = request.copy(
                    forceRepair = if (generationChanged) request.forceRepair else request.forceRepair || previous?.forceRepair == true,
                    forceIntegrityCheck = if (generationChanged) request.forceIntegrityCheck else request.forceIntegrityCheck || previous?.forceIntegrityCheck == true,
                    priority = maxOf(request.priority, previous?.priority ?: Int.MIN_VALUE),
                    attempt = when {
                        previous == null || generationChanged || forceUpgrade -> request.attempt
                        else -> previous.attempt
                    },
                    notBeforeMillis = when {
                        previous == null || generationChanged || forceUpgrade -> request.notBeforeMillis
                        else -> previous.notBeforeMillis
                    },
                )
                wakeup = true
            }
        }
        if (wakeup) wakeups.trySend(Unit)
    }

    fun cancel(ref: DshSessionRef) {
        synchronized(stateLock) {
            pending.remove(ref)
            active[ref]?.let {
                cancelled += ref
                activeForceUpgrades.remove(ref)
                it.cancel()
            }
        }
        wakeups.trySend(Unit)
    }

    fun cancelHost(hostId: com.dsh.t.remote.model.HostId) {
        synchronized(stateLock) {
            val refs = (pending.keys + active.keys).filter { it.hostId == hostId }
            refs.forEach { ref ->
                pending.remove(ref)
                active[ref]?.let {
                    cancelled += ref
                    activeForceUpgrades.remove(ref)
                    it.cancel()
                }
            }
        }
        wakeups.trySend(Unit)
    }

    fun cancelAll() {
        synchronized(stateLock) {
            pending.clear()
            cancelled += active.keys
            activeForceUpgrades.clear()
            activeRequests.clear()
            activeForceRequests.clear()
            active.values.forEach(Job::cancel)
        }
        wakeups.trySend(Unit)
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            pending.clear()
            activeForceUpgrades.clear()
            activeRequests.clear()
            activeForceRequests.clear()
            active.values.forEach(Job::cancel)
            active.clear()
        }
        worker.cancel()
        wakeups.close()
    }

    private suspend fun runLoop() {
        while (true) {
            coroutineContext.ensureActive()
            val next = nextReady()
            if (next == null) {
                awaitWakeup(null)
                continue
            }
            if (next.waitMillis > 0L) {
                awaitWakeup(next.waitMillis)
                continue
            }
            val request = next.request
            val job = synchronized(stateLock) {
                if (cancelled.remove(request.ref) || closed) {
                    null
                } else {
                    pending.remove(request.ref, request)
                    scope.async(start = CoroutineStart.LAZY) { execute(request) }
                        .also {
                            active[request.ref] = it
                            activeRequests[request.ref] = request
                            activeForceRequests[request.ref] = request.forceRepair
                        }
                }
            } ?: continue
            var forceAgain = false
            val result = try {
                job.start()
                job.await()
            } catch (cancelled: CancellationException) {
                if (scope.coroutineContext[Job]?.isActive != true) throw cancelled
                HistoryRepairAttemptResult.SKIPPED
            } catch (_: Exception) {
                HistoryRepairAttemptResult.RETRY
            } finally {
                synchronized(stateLock) {
                    active.remove(request.ref, job)
                    activeRequests.remove(request.ref)
                    activeForceRequests.remove(request.ref)
                    cancelled.remove(request.ref)
                    forceAgain = activeForceUpgrades.remove(request.ref)
                }
            }
            if (result == HistoryRepairAttemptResult.RETRY) {
                requeue(request)
            }
            if (forceAgain) {
                enqueue(
                    request.copy(
                        forceRepair = true,
                        forceIntegrityCheck = true,
                        attempt = 0,
                        notBeforeMillis = 0L,
                    ),
                )
            }
        }
    }

    private fun requeue(request: HistoryRepairRequest) {
        val nextAttempt = request.attempt + 1
        var exhausted = false
        synchronized(stateLock) {
            if (closed || request.ref in cancelled) return
            val newer = pending[request.ref]
            if (newer != null && newer.generation != request.generation) return
            if (nextAttempt >= maxAttempts) {
                exhausted = true
            } else {
                pending[request.ref] = request.copy(
                    attempt = nextAttempt,
                    notBeforeMillis = nowMillis() + backoffMillis(nextAttempt),
                )
            }
        }
        if (exhausted) onExhausted(request)
        wakeups.trySend(Unit)
    }

    private fun nextReady(): ReadyRequest? = synchronized(stateLock) {
        if (closed) return@synchronized null
        val now = nowMillis()
        val candidates = pending.values
            .filter { it.ref !in active && it.ref !in cancelled }
            .sortedWith(compareByDescending<HistoryRepairRequest> { it.priority }.thenBy { it.attempt })
        candidates.firstOrNull { it.notBeforeMillis <= now }
            ?.let { request -> return@synchronized ReadyRequest(request, 0L) }
        candidates.minByOrNull { it.notBeforeMillis }
            ?.let { request -> ReadyRequest(request, (request.notBeforeMillis - now).coerceAtLeast(0L)) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun awaitWakeup(timeoutMillis: Long?) {
        if (timeoutMillis == null) {
            wakeups.receive()
        } else {
            select<Unit> {
                wakeups.onReceive { }
                onTimeout(timeoutMillis) { }
            }
        }
    }

    private data class ReadyRequest(
        val request: HistoryRepairRequest,
        val waitMillis: Long,
    )

    private companion object {
        const val MAX_ATTEMPTS = 5
    }
}

internal fun historyRepairBackoffMillis(attempt: Int): Long = when (attempt.coerceAtLeast(1)) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 4_000L
    4 -> 8_000L
    else -> 16_000L
}
