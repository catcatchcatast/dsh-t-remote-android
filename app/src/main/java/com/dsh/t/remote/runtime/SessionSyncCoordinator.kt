/*
 * DSH T-remote: durable all-session synchronization.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.runtime

import android.content.Context
import com.dsh.t.remote.connection.DshSessionSyncInstallSpec
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.connection.TerminalManagerDshSshChannelProvider
import com.dsh.t.remote.data.DshHistoryCacheRepairEngine
import com.dsh.t.remote.data.DshHistoryCacheWrite
import com.dsh.t.remote.data.DshHistoryEpochBaseline
import com.dsh.t.remote.data.DshHistoryOwner
import com.dsh.t.remote.data.DshHistoryPage
import com.dsh.t.remote.data.DshHistoryRepairPage
import com.dsh.t.remote.data.DshHistoryRepairResult
import com.dsh.t.remote.data.DshRecoveredHistoryCommit
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.data.DshSessionSyncState
import com.dsh.t.remote.data.HISTORY_CACHE_LATEST_EVENT_LIMIT
import com.dsh.t.remote.data.HISTORY_REPAIR_PAGE_SIZE
import com.dsh.t.remote.data.buildPagedHistoryPages
import com.dsh.t.remote.data.parseRecoveryHistoryPageKey
import com.dsh.t.remote.data.recoveryHistoryPageKey
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_LEGACY
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_MODE
import com.dsh.t.remote.model.DSH_HISTORY_EPOCH_MODE_LEGACY
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.notification.DshNotificationCenter
import com.dsh.t.remote.notification.DshSessionStage
import com.dsh.t.remote.ui.conversation.ConversationHistoryAccumulator
import com.dsh.t.remote.ui.conversation.ConversationHistoryParser
import com.dsh.t.remote.ui.conversation.LiveAppendResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.connectbot.R
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.TerminalManager
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.LinkedHashMap
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reference-counted ownership for work that needs the existing TerminalManager service to stay
 * foregrounded. It intentionally has no Android dependency so lifecycle semantics are unit-testable.
 */
internal class TerminalServiceKeepAliveLeases(
    private val onActiveChanged: () -> Unit,
) {
    private val owners = mutableMapOf<String, Int>()

    val isActive: Boolean
        get() = synchronized(owners) { owners.isNotEmpty() }

    fun acquire(owner: String): Closeable {
        require(owner.isNotBlank()) { "service keep-alive owner must not be blank" }
        synchronized(owners) {
            owners[owner] = (owners[owner] ?: 0) + 1
        }
        onActiveChanged()
        val released = AtomicBoolean(false)
        return Closeable {
            if (released.compareAndSet(false, true)) {
                synchronized(owners) {
                    val remaining = (owners[owner] ?: 1) - 1
                    if (remaining <= 0) owners.remove(owner) else owners[owner] = remaining
                }
                onActiveChanged()
            }
        }
    }
}

/**
 * Records a host-local wakeup that arrives while its worker is still registered.
 *
 * The caller serializes registration/removal with its host gate.  Keeping the pending bit here
 * makes the end-of-worker decision explicit and prevents a request in that narrow window from
 * being mistaken for an already-running worker.
 */
internal class HostWorkerWakeupGate {
    private val pending = AtomicBoolean(false)
    private var registeredWorker: Any? = null

    fun request() {
        pending.set(true)
    }

    @Synchronized
    fun register(worker: Any): Boolean {
        if (registeredWorker != null) return false
        registeredWorker = worker
        return true
    }

    @Synchronized
    fun workerFinished(worker: Any, cancelled: Boolean): Boolean {
        if (registeredWorker !== worker) return false
        registeredWorker = null
        if (cancelled) {
            pending.set(false)
            return false
        }
        return pending.getAndSet(false)
    }

    @Synchronized
    fun clear() {
        registeredWorker = null
        pending.set(false)
    }
}

enum class SessionSyncPluginPhase {
    UNKNOWN,
    CHECKING,
    AVAILABLE,
    MISSING,
    INCOMPATIBLE,
    INSTALLING,
    RESTART_REQUIRED,
    ERROR,
}

data class SessionSyncPluginStatus(
    val phase: SessionSyncPluginPhase = SessionSyncPluginPhase.UNKNOWN,
    val installedProtocol: Int? = null,
    val detail: String? = null,
)

data class AppliedSessionUpdate(
    val ref: DshSessionRef,
    val generation: Long,
    val entries: List<DshHistoryEntry>,
)

internal data class RuntimeWorkerTrigger(
    val phase: HostConnectionPhase,
    val generation: Long,
    val sessionIds: Set<String>,
)

internal data class PendingHistoryEpoch(
    val generation: Long,
    val epoch: String,
)

internal fun NativeHostRuntimeSnapshot.sessionSyncTrigger(): RuntimeWorkerTrigger = RuntimeWorkerTrigger(
    phase = phase,
    generation = generation,
    sessionIds = sessions.mapTo(linkedSetOf()) { it.ref.sessionId },
)

internal fun baselineRetryShouldYield(
    hostGeneration: Long?,
    generation: Long,
    retryJobActive: Boolean,
): Boolean = hostGeneration != generation && !retryJobActive

private sealed interface HostLaneItem {
    data class Event(val value: NativeSessionEvent) : HostLaneItem
    data class Watermark(val value: NativeSessionWatermark) : HostLaneItem
}

private class HostSyncLane(capacity: Int) {
    val queue = Channel<HostLaneItem>(capacity)
    var job: Job? = null
}

private data class OverflowWatermarkKey(
    val ref: DshSessionRef,
    val generation: Long,
)

private data class HostOverflowRecovery(
    val generation: Long,
    val token: Long,
)

/**
 * Application-scoped owner of encrypted conversation caches and durable sequence cursors.
 * UI collectors may render the same events, but only this coordinator advances persistent state.
 */
@Singleton
class SessionSyncCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hosts: HostRepository,
    private val runtimes: HostRuntimeRegistry,
    private val cache: DshSessionCacheRepository,
    private val notifications: DshNotificationCenter,
    private val diagnosticLog: SafeDiagnosticLog,
    dispatchers: CoroutineDispatchers,
) : Closeable {
    private val ioDispatcher: CoroutineDispatcher = dispatchers.io
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val started = AtomicBoolean(false)
    private val enabledHosts = MutableStateFlow<Map<HostId, Host>>(emptyMap())
    private val selectedConversation = MutableStateFlow<DshSessionRef?>(null)
    private val hostWorkers = ConcurrentHashMap<HostId, Job>()
    private val hostWorkerLocks = ConcurrentHashMap<HostId, Any>()
    private val hostWorkerWakeups = ConcurrentHashMap<HostId, HostWorkerWakeupGate>()
    private val workerSchedulingStopped = AtomicBoolean(false)
    private val hostGenerations = ConcurrentHashMap<HostId, Long>()
    private val failedGenerations = ConcurrentHashMap<HostId, Long>()
    private val baselineRetryAttempts = ConcurrentHashMap<HostId, Pair<Long, Int>>()
    private val baselineRetryGenerations = ConcurrentHashMap<HostId, Long>()
    private val baselineRetryJobs = ConcurrentHashMap<HostId, Job>()
    private val runtimeWorkerTriggers = ConcurrentHashMap<HostId, RuntimeWorkerTrigger>()
    private val contentRetryJobs = ConcurrentHashMap<HostId, Job>()
    private val contentRetryAttempts = ConcurrentHashMap<HostId, Int>()
    private data class SessionRetrySlot(val generation: Long, val job: Job)

    private val sessionRetryJobs = ConcurrentHashMap<DshSessionRef, SessionRetrySlot>()
    private data class SessionRetryAttempt(val generation: Long, val count: Int)

    private val sessionRetryAttempts = ConcurrentHashMap<DshSessionRef, SessionRetryAttempt>()
    private val forcedSessionSyncGenerations = ConcurrentHashMap<DshSessionRef, Long>()
    private val unavailableSessionGenerations = ConcurrentHashMap<DshSessionRef, Long>()

    /** Current-generation snapshot rows with no authoritative tail and no local latest page. */
    private val deferredColdUnknownSessionGenerations = ConcurrentHashMap<DshSessionRef, Long>()
    private val liveNotificationOrigins = ConcurrentHashMap<DshSessionRef, MutableSet<Pair<Long, Long>>>()
    private val hostLanes = ConcurrentHashMap<HostId, HostSyncLane>()
    private val hostLaneLocks = ConcurrentHashMap<HostId, Any>()
    private val overflowLock = Any()
    private val overflowWatermarks = mutableMapOf<HostId, LinkedHashMap<OverflowWatermarkKey, Long>>()
    private val hostOverflowRecovery = mutableMapOf<HostId, HostOverflowRecovery>()
    private val hostOverflowRecoveryTokens = mutableMapOf<HostId, Long>()
    private val hostOverflowRefreshRequested = mutableMapOf<HostId, Long>()

    /** `baseline-required` is sticky upstream, so accept at most one host gap per generation. */
    private val hostStreamGapGenerations = mutableMapOf<HostId, Long>()
    private val historyPreviewPreparationLock = Any()
    private var historyPreviewPreparationJob: Job? = null
    private val historyRepairCandidates = ConcurrentHashMap.newKeySet<DshSessionRef>()
    private val historyRepairForceCandidates = ConcurrentHashMap<DshSessionRef, String>()
    private val historyRepairRunningStates = ConcurrentHashMap<DshSessionRef, Boolean>()
    private val historyRepairEngine = DshHistoryCacheRepairEngine(cache)
    private val historyRepairScheduler = HistoryRepairScheduler(
        scope = scope,
        execute = ::runHistoryRepair,
        onExhausted = ::historyRepairExhausted,
    )

    private val baselineReadyGenerations = ConcurrentHashMap<DshSessionRef, Long>()
    private val interactionRefresh = Channel<Unit>(Channel.CONFLATED)
    private val approvalOrigins = ConcurrentHashMap<Pair<DshSessionRef, String>, Pair<Long, Long>>()
    private val refMutexes = ConcurrentHashMap<DshSessionRef, Mutex>()
    private val pendingLiveEvents = ConcurrentHashMap<DshSessionRef, TreeMap<Long, NativeSessionEvent>>()

    /** Active epoch is loaded before accepting a stream frame; pending blocks old-frame writes. */
    private val activeHistoryEpochs = ConcurrentHashMap<HostId, String>()
    private val pendingHistoryEpochs = ConcurrentHashMap<HostId, PendingHistoryEpoch>()
    private val interactiveLock = Any()
    private val interactiveRequests = mutableMapOf<HostId, Int>()

    private val _keepServiceAlive = MutableStateFlow(false)
    val keepServiceAlive: StateFlow<Boolean> = _keepServiceAlive.asStateFlow()
    private val serviceKeepAliveLock = Any()
    private val terminalServiceLeases = TerminalServiceKeepAliveLeases(::refreshServiceKeepAlive)
    private val _pluginStatuses = MutableStateFlow<Map<HostId, SessionSyncPluginStatus>>(emptyMap())
    val pluginStatuses: StateFlow<Map<HostId, SessionSyncPluginStatus>> = _pluginStatuses.asStateFlow()
    private val _appliedUpdates = MutableSharedFlow<AppliedSessionUpdate>(extraBufferCapacity = APPLIED_UPDATE_BUFFER)
    val appliedUpdates: SharedFlow<AppliedSessionUpdate> = _appliedUpdates.asSharedFlow()

    @Volatile
    private var terminalManager: TerminalManager? = null

    /**
     * Retains the already-running TerminalManager foreground service for a non-terminal task.
     * A returned lease must be closed exactly once; other sync users and terminal bridges retain
     * their own references independently.
     */
    fun acquireTerminalServiceKeepAlive(owner: String): Closeable = terminalServiceLeases.acquire(owner)

    /**
     * Temporarily yields a Host's history backfill to a user-visible RPC such as session.create or
     * session.selectModel. Live events continue to be persisted by the per-Host lane.
     */
    fun acquireInteractiveRequest(hostId: HostId): Closeable {
        synchronized(interactiveLock) {
            interactiveRequests[hostId] = (interactiveRequests[hostId] ?: 0) + 1
        }
        cancelHostWorker(hostId)
        historyRepairScheduler.cancelHost(hostId)
        val released = AtomicBoolean(false)
        return Closeable {
            if (released.compareAndSet(false, true)) {
                val resume = synchronized(interactiveLock) {
                    val remaining = (interactiveRequests[hostId] ?: 1) - 1
                    if (remaining <= 0) {
                        interactiveRequests.remove(hostId)
                        true
                    } else {
                        interactiveRequests[hostId] = remaining
                        false
                    }
                }
                if (resume) {
                    ensureHostWorker(hostId)
                    scheduleHistoryRepairForHost(hostId, rescan = false)
                }
            }
        }
    }

    private fun refreshServiceKeepAlive() {
        synchronized(serviceKeepAliveLock) {
            _keepServiceAlive.value = enabledHosts.value.isNotEmpty() || terminalServiceLeases.isActive
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scheduleHistoryPreviewPreparation()
        scope.launch {
            hosts.observeHosts().collect { values ->
                val active = values.filter { it.protocol == "ssh" && it.dshBackgroundSync }
                    .associateBy { HostId(it.id.toString()) }
                enabledHosts.value = active
                refreshServiceKeepAlive()
                active.values.forEach { host ->
                    connectIfNeeded(host)
                    ensureHostLane(HostId(host.id.toString()))
                    ensureHostWorker(HostId(host.id.toString()))
                    scheduleHistoryRepairForHost(HostId(host.id.toString()), rescan = true)
                }
                (hostWorkers.keys + hostLanes.keys + historyRepairCandidates.map { it.hostId })
                    .filterNot(active::containsKey)
                    .forEach { hostId ->
                        cancelHostWorker(hostId)
                        cancelHostLane(hostId)
                        historyRepairScheduler.cancelHost(hostId)
                        contentRetryJobs.remove(hostId)?.cancel()
                        clearSessionFailures(hostId)
                        historyRepairCandidates.removeIf { it.hostId == hostId }
                        historyRepairForceCandidates.keys.removeIf { it.hostId == hostId }
                        historyRepairRunningStates.keys.removeIf { it.hostId == hostId }
                        deferredColdUnknownSessionGenerations.keys.removeIf { it.hostId == hostId }
                        liveNotificationOrigins.keys.removeIf { it.hostId == hostId }
                        baselineReadyGenerations.keys.removeIf { it.hostId == hostId }
                        baselineRetryJobs.remove(hostId)?.cancel()
                        baselineRetryGenerations.remove(hostId)
                        baselineRetryAttempts.remove(hostId)
                        hostGenerations.remove(hostId)
                        activeHistoryEpochs.remove(hostId)
                        pendingHistoryEpochs.remove(hostId)
                        failedGenerations.remove(hostId)
                        runtimeWorkerTriggers.remove(hostId)
                    }
            }
        }
        scope.launch { runtimes.sessionEvents.collect(::dispatchLiveEvent) }
        scope.launch { runtimes.sessionWatermarks.collect(::dispatchWatermark) }
        scope.launch { runtimes.sessionStreamFailures.collect(::dispatchSessionStreamFailure) }
        scope.launch { runtimes.hostStreamGaps.collect(::dispatchHostStreamGap) }
        scope.launch {
            for (ignored in interactionRefresh) {
                try {
                    reconcilePendingInteractions(runtimes.snapshot.value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w("Interaction notification reconciliation failed errorClass=%s", error.javaClass.simpleName)
                }
            }
        }
        scope.launch {
            runtimes.snapshot.collect { aggregate ->
                aggregate.hosts.values.forEach { runtime ->
                    if (runtime.hostId !in enabledHosts.value) return@forEach
                    val trigger = runtime.sessionSyncTrigger()
                    val previousTrigger = runtimeWorkerTriggers.put(runtime.hostId, trigger)
                    val repairRescan = previousTrigger == null || previousTrigger != trigger
                    if (previousTrigger?.generation != trigger.generation) {
                        historyRepairScheduler.cancelHost(runtime.hostId)
                        historyRepairRunningStates.keys.removeIf { it.hostId == runtime.hostId }
                        clearSessionFailures(runtime.hostId, trigger.generation)
                        discardObsoleteOverflow(runtime.hostId, trigger.generation)
                        pendingLiveEvents.keys.removeIf { it.hostId == runtime.hostId }
                        notifications.clearHostInteractions(runtime.hostId)
                        activeHistoryEpochs.remove(runtime.hostId)
                    }
                    if (
                        previousTrigger != trigger &&
                        runtime.phase == HostConnectionPhase.ONLINE
                    ) {
                        if (
                            runtime.sessions.any { session ->
                                session.ref.sessionId !in runtime.archivedSessionIds &&
                                    !isHostSessionReady(session.ref, runtime.generation)
                            }
                        ) {
                            hostGenerations.remove(runtime.hostId)
                        }
                        ensureHostWorker(runtime.hostId)
                    }
                    runtime.sessions.forEach { session ->
                        val previousRunning = historyRepairRunningStates.put(session.ref, session.running)
                        if (session.running) {
                            historyRepairScheduler.cancel(session.ref)
                        } else if (previousRunning == true) {
                            enqueueHistoryRepair(session.ref, runtime.generation)
                        }
                    }
                    if (runtime.phase == HostConnectionPhase.ONLINE) {
                        scheduleHistoryRepairs(runtime, rescan = repairRescan)
                    } else {
                        historyRepairScheduler.cancelHost(runtime.hostId)
                    }
                }
                runtimeWorkerTriggers.keys.filterNot(aggregate.hosts::containsKey).forEach { hostId ->
                    historyRepairScheduler.cancelHost(hostId)
                    runtimeWorkerTriggers.remove(hostId)
                    historyRepairRunningStates.keys.removeIf { it.hostId == hostId }
                }
                interactionRefresh.trySend(Unit)
            }
        }
        scope.launch {
            selectedConversation.collect {
                enabledHosts.value.keys.forEach(::ensureHostWorker)
            }
        }
    }

    /**
     * Requests the resumable local-only upgrade used by the protected ADB diagnostic receiver.
     * Repeated requests join the existing single worker; completion is reported through the
     * privacy-safe diagnostic export rather than a user-visible screen.
     */
    fun prepareHistoryPreviewsForDiagnostics(): Job {
        diagnosticLog.record("cache", "history_preview", "received", phase = "prepare_requested")
        start()
        return scheduleHistoryPreviewPreparation()
    }

    private fun scheduleHistoryPreviewPreparation(): Job = synchronized(historyPreviewPreparationLock) {
        historyPreviewPreparationJob?.takeIf(Job::isActive) ?: scope.launch {
            try {
                val result = cache.prepareHistoryPreviews { owner, error ->
                    val ownerRef = DshSessionRef(HostId(owner.hostId), owner.sessionId)
                    val reasonCode = historyRepairReasonCode(error)
                    if (reasonCode in FORCE_REPAIR_REASON_CODES) {
                        historyRepairCandidates += ownerRef
                        historyRepairForceCandidates[ownerRef] = reasonCode
                    }
                    diagnosticLog.record(
                        "cache",
                        "history_preview",
                        "failed",
                        hostId = owner.hostId,
                        sessionId = owner.sessionId,
                        phase = "prepare_owner_failed",
                        errorClass = error.javaClass.simpleName,
                        reasonCode = reasonCode,
                    )
                }
                diagnosticLog.record("cache", "history_preview", "success", phase = "prepare_total", count = result.total)
                diagnosticLog.record("cache", "history_preview", "success", phase = "prepare_completed", count = result.completed)
                diagnosticLog.record("cache", "history_preview", "success", phase = "prepare_skipped", count = result.skipped)
                diagnosticLog.record(
                    "cache",
                    "history_preview",
                    if (result.oversized == 0) "success" else "failed",
                    phase = "prepare_oversized",
                    count = result.oversized,
                )
                diagnosticLog.record(
                    "cache",
                    "history_preview",
                    if (result.failed == 0) "success" else "failed",
                    phase = "prepare_failed",
                    count = result.failed,
                )
                diagnosticLog.record(
                    "cache",
                    "history_preview",
                    if (result.failed == 0) "success" else "failed",
                    phase = "prepare_finished",
                    count = result.total,
                    durationMs = result.elapsedMillis,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnosticLog.record(
                    "cache",
                    "history_preview",
                    "failed",
                    phase = "prepare_finished",
                    errorClass = error.javaClass.simpleName,
                )
            }
            // A live suffix can have been retained in memory while this local pass still owned
            // an oversized legacy latest. Re-run the existing per-host single-flight worker so
            // that pending events retry without requiring another network event or UI action.
            enabledHosts.value.keys.forEach(::ensureHostWorker)
            scheduleHistoryRepairsForEnabledHosts()
        }.also { historyPreviewPreparationJob = it }
    }

    fun attachTerminalManager(manager: TerminalManager) {
        start()
        workerSchedulingStopped.set(false)
        if (terminalManager === manager) return
        terminalManager = manager
        runtimes.attachTerminalManager(manager)
        enabledHosts.value.values.forEach(::connectIfNeeded)
        enabledHosts.value.keys.forEach { hostId -> scheduleHistoryRepairForHost(hostId, rescan = true) }
    }

    fun detachTerminalManager(manager: TerminalManager) {
        if (terminalManager !== manager) return
        workerSchedulingStopped.set(true)
        terminalManager = null
        historyRepairScheduler.cancelAll()
        (hostWorkers.keys + hostWorkerWakeups.keys).forEach(::cancelHostWorker)
        hostLanes.keys.toList().forEach(::cancelHostLane)
        contentRetryJobs.values.forEach(Job::cancel)
        contentRetryJobs.clear()
        contentRetryAttempts.clear()
        clearAllSessionFailures()
        baselineRetryJobs.values.forEach(Job::cancel)
        baselineRetryJobs.clear()
        baselineRetryGenerations.clear()
        baselineRetryAttempts.clear()
        hostGenerations.clear()
        activeHistoryEpochs.clear()
        pendingHistoryEpochs.clear()
        baselineReadyGenerations.clear()
        deferredColdUnknownSessionGenerations.clear()
        liveNotificationOrigins.clear()
        approvalOrigins.clear()
        failedGenerations.clear()
        runtimeWorkerTriggers.clear()
        pendingLiveEvents.clear()
        runtimes.disconnectAll()
        runtimes.detachTerminalManager(manager)
    }

    fun setConversation(ref: DshSessionRef?) {
        val previous = selectedConversation.value
        if (ref != null) {
            unavailableSessionGenerations.remove(ref)
            deferredColdUnknownSessionGenerations.remove(ref)
            clearSessionRetry(ref)
            historyRepairScheduler.cancel(ref)
        }
        selectedConversation.value = ref
        if (previous != null && previous != ref) enqueueHistoryRepair(previous)
    }

    /** Reads only the authoritative latest page; older cached pages remain independently usable. */
    suspend fun refreshLatestHistory(ref: DshSessionRef, generation: Long): Boolean = mutex(ref).withLock {
        if (!isCurrent(ref.hostId, generation)) return@withLock false
        val requestEpoch = historyEpochLease(ref.hostId)
        if (!isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return@withLock false
        // An explicit foreground read opts this exact cold session into history loading.
        deferredColdUnknownSessionGenerations.remove(ref, generation)
        if (cache.hasHistoryPage(ref.hostId.value, ref.sessionId, LATEST_PAGE)) {
            ensureHostWorker(ref.hostId)
            return@withLock true
        }
        val page = when (val result = runtimes.history(ref)) {
            is DshApiResult.Success -> result.value
            is DshApiResult.Failure -> return@withLock false
        }
        if (!isCurrent(ref.hostId, generation) || !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return@withLock false
        val state = contentState(ref, generation, requestEpoch)
        if (persistLatestPage(ref, state, page, requestEpoch) == null) return@withLock false
        _appliedUpdates.emit(AppliedSessionUpdate(ref, generation, page.entries))
        true
    }

    suspend fun installPlugin(hostId: HostId): Result<Unit> = withContext(ioDispatcher) {
        val manager = terminalManager
            ?: return@withContext Result.failure(IllegalStateException("terminal service is not attached"))
        updatePluginStatus(hostId, SessionSyncPluginStatus(SessionSyncPluginPhase.INSTALLING))
        val result = runCatching {
            val bytes = context.resources.openRawResource(R.raw.dsh_mobile_session_sync_0_3_2).use { it.readBytes() }
            val channel = TerminalManagerDshSshChannelProvider(manager).channel(hostId)
                ?: error("authenticated SSH connection is not available")
            val command = channel.installDshSessionSyncPlugin(bytes)
            check(command.exitCode == 0) {
                command.stderrPreview.ifBlank { command.stdoutPreview }.ifBlank { "plugin installer failed" }
            }
        }
        if (result.isSuccess) {
            updatePluginStatus(
                hostId,
                SessionSyncPluginStatus(
                    SessionSyncPluginPhase.RESTART_REQUIRED,
                    detail = "${DshSessionSyncInstallSpec.VERSION}:${DshSessionSyncInstallSpec.SHA256}",
                ),
            )
        } else {
            updatePluginStatus(
                hostId,
                SessionSyncPluginStatus(SessionSyncPluginPhase.ERROR, detail = "install_failed"),
            )
        }
        result
    }

    private fun connectIfNeeded(host: Host) {
        if (terminalManager == null) return
        val state = runtimes.snapshot.value.hosts[HostId(host.id.toString())]
        if (shouldConnectForHostPhase(state?.phase)) {
            runtimes.connect(host)
        }
    }

    private fun scheduleHistoryRepairsForEnabledHosts() {
        enabledHosts.value.keys.forEach { hostId -> scheduleHistoryRepairForHost(hostId, rescan = false) }
    }

    private fun scheduleHistoryRepairForHost(hostId: HostId, rescan: Boolean) {
        val runtime = runtimes.snapshot.value.hosts[hostId] ?: return
        val triggerRescan = rescan && runtimeWorkerTriggers[hostId] != runtime.sessionSyncTrigger()
        scheduleHistoryRepairs(runtime, rescan = triggerRescan)
    }

    private fun scheduleHistoryRepairs(
        runtime: NativeHostRuntimeSnapshot,
        rescan: Boolean,
    ) {
        if (
            runtime.phase != HostConnectionPhase.ONLINE ||
            runtime.hostId !in enabledHosts.value ||
            isInteractive(runtime.hostId)
        ) {
            return
        }
        val sessions = runtime.sessions.filterNot { it.ref.sessionId in runtime.archivedSessionIds }
        val refs = sessions.mapTo(linkedSetOf()) { it.ref }
        historyRepairCandidates.removeIf { it.hostId == runtime.hostId && it !in refs }
        historyRepairForceCandidates.keys.removeIf { it.hostId == runtime.hostId && it !in refs }
        if (rescan) sessions.forEach { session -> historyRepairCandidates += session.ref }
        sessions.filter { !it.running && it.ref in historyRepairCandidates }.forEach { session ->
            enqueueHistoryRepair(session.ref, runtime.generation)
        }
    }

    private fun enqueueHistoryRepair(ref: DshSessionRef, generation: Long? = null) {
        if (workerSchedulingStopped.get() || ref == selectedConversation.value || isInteractive(ref.hostId)) return
        val runtime = runtimes.snapshot.value.hosts[ref.hostId] ?: return
        if (runtime.phase != HostConnectionPhase.ONLINE || runtime.hostId !in enabledHosts.value) return
        if (generation != null && generation != runtime.generation) return
        val session = runtime.sessions.firstOrNull { it.ref == ref } ?: return
        if (session.running || ref.sessionId in runtime.archivedSessionIds) return
        historyRepairCandidates += ref
        val force = historyRepairForceCandidates.containsKey(ref)
        historyRepairScheduler.enqueue(
            HistoryRepairRequest(
                ref = ref,
                generation = runtime.generation,
                forceRepair = force,
                forceIntegrityCheck = force,
            ),
        )
    }

    private suspend fun runHistoryRepair(request: HistoryRepairRequest): HistoryRepairAttemptResult {
        if (!isHistoryRepairEligible(request)) return HistoryRepairAttemptResult.SKIPPED
        val ownerMutex = mutex(request.ref)
        if (!ownerMutex.tryLock()) return HistoryRepairAttemptResult.RETRY
        try {
            if (!isHistoryRepairEligible(request)) return HistoryRepairAttemptResult.SKIPPED
            val startedAt = System.nanoTime()
            val result = historyRepairEngine.repair(
                owner = DshHistoryOwner(request.ref.hostId.value, request.ref.sessionId),
                fetchPage = { beforeSeq, maxMessages ->
                    currentCoroutineContext().ensureActive()
                    ensureHistoryRepairEligible(request)
                    val response = when (val fetched = runtimes.historyRepair128(request.ref, beforeSeq)) {
                        is DshApiResult.Success -> fetched.value
                        is DshApiResult.Failure -> throw fetched.error.toSyncContentException("history_repair_request_failed")
                    }
                    currentCoroutineContext().ensureActive()
                    ensureHistoryRepairEligible(request)
                    check(maxMessages == HISTORY_REPAIR_PAGE_SIZE) { "history repair page size changed" }
                    DshHistoryRepairPage(
                        requestedBeforeSeq = beforeSeq?.toLong(),
                        hasMore = response.hasMore,
                        entries = response.entries,
                        projectionsJson = response.projectionsJson,
                    )
                },
                forceRepair = request.forceRepair,
                forceIntegrityCheck = request.forceIntegrityCheck,
            )
            if (!isHistoryRepairEligible(request)) return HistoryRepairAttemptResult.SKIPPED
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
            return when (result) {
                DshHistoryRepairResult.NoCachedOwner -> {
                    completeHistoryRepairCandidate(request.ref, clearForce = true)
                    diagnosticLog.record("cache", "history_preview", "success", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_no_owner", durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.COMPLETED
                }

                DshHistoryRepairResult.Healthy -> {
                    completeHistoryRepairCandidate(request.ref, clearForce = true)
                    diagnosticLog.record("cache", "history_preview", "success", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_healthy", durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.COMPLETED
                }

                DshHistoryRepairResult.RepairInProgress -> {
                    completeHistoryRepairCandidate(request.ref, clearForce = false)
                    diagnosticLog.record("cache", "history_preview", "received", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_in_progress", durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.COMPLETED
                }

                is DshHistoryRepairResult.Repaired -> {
                    completeHistoryRepairCandidate(request.ref, clearForce = true)
                    diagnosticLog.record("cache", "history_preview", "success", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_completed", count = result.eventCount, durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.COMPLETED
                }

                is DshHistoryRepairResult.NetworkFailure -> {
                    diagnosticLog.record("cache", "history_preview", "failed", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_network", errorClass = result.cause.javaClass.simpleName, durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.RETRY
                }

                is DshHistoryRepairResult.Stale -> {
                    diagnosticLog.record("cache", "history_preview", "failed", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_stale", durationMs = elapsedMillis, attempt = request.attempt)
                    HistoryRepairAttemptResult.RETRY
                }

                is DshHistoryRepairResult.Failed -> {
                    if (result.reasonCode == "history_sparse_unsupported") {
                        completeHistoryRepairCandidate(request.ref, clearForce = true)
                        diagnosticLog.record("cache", "history_preview", "failed", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_unsupported", reasonCode = result.reasonCode, durationMs = elapsedMillis, attempt = request.attempt)
                        HistoryRepairAttemptResult.COMPLETED
                    } else {
                        diagnosticLog.record("cache", "history_preview", "failed", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_failed", reasonCode = result.reasonCode, errorClass = result.cause.javaClass.simpleName, durationMs = elapsedMillis, attempt = request.attempt)
                        HistoryRepairAttemptResult.RETRY
                    }
                }
            }
        } finally {
            ownerMutex.unlock()
            // Tail/backfill may have observed this ref as busy and skipped it. Wake the host
            // worker only after releasing the owner lock so the next round cannot queue behind
            // the repair itself.
            ensureHostWorker(request.ref.hostId)
        }
    }

    private fun isHistoryRepairEligible(request: HistoryRepairRequest): Boolean {
        if (
            workerSchedulingStopped.get() ||
            request.ref == selectedConversation.value ||
            isInteractive(request.ref.hostId) ||
            pendingHistoryEpochs.containsKey(request.ref.hostId)
        ) {
            return false
        }
        val runtime = runtimes.snapshot.value.hosts[request.ref.hostId] ?: return false
        if (runtime.phase != HostConnectionPhase.ONLINE || runtime.generation != request.generation || runtime.hostId !in enabledHosts.value) return false
        if (unavailableSessionGenerations[request.ref] == request.generation) return false
        val session = runtime.sessions.firstOrNull { it.ref == request.ref } ?: return false
        return !session.running && request.ref.sessionId !in runtime.archivedSessionIds
    }

    private suspend fun ensureHistoryRepairEligible(request: HistoryRepairRequest) {
        if (!isHistoryRepairEligible(request)) throw CancellationException("history repair is no longer current")
    }

    private fun completeHistoryRepairCandidate(ref: DshSessionRef, clearForce: Boolean) {
        historyRepairCandidates.remove(ref)
        if (clearForce) historyRepairForceCandidates.remove(ref)
    }

    private fun historyRepairExhausted(request: HistoryRepairRequest) {
        historyRepairCandidates.remove(request.ref)
        diagnosticLog.record("cache", "history_preview", "failed", hostId = request.ref.hostId.value, sessionId = request.ref.sessionId, generation = request.generation, phase = "repair_retry_exhausted", attempt = request.attempt)
    }

    private fun historyRepairReasonCode(error: Throwable): String = when {
        error.message?.contains("unsequenced") == true -> "unsequenced_entry"
        error.message?.contains("not sequence ordered") == true -> "unordered_page"
        error.message?.contains("conflict") == true -> "overlap_conflict"
        error.message?.contains("not contiguous") == true -> "history_gap"
        error.message?.contains("unreadable") == true -> "unreadable_cache"
        error.message == "history preview write failed" -> "preview_write"
        else -> "preparation_failed"
    }

    private fun ensureHostLane(hostId: HostId): HostSyncLane? {
        if (
            workerSchedulingStopped.get() || scope.coroutineContext[Job]?.isActive != true ||
            hostId !in enabledHosts.value
        ) {
            return null
        }
        val lock = hostLaneLocks.computeIfAbsent(hostId) { Any() }
        synchronized(lock) {
            if (
                workerSchedulingStopped.get() || scope.coroutineContext[Job]?.isActive != true ||
                hostId !in enabledHosts.value
            ) {
                return null
            }
            var lane = hostLanes[hostId]
            if (lane == null || lane.job?.isCancelled == true) {
                lane = HostSyncLane(HOST_LANE_CAPACITY)
                hostLanes[hostId] = lane
            }
            val activeLane = lane
            if (activeLane.job == null) {
                activeLane.job = scope.launch { consumeHostLane(hostId, activeLane) }
            }
            return activeLane
        }
    }

    private fun cancelHostLane(hostId: HostId) {
        val lock = hostLaneLocks.computeIfAbsent(hostId) { Any() }
        synchronized(lock) {
            val lane = hostLanes.remove(hostId)
            lane?.queue?.close()
            lane?.job?.cancel()
        }
        synchronized(overflowLock) {
            overflowWatermarks.remove(hostId)
            hostOverflowRecovery.remove(hostId)
            hostOverflowRecoveryTokens.remove(hostId)
            hostOverflowRefreshRequested.remove(hostId)
            hostStreamGapGenerations.remove(hostId)
        }
    }

    private fun dispatchLiveEvent(event: NativeSessionEvent) {
        val lane = ensureHostLane(event.ref.hostId) ?: return
        val result = lane.queue.trySend(HostLaneItem.Event(event))
        if (!result.isSuccess && !result.isClosed) {
            rememberOverflow(event.ref, event.generation, event.entry.serverSeq())
        }
    }

    private fun dispatchWatermark(watermark: NativeSessionWatermark) {
        val lane = ensureHostLane(watermark.ref.hostId) ?: return
        val result = lane.queue.trySend(HostLaneItem.Watermark(watermark))
        if (!result.isSuccess && !result.isClosed) {
            rememberOverflow(watermark.ref, watermark.generation, watermark.lastSeq)
        }
    }

    /** Routes only an addressable retry-session signal into the existing per-session recovery. */
    private fun dispatchSessionStreamFailure(failure: NativeSessionStreamFailure) {
        if (
            workerSchedulingStopped.get() ||
            failure.failureKind != "session-follow" ||
            failure.action != "retry-session"
        ) {
            return
        }
        val runtime = runtimes.snapshot.value.hosts[failure.ref.hostId] ?: return
        if (
            runtime.phase != HostConnectionPhase.ONLINE ||
            runtime.generation != failure.generation
        ) {
            return
        }
        val summary = runtime.sessions.firstOrNull { it.ref == failure.ref } ?: return
        markSessionSyncFailure(
            summary = summary,
            generation = failure.generation,
            error = SyncContentException(
                reasonCode = "session_stream_failure",
                operation = "mobile.v3.stream",
                remoteCode = failure.source,
            ),
        )
    }

    /**
     * Routes a global mobile-v3 stream gap into the existing bounded Host overflow recovery.
     * The upstream flag is replayed on every subscription, so one live generation accepts it
     * once and then recovers from its durable cursors without reconnecting the carrier.
     */
    private fun dispatchHostStreamGap(gap: NativeHostStreamGap) {
        if (workerSchedulingStopped.get() || gap.hostId !in enabledHosts.value || !isCurrent(gap.hostId, gap.generation)) {
            return
        }
        val accepted = synchronized(overflowLock) {
            if (hostStreamGapGenerations[gap.hostId] == gap.generation) {
                false
            } else {
                hostStreamGapGenerations[gap.hostId] = gap.generation
                markHostOverflowRecoveryLocked(gap.hostId, gap.generation)
                true
            }
        }
        if (accepted) ensureHostWorker(gap.hostId)
    }

    private fun rememberOverflow(ref: DshSessionRef, generation: Long, sequence: Long?) {
        if (workerSchedulingStopped.get() || ref.hostId !in enabledHosts.value) return
        val runtime = runtimes.snapshot.value.hosts[ref.hostId]
        if (runtime?.phase != HostConnectionPhase.ONLINE || runtime.generation != generation) return
        synchronized(overflowLock) {
            val knownRef = runtime.sessions.any { it.ref == ref }
            if (!knownRef || sequence == null || sequence < 0L) {
                markHostOverflowRecoveryLocked(ref.hostId, generation)
            } else {
                val hints = overflowWatermarks.getOrPut(ref.hostId) { LinkedHashMap() }
                val key = OverflowWatermarkKey(ref, generation)
                val previous = hints[key]
                if (previous != null) {
                    hints[key] = maxOf(previous, sequence)
                } else if (hints.size < HOST_OVERFLOW_HINT_CAPACITY) {
                    hints[key] = sequence
                } else {
                    hints.clear()
                    markHostOverflowRecoveryLocked(ref.hostId, generation)
                }
            }
        }
        ensureHostWorker(ref.hostId)
    }

    private fun markHostOverflowRecoveryLocked(hostId: HostId, generation: Long) {
        // Invalidate readiness even when coalescing. An older snapshot may have just
        // published the same generation; waking a worker alone would then skip recovery.
        hostGenerations.remove(hostId, generation)
        val current = hostOverflowRecovery[hostId]
        if (current?.generation == generation && hostOverflowRefreshRequested[hostId] == null) return
        val token = (hostOverflowRecoveryTokens[hostId] ?: 0L) + 1L
        hostOverflowRecoveryTokens[hostId] = token
        hostOverflowRecovery[hostId] = HostOverflowRecovery(generation, token)
    }

    private fun discardObsoleteOverflow(hostId: HostId, generation: Long) {
        synchronized(overflowLock) {
            overflowWatermarks[hostId]?.let { hints ->
                hints.entries.removeIf { it.key.generation != generation }
                if (hints.isEmpty()) overflowWatermarks.remove(hostId)
            }
            val recovery = hostOverflowRecovery[hostId]
            if (recovery?.generation != generation) {
                hostOverflowRecovery.remove(hostId)
                hostOverflowRecoveryTokens.remove(hostId)
                hostOverflowRefreshRequested.remove(hostId)
            }
            if (hostStreamGapGenerations[hostId] != generation) {
                hostStreamGapGenerations.remove(hostId)
            }
        }
    }

    private suspend fun consumeHostLane(hostId: HostId, lane: HostSyncLane) {
        try {
            var pending: HostLaneItem? = null
            while (true) {
                val first = pending ?: lane.queue.receiveCatching().getOrNull() ?: return
                pending = null
                val batch = mutableListOf(first)
                if (first is HostLaneItem.Event && !first.value.entry.requiresImmediatePersistence()) {
                    delay(LIVE_EVENT_BATCH_MILLIS)
                }
                while (batch.size < LIVE_EVENT_BATCH_SIZE) {
                    val next = lane.queue.tryReceive().getOrNull() ?: break
                    batch += next
                    if (
                        next is HostLaneItem.Watermark ||
                        (next is HostLaneItem.Event && next.value.entry.requiresImmediatePersistence())
                    ) {
                        break
                    }
                }
                processHostLaneBatch(hostId, batch)
                // Drain bounded overflow hints at every microbatch boundary.  Waiting for an
                // empty queue lets a continuously busy Host postpone its authoritative recovery
                // forever.
                drainOverflowHints(hostId)
                pending = lane.queue.tryReceive().getOrNull()
            }
        } finally {
            lane.queue.close()
            hostLaneLocks[hostId]?.let { lock ->
                synchronized(lock) { hostLanes.remove(hostId, lane) }
            }
        }
    }

    private suspend fun processHostLaneBatch(hostId: HostId, batch: List<HostLaneItem>) {
        var events = mutableListOf<NativeSessionEvent>()
        suspend fun flushEvents() {
            if (events.isEmpty()) return
            val current = events
            events = mutableListOf()
            try {
                applyLiveEventBatch(current)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                markSyncFailure(hostId, error)
            }
        }
        for (item in batch) {
            when (item) {
                is HostLaneItem.Event -> {
                    val previousRef = events.firstOrNull()?.ref
                    if (previousRef != null && previousRef != item.value.ref) flushEvents()
                    events += item.value
                }

                is HostLaneItem.Watermark -> {
                    flushEvents()
                    try {
                        applyWatermark(item.value)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        markSyncFailure(hostId, error)
                    }
                }
            }
        }
        flushEvents()
    }

    private suspend fun drainOverflowHints(hostId: HostId) {
        val drained: List<NativeSessionWatermark>
        synchronized(overflowLock) {
            drained = overflowWatermarks.remove(hostId).orEmpty().map { (key, sequence) ->
                NativeSessionWatermark(key.ref, key.generation, sequence)
            }
        }
        for (watermark in drained) {
            try {
                // This hint exists because a bounded live lane lost data for this exact ref. It is
                // a targeted repair signal, unlike the ordinary subscription watermark below.
                deferredColdUnknownSessionGenerations.remove(watermark.ref, watermark.generation)
                applyWatermark(watermark)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(overflowLock) {
                    val hints = overflowWatermarks.getOrPut(hostId) { LinkedHashMap() }
                    val key = OverflowWatermarkKey(watermark.ref, watermark.generation)
                    val previous = hints[key]
                    if (previous != null) {
                        hints[key] = maxOf(previous, watermark.lastSeq)
                    } else if (hints.size < HOST_OVERFLOW_HINT_CAPACITY) {
                        hints[key] = watermark.lastSeq
                    } else {
                        hints.clear()
                    }
                    markHostOverflowRecoveryLocked(hostId, watermark.generation)
                }
                markSyncFailure(hostId, error)
            }
        }
        val recovery = synchronized(overflowLock) { hostOverflowRecovery[hostId] }
        if (
            recovery != null &&
            hostId in enabledHosts.value &&
            isCurrent(hostId, recovery.generation)
        ) {
            // Only the Host worker performs directory recovery. Never await network IO on
            // the live lane, or let a concurrent caller mistake an in-flight refresh for success.
            hostGenerations.remove(hostId, recovery.generation)
            ensureHostWorker(hostId)
        }
    }

    private suspend fun refreshOverflowHost(
        hostId: HostId,
        recovery: HostOverflowRecovery,
    ): HostRefreshResult {
        val shouldAttempt = synchronized(overflowLock) {
            val current = hostOverflowRecovery[hostId]
            if (current == null || current.generation != recovery.generation) {
                false
            } else if (hostOverflowRefreshRequested[hostId] == current.token) {
                false
            } else {
                hostOverflowRefreshRequested[hostId] = current.token
                true
            }
        }
        if (!shouldAttempt) return HostRefreshResult.SUCCESS
        val result: HostRefreshResult? = try {
            runtimes.refreshAndAwait(hostId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HostRefreshResult.FAILED
        }
        if (result != HostRefreshResult.SUCCESS) {
            synchronized(overflowLock) {
                val current = hostOverflowRecovery[hostId]
                if (current?.generation == recovery.generation && current.token == recovery.token) {
                    hostOverflowRefreshRequested.remove(hostId)
                }
            }
        }
        return result ?: HostRefreshResult.FAILED
    }

    private fun scheduleOverflowRecoveryRetry(hostId: HostId, generation: Long) {
        if (!isCurrent(hostId, generation) || hostId !in enabledHosts.value) return
        hostGenerations.remove(hostId, generation)
        val previous = baselineRetryAttempts[hostId]
        val attempt = if (previous?.first == generation) previous.second + 1 else 1
        baselineRetryAttempts[hostId] = generation to attempt
        scheduleBaselineRetry(hostId, generation, attempt)
    }

    private fun currentOverflowRecovery(hostId: HostId, generation: Long): HostOverflowRecovery? = synchronized(overflowLock) {
        hostOverflowRecovery[hostId]?.takeIf { it.generation == generation }
    }

    private suspend fun synchronizeHost(hostId: HostId) {
        if (isInteractive(hostId)) return
        val runtime = runtimes.snapshot.value.hosts[hostId] ?: return
        if (runtime.phase != HostConnectionPhase.ONLINE || runtime.generation <= 0L) return
        if (failedGenerations[hostId] == runtime.generation) return
        while (true) {
            if (hostGenerations[hostId] != runtime.generation && baselineRetryJobs[hostId]?.isActive != true) {
                val recovery = currentOverflowRecovery(hostId, runtime.generation)
                if (
                    recovery != null &&
                    synchronized(overflowLock) { hostOverflowRefreshRequested[hostId] != recovery.token }
                ) {
                    when (refreshOverflowHost(hostId, recovery)) {
                        HostRefreshResult.SUCCESS -> Unit

                        HostRefreshResult.FAILED -> {
                            scheduleOverflowRecoveryRetry(hostId, runtime.generation)
                            return
                        }

                        HostRefreshResult.NOT_CURRENT -> return
                    }
                }
                val recoveryTokenAtBaselineStart = synchronized(overflowLock) {
                    hostOverflowRecovery[hostId]
                        ?.takeIf { it.generation == runtime.generation }
                        ?.token
                }
                when (establishBaseline(hostId, runtime.generation)) {
                    BaselineResult.ESTABLISHED -> {
                        clearBaselineRetry(hostId)
                        val recoveryPending = synchronized(overflowLock) {
                            val recovery = hostOverflowRecovery[hostId]
                            if (
                                recoveryTokenAtBaselineStart != null &&
                                recovery?.generation == runtime.generation &&
                                recovery.token == recoveryTokenAtBaselineStart &&
                                hostOverflowRefreshRequested[hostId] == recoveryTokenAtBaselineStart
                            ) {
                                hostOverflowRecovery.remove(hostId)
                                hostOverflowRecoveryTokens.remove(hostId)
                                hostOverflowRefreshRequested.remove(hostId)
                            }
                            val pending = hostOverflowRecovery[hostId]?.generation == runtime.generation
                            if (pending) {
                                hostGenerations.remove(hostId, runtime.generation)
                            } else {
                                hostGenerations[hostId] = runtime.generation
                            }
                            pending
                        }
                        if (recoveryPending) ensureHostWorker(hostId)
                        failedGenerations.remove(hostId)
                        interactionRefresh.trySend(Unit)
                    }

                    BaselineResult.RETRY -> {
                        failedGenerations.remove(hostId)
                        val previous = baselineRetryAttempts[hostId]
                        val attempt = if (previous?.first == runtime.generation) previous.second + 1 else 1
                        baselineRetryAttempts[hostId] = runtime.generation to attempt
                        scheduleBaselineRetry(hostId, runtime.generation, attempt)
                        // A missing notification baseline must not suspend content synchronization.
                    }

                    BaselineResult.UNSUPPORTED -> {
                        clearBaselineRetry(hostId)
                        failedGenerations[hostId] = runtime.generation
                        pendingLiveEvents.keys.removeIf { it.hostId == hostId }
                        return
                    }
                }
            }
            if (isInteractive(hostId)) return
            val current = runtimes.snapshot.value.hosts[hostId] ?: return
            if (current.phase != HostConnectionPhase.ONLINE || current.generation != runtime.generation) return
            // The negotiated v3 adapter resolves valid child rows through the official
            // parent/child address. Only a catalog-diagnostic child that has already returned a
            // stable 400 is quarantined; never filter all origin=subagent rows.
            val allSessions = current.sessions.filterNot { it.ref.sessionId in current.archivedSessionIds }
            val unavailableCount = allSessions.count { unavailableSessionGenerations[it.ref] == runtime.generation }
            val sessions = allSessions.filterNot { unavailableSessionGenerations[it.ref] == runtime.generation }
            if (sessions.isEmpty()) {
                if (hostGenerations[hostId] == runtime.generation) {
                    val status = _pluginStatuses.value[hostId] ?: SessionSyncPluginStatus()
                    updatePluginStatus(
                        hostId,
                        status.copy(
                            phase = SessionSyncPluginPhase.AVAILABLE,
                            detail = if (unavailableCount > 0) "session_unavailable" else "caught_up",
                        ),
                    )
                }
                return
            }
            val selected = selectedConversation.value
            // A cold unknown row has no durable cursor and no local latest page. It is intentionally
            // absent from background tail/backfill work until a real event or an explicit foreground
            // read opts this exact session in. The live lane remains independent of this filter.
            // Read the host's durable cursors once so a large caught-up directory does not reopen
            // the history-epoch journal once per session just to discover that no tail work exists.
            val syncStates = cache.listSyncStates(hostId.value).associateBy { it.sessionId }
            val ordered = orderSessionsForTailSync(
                sessions
                    .filterNot { deferredColdUnknownSessionGenerations[it.ref] == runtime.generation }
                    .filterNot { session ->
                        val state = syncStates[session.ref.sessionId]
                        forcedSessionSyncGenerations[session.ref] != runtime.generation &&
                            state?.historyComplete == true &&
                            state.lastAppliedSeq >= state.lastKnownServerSeq &&
                            // A retained live suffix is work even when the durable cursor still
                            // appears caught up after a bounded legacy write was rejected.
                            pendingLiveEvents[session.ref].isNullOrEmpty()
                    },
                selected,
            )
            var didWork = false
            var hadFailure = false
            var hadUnavailableSession = unavailableCount > 0
            for (session in ordered) {
                if (isInteractive(hostId) || shouldYieldForBaselineRetry(hostId, runtime.generation)) return
                try {
                    val result = synchronizeTail(session.ref, runtime.generation)
                    if (result != null) {
                        didWork = result || didWork
                        clearSessionRetry(session.ref, runtime.generation)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (markSessionSyncFailure(session, runtime.generation, error)) {
                        hadUnavailableSession = true
                    } else {
                        hadFailure = true
                    }
                }
            }
            // Older pages are a user-open operation. Keep the existing selected-session path, but
            // do not let every non-selected cached conversation become a background history crawl.
            for (session in ordered.filter { it.ref == selected }) {
                if (isInteractive(hostId) || shouldYieldForBaselineRetry(hostId, runtime.generation)) return
                try {
                    val result = backfillOneHistoryPage(session.ref, runtime.generation)
                    if (result != null) {
                        didWork = result || didWork
                        clearSessionRetry(session.ref, runtime.generation)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (markSessionSyncFailure(session, runtime.generation, error)) {
                        hadUnavailableSession = true
                    } else {
                        hadFailure = true
                    }
                }
            }
            // Legacy pages remain independently readable. Never collect and decrypt every page in
            // the always-on sync worker: long conversations can otherwise exhaust the Android heap
            // and stop all subsequent desktop-to-phone updates for this Host.
            if (!didWork || hadFailure) {
                val states = cache.listSyncStates(hostId.value)
                    .filter { saved -> sessions.any { it.ref.sessionId == saved.sessionId } }
                val status = _pluginStatuses.value[hostId]
                if (status?.installedProtocol != null && hostGenerations[hostId] == runtime.generation) {
                    val detail = when {
                        hadUnavailableSession -> "session_unavailable"
                        hadFailure -> "session_sync_error"
                        states.any { it.lastAppliedSeq < it.lastKnownServerSeq } -> "catching_up"
                        states.any { !it.historyComplete } -> "backfilling"
                        else -> "caught_up"
                    }
                    if (!hadFailure) contentRetryAttempts.remove(hostId)
                    updatePluginStatus(hostId, status.copy(phase = SessionSyncPluginPhase.AVAILABLE, detail = detail))
                }
                return
            }
        }
    }

    private fun ensureHostWorker(hostId: HostId) {
        if (
            workerSchedulingStopped.get() || scope.coroutineContext[Job]?.isActive != true ||
            hostId !in enabledHosts.value ||
            isInteractive(hostId)
        ) {
            return
        }
        val lock = hostWorkerLocks.computeIfAbsent(hostId) { Any() }
        synchronized(lock) {
            if (
                workerSchedulingStopped.get() || scope.coroutineContext[Job]?.isActive != true ||
                hostId !in enabledHosts.value ||
                isInteractive(hostId)
            ) {
                return
            }
            val wakeup = hostWorkerWakeups.computeIfAbsent(hostId) { HostWorkerWakeupGate() }
            // A LAZY Job is not active until start(), but it is already the host's registered
            // worker.  Check registration under the same gate as insertion to avoid duplicates.
            if (hostWorkers.containsKey(hostId)) {
                wakeup.request()
                return
            }
            val runtimeGeneration = runtimes.snapshot.value.hosts[hostId]?.generation
            val retryJob = baselineRetryJobs[hostId]
            if (retryJob != null && baselineRetryGenerations[hostId] != runtimeGeneration) {
                retryJob.cancel()
                baselineRetryJobs.remove(hostId, retryJob)
                baselineRetryGenerations.remove(hostId)
            }
            lateinit var job: Job
            job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                var cancelled = false
                try {
                    synchronizeHost(hostId)
                } catch (cancellation: CancellationException) {
                    cancelled = true
                    throw cancellation
                } catch (error: Exception) {
                    markSyncFailure(hostId, error)
                } finally {
                    val lock = hostWorkerLocks.computeIfAbsent(hostId) { Any() }
                    val completion = synchronized(lock) {
                        if (!hostWorkers.remove(hostId, job)) {
                            null
                        } else {
                            val wasCancelled = cancelled || job.isCancelled
                            wasCancelled to wakeup.workerFinished(job, wasCancelled)
                        }
                    }
                    if (completion != null) {
                        val wasCancelled = completion.first
                        val followUp = completion.second
                        val runtime = runtimes.snapshot.value.hosts[hostId]
                        if (!wasCancelled && runtime?.phase == HostConnectionPhase.ONLINE &&
                            hostId in enabledHosts.value && hostGenerations[hostId] != runtime.generation &&
                            !followUp && failedGenerations[hostId] != runtime.generation && baselineRetryJobs[hostId]?.isActive != true
                        ) {
                            scheduleBaselineRetry(hostId, runtime.generation, baselineRetryAttempts[hostId]?.second ?: 1)
                        }
                        if (followUp) ensureHostWorker(hostId)
                    }
                }
            }
            check(wakeup.register(job)) { "host worker wakeup gate already has a registered worker" }
            hostWorkers[hostId] = job
            job.start()
        }
    }

    private fun cancelHostWorker(hostId: HostId) {
        val lock = hostWorkerLocks.computeIfAbsent(hostId) { Any() }
        synchronized(lock) {
            hostWorkers.remove(hostId)?.cancel()
            hostWorkerWakeups.remove(hostId)?.clear()
        }
    }

    private fun shouldYieldForBaselineRetry(hostId: HostId, generation: Long): Boolean = baselineRetryShouldYield(
        hostGeneration = hostGenerations[hostId],
        generation = generation,
        retryJobActive = baselineRetryJobs[hostId]?.isActive == true,
    )

    private suspend fun backfillOneHistoryPage(ref: DshSessionRef, generation: Long): Boolean? {
        val ownerMutex = mutex(ref)
        if (!ownerMutex.tryLock()) return null
        return try {
            backfillOneHistoryPageLocked(ref, generation)
        } finally {
            ownerMutex.unlock()
        }
    }

    private suspend fun backfillOneHistoryPageLocked(ref: DshSessionRef, generation: Long): Boolean {
        val operationEpoch = historyEpochLease(ref.hostId)
        if (!isHistoryEpochLeaseCurrent(ref.hostId, operationEpoch)) return false
        val initial = cache.getSyncState(ref.hostId.value, ref.sessionId) ?: return false
        if (!initial.historyComplete && initial.oldestCachedSeq == 0L) {
            val oldest = cache.earliestLatestHistorySequenceIfBounded(ref.hostId.value, ref.sessionId)
                ?: return false
            return cache.saveSyncState(
                initial.copy(oldestCachedSeq = oldest, updatedAt = System.currentTimeMillis()),
                expectedHistoryEpoch = operationEpoch,
            )
        }
        if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId)) return false
        val state = cache.getSyncState(ref.hostId.value, ref.sessionId) ?: return false
        if (state.historyComplete) return false
        val cursor = state.nextHistoryBackfillCursor() ?: return false
        val requestEpoch = historyEpochLease(ref.hostId)
        val page = when (val result = runtimes.history(ref, cursor)) {
            is DshApiResult.Success -> result.value
            is DshApiResult.Failure -> throw result.error.toSyncContentException("history_request_failed")
        }
        if (!isCurrent(ref.hostId, generation) || !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return false
        val sequences = page.entries.mapNotNull(DshHistoryEntry::serverSeq)
        val oldest = sequences.minOrNull()
        if (page.hasMore && (oldest == null || oldest >= cursor)) throw SyncContentException("history_cursor_stalled")
        if (!cache.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = ref.hostId.value,
                    sessionId = ref.sessionId,
                    pageKey = "before:$cursor",
                    beforeSeq = cursor.toLong(),
                    hasMore = page.hasMore,
                    entriesJson = page.entries.toEntriesJson(),
                    projectionsJson = page.projectionsJson,
                ),
                expectedHistoryEpoch = requestEpoch,
            )
        ) {
            // A recovery spool is authoritative for this owner. Defer without advancing the
            // backfill cursor or history-complete flag; its next round will retry after recovery.
            return false
        }
        if (!cache.saveSyncState(
                state.copy(
                    oldestCachedSeq = minOfNullable(state.oldestCachedSeq, oldest),
                    historyComplete = !page.hasMore,
                    updatedAt = System.currentTimeMillis(),
                ),
                expectedHistoryEpoch = requestEpoch,
            )
        ) {
            return false
        }
        return true
    }

    private fun scheduleBaselineRetry(hostId: HostId, generation: Long, attempt: Int) {
        baselineRetryJobs.remove(hostId)?.cancel()
        baselineRetryGenerations[hostId] = generation
        lateinit var job: Job
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                delay(baselineRetryDelayMillis(attempt))
                val runtime = runtimes.snapshot.value.hosts[hostId]
                if (baselineRetryJobs[hostId] === job) {
                    val eligible =
                        hostId in enabledHosts.value &&
                            runtime?.phase == HostConnectionPhase.ONLINE &&
                            runtime.generation == generation &&
                            hostGenerations[hostId] != generation
                    if (eligible) {
                        // Keep the retry registered while waking an active worker, so its
                        // safe-boundary check cannot schedule a replacement retry in the tiny
                        // remove-before-request window.  If no worker is active, remove first so
                        // the newly started worker enters establishBaseline immediately.
                        val lock = hostWorkerLocks.computeIfAbsent(hostId) { Any() }
                        synchronized(lock) {
                            if (baselineRetryJobs[hostId] === job) {
                                val workerActive = hostWorkers.containsKey(hostId)
                                if (workerActive) ensureHostWorker(hostId)
                                baselineRetryJobs.remove(hostId, job)
                                baselineRetryGenerations.remove(hostId, generation)
                                if (!workerActive) ensureHostWorker(hostId)
                            }
                        }
                    } else {
                        baselineRetryJobs.remove(hostId, job)
                        baselineRetryGenerations.remove(hostId, generation)
                    }
                }
            } finally {
                baselineRetryJobs.remove(hostId, job)
                baselineRetryGenerations.remove(hostId, generation)
            }
        }
        baselineRetryJobs[hostId] = job
        job.start()
    }

    private fun clearBaselineRetry(hostId: HostId) {
        baselineRetryJobs.remove(hostId)?.cancel()
        baselineRetryGenerations.remove(hostId)
        baselineRetryAttempts.remove(hostId)
    }

    private data class HistoryEpochReplacement(
        val changed: Boolean,
        val baselineSessionIds: Set<String>,
    )

    private fun setPendingHistoryEpoch(hostId: HostId, generation: Long, epoch: String) {
        if (!isCurrent(hostId, generation)) return
        pendingHistoryEpochs.compute(hostId) { _, current ->
            if (current == null || generation >= current.generation) {
                PendingHistoryEpoch(generation, epoch)
            } else {
                current
            }
        }
    }

    private fun clearPendingHistoryEpochIfSatisfied(hostId: HostId, generation: Long, epoch: String) {
        if (!isCurrent(hostId, generation)) return
        pendingHistoryEpochs.computeIfPresent(hostId) { _, current ->
            if (current.generation < generation ||
                (current.generation == generation && current.epoch == epoch)
            ) {
                null
            } else {
                current
            }
        }
    }

    /**
     * A changed epoch invalidates every stored cursor, but it must not turn an upgrade into a
     * host-wide history crawl. Only a selected session, a locally cached tail, or a concrete
     * pending gap can spend one of the bounded cursor-free baseline reads. All other sessions
     * become cold unknowns and retain old bodies only through the cache fallback manifest.
     */
    private suspend fun replaceHistoryEpochIfNeeded(
        hostId: HostId,
        generation: Long,
        descriptionEpoch: String,
        descriptionEpochMode: String,
        snapshot: com.dsh.t.remote.model.DshSessionSyncSnapshot,
    ): HistoryEpochReplacement? {
        if (descriptionEpoch.isBlank()) return null
        if (!isCurrent(hostId, generation)) return null
        val active = cache.activeHistoryEpoch(hostId.value)
        if (!isCurrent(hostId, generation)) return null
        activeHistoryEpochs[hostId] = active
        if (active == descriptionEpoch) {
            clearPendingHistoryEpochIfSatisfied(hostId, generation, descriptionEpoch)
            return HistoryEpochReplacement(changed = false, baselineSessionIds = emptySet())
        }
        if (descriptionEpoch != DSH_HISTORY_EPOCH_LEGACY && descriptionEpochMode != DSH_HISTORY_EPOCH_MODE) return null
        if (descriptionEpoch == DSH_HISTORY_EPOCH_LEGACY && descriptionEpochMode != DSH_HISTORY_EPOCH_MODE_LEGACY) return null

        val runtime = runtimes.snapshot.value.hosts[hostId]
        val archived = runtime?.archivedSessionIds.orEmpty()
        val items = snapshot.sessions.filterNot { it.ref.sessionId in archived }
        val selected = selectedConversation.value
        data class Candidate(
            val item: com.dsh.t.remote.model.DshSessionSyncSnapshotItem,
            val selected: Boolean,
            val pendingLive: Boolean,
            val concreteGap: Boolean,
            val cached: Boolean,
        )

        val candidates = buildList {
            items.forEach { item ->
                val state = cache.getSyncState(hostId.value, item.ref.sessionId)
                val hasLatest = cache.hasHistoryPage(hostId.value, item.ref.sessionId, LATEST_PAGE)
                val selectedNow = item.ref == selected
                val pendingLive = !pendingLiveEvents[item.ref].isNullOrEmpty()
                val concreteGap = state != null && (
                    state.lastAppliedSeq < state.lastKnownServerSeq ||
                        (item.authoritative && state.lastAppliedSeq < item.lastSeq)
                    )
                val cached = hasLatest || state?.lastAppliedSeq?.let { it >= 0L } == true
                if (selectedNow || pendingLive || concreteGap || cached) {
                    add(Candidate(item, selectedNow, pendingLive, concreteGap, cached))
                }
            }
        }.sortedWith(
            compareByDescending<Candidate> { it.selected }
                .thenByDescending { it.pendingLive }
                .thenByDescending { it.concreteGap }
                .thenByDescending { it.cached }
                .thenBy { it.item.ref.sessionId },
        ).take(HISTORY_EPOCH_BASELINE_REQUEST_LIMIT)

        val preparation = cache.beginHistoryEpochReplacement(hostId.value, descriptionEpoch)
            ?: return HistoryEpochReplacement(changed = false, baselineSessionIds = emptySet())
        if (!isCurrent(hostId, generation)) return null
        setPendingHistoryEpoch(hostId, generation, descriptionEpoch)
        run {
            val baselines = mutableListOf<DshHistoryEpochBaseline>()
            for (candidate in candidates) {
                val item = candidate.item
                if (!isCurrent(hostId, generation)) return null
                val page = when (val result = runtimes.history(item.ref)) {
                    is DshApiResult.Success -> result.value

                    // A single stale/unknown session must not hold the new host epoch hostage.
                    is DshApiResult.Failure -> continue
                }
                if (!isCurrent(hostId, generation)) return null
                val sequences = page.entries.mapNotNull(DshHistoryEntry::serverSeq)
                if (sequences.size != page.entries.size || sequences.isEmpty()) continue
                val latest = sequences.maxOrNull() ?: continue
                if (item.authoritative && item.lastSeq >= 0L && latest != item.lastSeq) continue
                baselines += DshHistoryEpochBaseline(
                    cacheWrite = DshHistoryCacheWrite(
                        hostId = hostId.value,
                        sessionId = item.ref.sessionId,
                        entries = page.entries,
                        hasMore = page.hasMore,
                        projectionsJson = page.projectionsJson,
                    ),
                    syncState = DshSessionSyncState(
                        hostId = hostId.value,
                        sessionId = item.ref.sessionId,
                        lastAppliedSeq = latest,
                        lastKnownServerSeq = if (item.authoritative) maxOf(item.lastSeq, latest) else latest,
                        oldestCachedSeq = sequences.minOrNull(),
                        historyComplete = !page.hasMore,
                        generation = generation,
                        snapshotId = snapshot.snapshotId,
                        baselineSeq = latest,
                        baselineEstablished = true,
                        // Rebuilding must never create a completion notification for old events.
                        lastNotifiedSeq = latest,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            if (!isCurrent(hostId, generation)) return null
            if (!cache.stageHistoryEpochBaseline(preparation, baselines)) return null
            if (!isCurrent(hostId, generation)) return null
            if (!cache.commitHistoryEpochBaseline(preparation)) return null
            if (!isCurrent(hostId, generation)) return null

            val baselineIds = cache.listSyncStates(hostId.value)
                .asSequence()
                .filter { state ->
                    state.generation == generation &&
                        state.snapshotId == snapshot.snapshotId &&
                        state.baselineEstablished
                }
                .mapTo(linkedSetOf()) { it.sessionId }
            if (!isCurrent(hostId, generation)) return null
            activeHistoryEpochs[hostId] = descriptionEpoch
            clearPendingHistoryEpochIfSatisfied(hostId, generation, descriptionEpoch)
            items.forEach { item ->
                val ref = item.ref
                if (ref.sessionId in baselineIds) {
                    baselineReadyGenerations[ref] = generation
                    deferredColdUnknownSessionGenerations.remove(ref, generation)
                } else if (ref != selectedConversation.value && pendingLiveEvents[ref].isNullOrEmpty()) {
                    // Includes unrequested cold rows and an unselected candidate whose fetch
                    // failed. Neither may use an old Room cursor in the new epoch.
                    deferredColdUnknownSessionGenerations[ref] = generation
                } else {
                    deferredColdUnknownSessionGenerations.remove(ref, generation)
                }
            }
            return HistoryEpochReplacement(changed = true, baselineSessionIds = baselineIds)
        }
    }

    private suspend fun establishBaseline(hostId: HostId, generation: Long): BaselineResult {
        val startedAt = System.nanoTime()
        updatePluginStatus(hostId, (_pluginStatuses.value[hostId] ?: SessionSyncPluginStatus()).copy(phase = SessionSyncPluginPhase.CHECKING))
        val description = when (val result = runtimes.sessionSyncDescription(hostId)) {
            is DshApiResult.Success -> result.value

            is DshApiResult.Failure -> {
                val failure = result.error.sessionSyncBaselineFailure()
                Timber.i("Session sync baseline unavailable hostId=%s failure=%s", hostId.value, failure)
                updatePluginStatus(
                    hostId,
                    SessionSyncPluginStatus(
                        if (failure == SessionSyncBaselineFailure.MISSING) {
                            SessionSyncPluginPhase.MISSING
                        } else {
                            SessionSyncPluginPhase.ERROR
                        },
                    ),
                )
                return if (failure == SessionSyncBaselineFailure.MISSING) {
                    BaselineResult.UNSUPPORTED
                } else {
                    BaselineResult.RETRY
                }
            }
        }
        if (!(
                (description.protocolVersion == REQUIRED_PROTOCOL && description.capability == REQUIRED_CAPABILITY) ||
                    (description.protocolVersion == 3 && description.capability == "mobile-session-sync-v3")
                )
        ) {
            Timber.w("Session sync plugin incompatible hostId=%s protocol=%d", hostId.value, description.protocolVersion)
            updatePluginStatus(
                hostId,
                SessionSyncPluginStatus(SessionSyncPluginPhase.INCOMPATIBLE, description.protocolVersion),
            )
            return BaselineResult.UNSUPPORTED
        }
        // Fence every content lane as soon as a valid negotiated epoch differs from the durable
        // active epoch. The snapshot may fail or disagree, but an old cursor is already unsafe.
        if (!isCurrent(hostId, generation)) return BaselineResult.RETRY
        val activeEpoch = historyEpochLease(hostId)
        if (!isCurrent(hostId, generation)) return BaselineResult.RETRY
        if (description.historyEpoch == activeEpoch) {
            clearPendingHistoryEpochIfSatisfied(hostId, generation, description.historyEpoch)
        } else {
            setPendingHistoryEpoch(hostId, generation, description.historyEpoch)
        }
        val snapshot = when (val result = runtimes.sessionSyncSnapshot(hostId)) {
            is DshApiResult.Success -> result.value

            is DshApiResult.Failure -> {
                updatePluginStatus(hostId, SessionSyncPluginStatus(SessionSyncPluginPhase.ERROR, description.protocolVersion))
                diagnosticLog.record(
                    "runtime", "sync_snapshot", "failed", hostId = hostId.value,
                    generation = generation, phase = "snapshot", errorClass = result.error.javaClass.simpleName,
                    durationMs = (System.nanoTime() - startedAt) / 1_000_000,
                    attempt = (baselineRetryAttempts[hostId]?.second ?: 0) + 1,
                )
                // A snapshot timeout may expose a stale SSH carrier. Content/RPC failures alone
                // never reconnect a Host; only a second, generation-scoped transport probe does.
                val error = result.error
                if (error is DshApiError.Transport && error.statusCode == null && error.cause is InterruptedIOException) {
                    val health = runtimes.probeCurrentHostHealth(hostId, generation)
                    if (
                        health is HostHealthProbeResult.Unhealthy &&
                        health.generation == generation && health.reasonCode in setOf("timeout", "transport")
                    ) {
                        runtimes.requestReconnect(hostId, generation, "snapshot_transport_unhealthy", urgent = false)
                    }
                }
                return BaselineResult.RETRY
            }
        }
        if (!isCurrent(hostId, generation)) return BaselineResult.RETRY
        if (snapshot.protocolVersion != description.protocolVersion) {
            updatePluginStatus(
                hostId,
                SessionSyncPluginStatus(SessionSyncPluginPhase.INCOMPATIBLE, snapshot.protocolVersion),
            )
            return BaselineResult.UNSUPPORTED
        }
        if (
            snapshot.historyEpoch != description.historyEpoch ||
            snapshot.historyEpochMode != description.historyEpochMode
        ) {
            updatePluginStatus(hostId, SessionSyncPluginStatus(SessionSyncPluginPhase.ERROR, description.protocolVersion))
            return BaselineResult.RETRY
        }
        val replacement = replaceHistoryEpochIfNeeded(
            hostId = hostId,
            generation = generation,
            descriptionEpoch = description.historyEpoch,
            descriptionEpochMode = description.historyEpochMode,
            snapshot = snapshot,
        )
        if (replacement == null) {
            updatePluginStatus(hostId, SessionSyncPluginStatus(SessionSyncPluginPhase.CHECKING, description.protocolVersion))
            return BaselineResult.RETRY
        }
        if (pendingHistoryEpochs.containsKey(hostId)) return BaselineResult.RETRY
        // The repository published only these cursor-free target baselines. Leave all remaining
        // snapshot rows unknown instead of recreating old cursor state from the new catalog.
        val migratedSessionIds = replacement.baselineSessionIds.takeIf { replacement.changed }
        var pendingCount = 0
        for (item in snapshot.sessions) {
            if (migratedSessionIds != null && item.ref.sessionId !in migratedSessionIds) continue
            val refMutex = mutex(item.ref)
            // A live/content owner may be holding this ref while the snapshot is established.
            // Keep unrelated sessions moving; this item remains pending for the next baseline.
            if (!refMutex.tryLock()) {
                pendingCount++
                continue
            }
            try {
                if (!isCurrent(hostId, generation)) return BaselineResult.RETRY
                val old = cache.getSyncState(hostId.value, item.ref.sessionId)
                    ?: DshSessionSyncState(hostId.value, item.ref.sessionId)
                val ready = baselineReadyGenerations[item.ref] == generation
                // An unknown row with no known tail gap can remain deferred even when its local
                // latest page exists; the durable cursor is preserved while the notification
                // baseline stays unknown.
                val coldUnknown = description.protocolVersion == 3 &&
                    item.ref != selectedConversation.value &&
                    !item.authoritative &&
                    !hasKnownTailGap(old) &&
                    pendingLiveEvents[item.ref].isNullOrEmpty()
                if (coldUnknown) {
                    deferredColdUnknownSessionGenerations[item.ref] = generation
                } else {
                    deferredColdUnknownSessionGenerations.remove(item.ref, generation)
                }
                val isolatedUnknown = !item.authoritative && (
                    unavailableSessionGenerations[item.ref] == generation ||
                        coldUnknown
                    )
                val updated = old.withSnapshotBaseline(
                    generation,
                    snapshot.snapshotId,
                    item.lastSeq,
                    item.authoritative,
                    ready,
                )
                saveProgress(updated, description.historyEpoch)
                if (updated.baselineEstablished) {
                    baselineReadyGenerations[item.ref] = generation
                } else if (!isolatedUnknown) {
                    pendingCount++
                }
            } finally {
                refMutex.unlock()
            }
        }
        val runtime = runtimes.snapshot.value.hosts[hostId]
        val snapshotRefs = snapshot.sessions.mapTo(linkedSetOf()) { it.ref }
        if (description.protocolVersion == 3 && runtime?.generation == generation) {
            // A partial catalog can omit a runtime row. Apply the same deferred-unknown rule to
            // omitted rows, including rows with a cached latest page but no known tail gap.
            runtime.sessions
                .filterNot { it.ref.sessionId in runtime.archivedSessionIds }
                .filterNot { it.ref in snapshotRefs }
                .forEach { session ->
                    if (session.ref != selectedConversation.value &&
                        !hasKnownTailGap(cache.getSyncState(hostId.value, session.ref.sessionId)) &&
                        pendingLiveEvents[session.ref].isNullOrEmpty()
                    ) {
                        deferredColdUnknownSessionGenerations[session.ref] = generation
                    } else {
                        deferredColdUnknownSessionGenerations.remove(session.ref, generation)
                    }
                }
        }
        val isolatedPartialReady = runtime != null && runtime.generation == generation && canEstablishHostWithIsolatedUnknowns(
            protocolVersion = description.protocolVersion,
            capability = description.capability,
            snapshot = snapshot,
            runtimeSessions = runtime.sessions,
            archivedSessionIds = runtime.archivedSessionIds,
            generation = generation,
            isIsolated = { ref, currentGeneration ->
                unavailableSessionGenerations[ref] == currentGeneration ||
                    deferredColdUnknownSessionGenerations[ref] == currentGeneration
            },
        )
        val baselineComplete = pendingCount == 0 && (!snapshot.partial || isolatedPartialReady)
        updatePluginStatus(
            hostId,
            SessionSyncPluginStatus(
                if (baselineComplete) SessionSyncPluginPhase.AVAILABLE else SessionSyncPluginPhase.CHECKING,
                description.protocolVersion,
                detail = if (baselineComplete) "catching_up" else "baseline_pending",
            ),
        )
        diagnosticLog.record(
            "runtime",
            "sync_snapshot",
            if (baselineComplete) "success" else "unknown",
            hostId = hostId.value,
            generation = generation,
            phase = "baseline",
            count = pendingCount,
            durationMs = (System.nanoTime() - startedAt) / 1_000_000,
        )
        Timber.i("Session sync baseline hostId=%s sessions=%d pending=%d generation=%d", hostId.value, snapshot.sessions.size, pendingCount, generation)
        return if (baselineComplete) BaselineResult.ESTABLISHED else BaselineResult.RETRY
    }

    private fun hasKnownTailGap(state: DshSessionSyncState?): Boolean = state?.let {
        it.lastAppliedSeq < it.lastKnownServerSeq
    } == true

    private fun updatePluginStatus(hostId: HostId, status: SessionSyncPluginStatus) {
        _pluginStatuses.update { it + (hostId to status) }
    }

    private fun isHostSessionReady(ref: DshSessionRef, generation: Long): Boolean = baselineReadyGenerations[ref] == generation ||
        unavailableSessionGenerations[ref] == generation ||
        deferredColdUnknownSessionGenerations[ref] == generation

    private fun isInteractive(hostId: HostId): Boolean = synchronized(interactiveLock) {
        (interactiveRequests[hostId] ?: 0) > 0
    }

    private suspend fun synchronizeTail(ref: DshSessionRef, generation: Long): Boolean? {
        val ownerMutex = mutex(ref)
        if (!ownerMutex.tryLock()) return null
        return try {
            synchronizeTailLocked(ref, generation)
        } finally {
            ownerMutex.unlock()
        }
    }

    private suspend fun synchronizeTailLocked(ref: DshSessionRef, generation: Long): Boolean {
        if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId)) return false
        var state = contentState(ref, generation)
        val forceDelta = forcedSessionSyncGenerations[ref] == generation
        // A completed, caught-up state already proves that a usable latest page exists. Avoid
        // reopening the history-epoch journal for every such session during a Host round.
        if (!forceDelta && state.historyComplete && state.lastAppliedSeq >= state.lastKnownServerSeq) {
            drainPending(ref, generation, state)
            return false
        }
        val hasLatest = cache.hasHistoryPage(ref.hostId.value, ref.sessionId, LATEST_PAGE)
        if (hasLatest && state.lastAppliedSeq >= state.lastKnownServerSeq && !forceDelta) {
            drainPending(ref, generation, state)
            return false
        }
        if (!hasLatest) {
            val requestEpoch = historyEpochLease(ref.hostId)
            if (!isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return false
            val page = when (val result = runtimes.history(ref)) {
                is DshApiResult.Success -> result.value
                is DshApiResult.Failure -> throw result.error.toSyncContentException("history_request_failed")
            }
            if (!isCurrent(ref.hostId, generation) || !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return false
            state = persistLatestPage(ref, state, page, requestEpoch) ?: return false
            drainPending(ref, generation, state)
            return true
        }
        var changed = false
        while (isCurrent(ref.hostId, generation)) {
            if (isInteractive(ref.hostId)) return changed
            val beforeRequest = state.lastAppliedSeq
            val requestEpoch = historyEpochLease(ref.hostId)
            if (!isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return changed
            val delta = when (val result = runtimes.historyDelta(ref, state.lastAppliedSeq)) {
                is DshApiResult.Success -> result.value
                is DshApiResult.Failure -> throw result.error.toSyncContentException("delta_request_failed")
            }
            if (!isCurrent(ref.hostId, generation) || !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return changed
            if (delta.acknowledgedSeq != state.lastAppliedSeq) throw SyncContentException("delta_cursor_mismatch")
            if (delta.scanLimitReached) {
                return recoverDeltaFromHistory(ref, state, generation) || changed
            }
            if (!isContiguous(delta.entries, state.lastAppliedSeq)) throw SyncContentException("delta_gap")
            if (delta.entries.isNotEmpty()) {
                val accumulator = latestAccumulator()
                delta.entries.forEach { entry -> accumulator.appendLive(entry) }
                if (!saveLatest(ref, accumulator, delta.projectionsJson, requestEpoch)) return changed
                state = state.copy(
                    lastAppliedSeq = accumulator.lastSeq() ?: state.lastAppliedSeq,
                    lastKnownServerSeq = maxOf(state.lastKnownServerSeq, delta.lastSeq),
                    updatedAt = System.currentTimeMillis(),
                )
                saveProgress(state, requestEpoch)
                _appliedUpdates.emit(AppliedSessionUpdate(ref, generation, delta.entries))
                delta.entries.forEach { notifySemantic(ref, state, it, requestEpoch) }
                interactionRefresh.trySend(Unit)
                changed = true
            } else {
                state = state.copy(lastKnownServerSeq = maxOf(state.lastKnownServerSeq, delta.lastSeq), updatedAt = System.currentTimeMillis())
                saveProgress(state, requestEpoch)
            }
            state = drainPending(ref, generation, state)
            // Each persisted delta page is a safe hand-off point.  A retry that became due while
            // this long session was paging must not wait for the whole session/Host round.
            yield()
            if (shouldYieldForBaselineRetry(ref.hostId, generation)) return changed
            if (delta.caughtUp && state.lastAppliedSeq >= delta.lastSeq) return changed
            if (state.lastAppliedSeq <= beforeRequest) {
                Timber.w(
                    "Session delta made no progress hostId=%s generation=%d currentSeq=%d targetSeq=%d",
                    ref.hostId.value,
                    generation,
                    state.lastAppliedSeq,
                    delta.lastSeq,
                )
                throw SyncContentException("delta_cursor_stalled")
            }
        }
        return changed
    }

    private suspend fun applyLiveEventBatch(events: List<NativeSessionEvent>) {
        val ref = events.firstOrNull()?.ref ?: return
        mutex(ref).withLock {
            val pendingEpoch = pendingHistoryEpochs[ref.hostId]
            val activeEpoch = activeHistoryEpochs[ref.hostId]
                ?: cache.activeHistoryEpoch(ref.hostId.value).also { activeHistoryEpochs[ref.hostId] = it }
            var queuedForPendingEpoch = false
            var sawUnexpectedEpoch = false
            val currentEvents = events.filter { event ->
                if (pendingEpoch != null) {
                    if (event.historyEpoch == pendingEpoch.epoch) {
                        queue(event)
                        queuedForPendingEpoch = true
                    }
                    return@filter false
                }
                if (!historyEpochMatches(activeEpoch, event.historyEpoch)) {
                    sawUnexpectedEpoch = true
                    return@filter false
                }
                val eligible = event.ref.hostId in enabledHosts.value &&
                    failedGenerations[event.ref.hostId] != event.generation &&
                    isCurrent(event.ref.hostId, event.generation)
                if (eligible && event.entry.serverSeq() == null) {
                    rememberOverflow(event.ref, event.generation, null)
                    false
                } else {
                    eligible
                }
            }
            if (currentEvents.isEmpty()) {
                if (sawUnexpectedEpoch) {
                    // A late old frame or an unseen new epoch must never advance the active
                    // cursor. Force describe/snapshot before the next tail request.
                    hostGenerations.remove(ref.hostId)
                }
                if (queuedForPendingEpoch || sawUnexpectedEpoch) ensureHostWorker(ref.hostId)
                return@withLock
            }
            val generation = currentEvents.last().generation
            var state = contentState(ref, generation, activeEpoch)
            val accumulator = latestAccumulator()
            val appliedEntries = mutableListOf<DshHistoryEntry>()
            currentEvents.forEach { event ->
                val seq = event.entry.serverSeq()
                if (seq != null) {
                    // A real ordered event is sufficient to opt this exact session into recovery;
                    // no host-wide baseline or replay is needed.
                    deferredColdUnknownSessionGenerations.remove(event.ref, event.generation)
                }
                if (seq != null && seq <= state.lastAppliedSeq) return@forEach
                if (seq != null && baselineReadyGenerations[ref] != generation && notificationStageFor(event.entry) != null) {
                    val origins = liveNotificationOrigins.getOrPut(ref) { linkedSetOf() }
                    if (origins.size >= 512) origins.remove(origins.first())
                    origins.add(generation to seq)
                }
                if (seq != null) state = state.copy(lastKnownServerSeq = maxOf(state.lastKnownServerSeq, seq))
                if (seq != null && seq > state.lastAppliedSeq + 1L) {
                    queue(event)
                    return@forEach
                }
                when (val applied = accumulator.appendLive(event.entry)) {
                    is LiveAppendResult.Applied -> {
                        state = state.copy(
                            lastAppliedSeq = applied.seq,
                            lastKnownServerSeq = maxOf(state.lastKnownServerSeq, applied.seq),
                            updatedAt = System.currentTimeMillis(),
                        )
                        appliedEntries += event.entry
                    }

                    is LiveAppendResult.Duplicate -> Unit

                    is LiveAppendResult.Gap, LiveAppendResult.MissingSequence -> {
                        queue(event)
                        ensureHostWorker(ref.hostId)
                    }
                }
            }
            // An old frame may have entered this owner mutex immediately before a new epoch was
            // announced. Drop its computed suffix before any history page or cursor is written.
            if (pendingHistoryEpochs.containsKey(ref.hostId)) return@withLock
            if (appliedEntries.isNotEmpty()) {
                if (!saveLatest(ref, accumulator, null, activeEpoch)) {
                    appliedEntries.forEach { entry ->
                        queue(
                            NativeSessionEvent(
                                ref,
                                generation,
                                entry,
                                historyEpoch = activeEpoch.takeUnless { it == DSH_HISTORY_EPOCH_LEGACY },
                            ),
                        )
                    }
                    ensureHostWorker(ref.hostId)
                    return@withLock
                }
                saveProgress(state, activeEpoch)
                _appliedUpdates.emit(AppliedSessionUpdate(ref, generation, appliedEntries))
                appliedEntries.forEach { notifySemantic(ref, state, it, activeEpoch) }
                interactionRefresh.trySend(Unit)
            } else {
                saveProgress(state, activeEpoch)
            }
            drainPending(ref, generation, state)
            if (state.lastAppliedSeq < state.lastKnownServerSeq) ensureHostWorker(ref.hostId)
        }
    }

    private fun historyEpochMatches(expected: String, actual: String?): Boolean = if (expected == DSH_HISTORY_EPOCH_LEGACY) {
        actual == null || actual == DSH_HISTORY_EPOCH_LEGACY
    } else {
        actual == expected
    }

    private suspend fun applyWatermark(watermark: NativeSessionWatermark) {
        mutex(watermark.ref).withLock {
            if (pendingHistoryEpochs.containsKey(watermark.ref.hostId)) return@withLock
            val activeEpoch = activeHistoryEpochs[watermark.ref.hostId]
                ?: cache.activeHistoryEpoch(watermark.ref.hostId.value).also {
                    activeHistoryEpochs[watermark.ref.hostId] = it
                }
            if (!historyEpochMatches(activeEpoch, watermark.historyEpoch)) {
                hostGenerations.remove(watermark.ref.hostId)
                return@withLock
            }
            if (!isCurrent(watermark.ref.hostId, watermark.generation) ||
                watermark.ref.hostId !in enabledHosts.value ||
                failedGenerations[watermark.ref.hostId] == watermark.generation
            ) {
                return@withLock
            }
            val expectedHistoryEpoch = watermark.historyEpoch ?: DSH_HISTORY_EPOCH_LEGACY
            val previous = contentState(watermark.ref, watermark.generation, expectedHistoryEpoch)
            val coldUnknown = deferredColdUnknownSessionGenerations[watermark.ref] == watermark.generation
            val hasDurableCursor = previous.lastAppliedSeq >= 0L
            saveProgress(
                previous.copy(
                    lastKnownServerSeq = maxOf(previous.lastKnownServerSeq, watermark.lastSeq),
                    updatedAt = System.currentTimeMillis(),
                ),
                expectedHistoryEpoch,
            )
            if (!coldUnknown || hasDurableCursor) {
                // A watermark can repair a concrete persisted cursor gap. A cold row with no
                // cursor remains deferred because subscription watermarks are emitted globally.
                deferredColdUnknownSessionGenerations.remove(watermark.ref, watermark.generation)
            }
        }
        ensureHostWorker(watermark.ref.hostId)
    }

    /** Reset notification authority on a new runtime, never the durable content cursor. */
    private suspend fun contentState(
        ref: DshSessionRef,
        generation: Long,
        expectedHistoryEpoch: String? = null,
    ): DshSessionSyncState {
        val old = cache.getSyncState(ref.hostId.value, ref.sessionId)
        val state = old ?: DshSessionSyncState(ref.hostId.value, ref.sessionId)
        val ready = baselineReadyGenerations[ref] == generation
        val updated = state.copy(generation = generation, baselineEstablished = ready)
        if (old != updated) saveProgress(updated, expectedHistoryEpoch)
        return updated
    }

    /** Call under mutex(ref); notifications may have advanced since a caller's local copy. */
    private suspend fun saveProgress(state: DshSessionSyncState, expectedHistoryEpoch: String? = null) {
        if (pendingHistoryEpochs.containsKey(HostId(state.hostId))) return
        val epoch = expectedHistoryEpoch ?: historyEpochLease(HostId(state.hostId))
        val persisted = cache.getSyncState(state.hostId, state.sessionId)
        val next = if (persisted != null && persisted.generation == state.generation &&
            persisted.lastNotifiedSeq > state.lastNotifiedSeq
        ) {
            state.copy(lastNotifiedSeq = persisted.lastNotifiedSeq, lastNotifiedKind = persisted.lastNotifiedKind)
        } else {
            state
        }
        cache.saveSyncState(next, expectedHistoryEpoch = epoch)
    }

    /**
     * Keeps a bad child row from turning a single session response into a Host retry. Returning
     * true means this exact ref is quarantined for the current runtime generation; valid
     * subagents and ordinary sessions continue through their negotiated read path.
     */
    private fun markSessionSyncFailure(
        summary: DshSessionSummary,
        generation: Long,
        error: Exception,
    ): Boolean {
        if (!isCurrent(summary.ref.hostId, generation)) return false
        val failure = error as? SyncContentException
        val quarantined = shouldQuarantineSubagentSyncFailure(
            origin = summary.origin,
            parentSessionId = summary.parentSessionId,
            statusCode = failure?.statusCode,
            operation = failure?.operation,
            remoteCode = failure?.remoteCode,
            remoteReason = failure?.remoteReason,
        )
        diagnosticLog.record(
            "runtime",
            "sync_content",
            "failed",
            hostId = summary.ref.hostId.value,
            sessionId = summary.ref.sessionId,
            generation = generation,
            statusCode = failure?.statusCode,
            errorClass = error.javaClass.simpleName,
            phase = "session",
            reasonCode = failure?.reasonCode ?: "content_failed",
            attempt = sessionRetryAttempts[summary.ref]?.takeIf { it.generation == generation }?.count,
        )
        Timber.w(
            "Session sync failed hostId=%s generation=%d errorClass=%s quarantined=%s",
            summary.ref.hostId.value,
            generation,
            error.javaClass.simpleName,
            quarantined,
        )
        if (quarantined) {
            if (!isCurrent(summary.ref.hostId, generation)) return false
            unavailableSessionGenerations.merge(summary.ref, generation, ::maxOf)
            cancelSessionRetry(summary.ref, generation)
        } else {
            scheduleSessionRetry(
                ref = summary.ref,
                generation = generation,
                forceDelta = failure?.operation == "mobile.v3.stream",
            )
        }
        return quarantined
    }

    private fun scheduleSessionRetry(ref: DshSessionRef, generation: Long, forceDelta: Boolean = false) {
        if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId)) return
        if (forceDelta) forcedSessionSyncGenerations.merge(ref, generation, ::maxOf)
        val existing = sessionRetryJobs[ref]
        if (existing != null && existing.generation > generation) return
        if (existing?.job?.isActive == true) {
            if (existing.generation == generation) return
            if (!sessionRetryJobs.remove(ref, existing)) return
            existing.job.cancel()
        }
        lateinit var job: Job
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                if (sessionRetryJobs[ref]?.let { it.generation == generation && it.job === job } != true) return@launch
                val attempt = sessionRetryAttempts.compute(ref) { _, previous ->
                    when {
                        previous == null || previous.generation < generation -> SessionRetryAttempt(generation, 1)
                        previous.generation == generation -> previous.copy(count = previous.count + 1)
                        else -> previous
                    }
                }?.count ?: 1
                delay(baselineRetryDelayMillis(attempt))
                val slot = sessionRetryJobs[ref]
                if (
                    slot?.generation == generation &&
                    slot.job === job &&
                    isCurrent(ref.hostId, generation) &&
                    !isInteractive(ref.hostId)
                ) {
                    clearSessionRetryAttempt(ref, generation)
                    sessionRetryJobs.remove(ref, slot)
                    ensureHostWorker(ref.hostId)
                }
            } finally {
                sessionRetryJobs[ref]?.takeIf { it.job === job }?.let { sessionRetryJobs.remove(ref, it) }
            }
        }
        if (sessionRetryJobs.putIfAbsent(ref, SessionRetrySlot(generation, job)) == null) {
            job.start()
        } else {
            job.cancel()
        }
    }

    private fun clearSessionRetry(ref: DshSessionRef, generation: Long? = null) {
        if (generation != null && !isCurrent(ref.hostId, generation)) return
        val slot = sessionRetryJobs[ref]
        if (generation != null && slot != null && slot.generation != generation) return
        if (slot != null && sessionRetryJobs.remove(ref, slot)) slot.job.cancel()
        if (generation == null || slot == null || slot.generation == generation) {
            clearSessionRetryAttempt(ref, generation)
            if (generation == null) {
                forcedSessionSyncGenerations.remove(ref)
            } else {
                forcedSessionSyncGenerations.remove(ref, generation)
            }
        }
    }

    private fun cancelSessionRetry(ref: DshSessionRef, generation: Long) = clearSessionRetry(ref, generation)

    private fun clearSessionRetryAttempt(ref: DshSessionRef, generation: Long?) {
        val attempt = sessionRetryAttempts[ref] ?: return
        if (generation == null || attempt.generation == generation) sessionRetryAttempts.remove(ref, attempt)
    }

    // A new mux failure may precede its snapshot collector. Keep current/newer state.
    private fun clearSessionFailures(hostId: HostId, keepGeneration: Long? = null) {
        unavailableSessionGenerations.forEach { (ref, generation) ->
            if (ref.hostId == hostId && (keepGeneration == null || generation < keepGeneration)) {
                unavailableSessionGenerations.remove(ref, generation)
            }
        }
        sessionRetryJobs.forEach { (ref, slot) ->
            if (ref.hostId == hostId && (keepGeneration == null || slot.generation < keepGeneration)) {
                if (sessionRetryJobs.remove(ref, slot)) slot.job.cancel()
            }
        }
        sessionRetryAttempts.forEach { (ref, attempt) ->
            if (ref.hostId == hostId && (keepGeneration == null || attempt.generation < keepGeneration)) {
                sessionRetryAttempts.remove(ref, attempt)
            }
        }
        forcedSessionSyncGenerations.forEach { (ref, generation) ->
            if (ref.hostId == hostId && (keepGeneration == null || generation < keepGeneration)) {
                forcedSessionSyncGenerations.remove(ref, generation)
            }
        }
        deferredColdUnknownSessionGenerations.forEach { (ref, generation) ->
            if (ref.hostId == hostId && (keepGeneration == null || generation < keepGeneration)) {
                deferredColdUnknownSessionGenerations.remove(ref, generation)
            }
        }
        liveNotificationOrigins.entries.removeIf { (ref, origins) ->
            ref.hostId == hostId && (keepGeneration == null || origins.all { it.first < keepGeneration })
        }
    }

    private fun clearAllSessionFailures() {
        sessionRetryJobs.values.forEach { it.job.cancel() }
        sessionRetryJobs.clear()
        sessionRetryAttempts.clear()
        forcedSessionSyncGenerations.clear()
        unavailableSessionGenerations.clear()
        deferredColdUnknownSessionGenerations.clear()
        liveNotificationOrigins.clear()
    }

    private fun markSyncFailure(hostId: HostId, error: Exception) {
        diagnosticLog.record(
            "runtime",
            "sync_content",
            "failed",
            hostId = hostId.value,
            generation = runtimes.snapshot.value.hosts[hostId]?.generation,
            errorClass = error.javaClass.simpleName,
            reasonCode = (error as? SyncContentException)?.reasonCode ?: "content_failed",
            attempt = contentRetryAttempts[hostId],
        )
        Timber.w("Session sync failed hostId=%s errorClass=%s", hostId.value, error.javaClass.simpleName)
        val previous = _pluginStatuses.value[hostId] ?: SessionSyncPluginStatus()
        updatePluginStatus(
            hostId,
            previous.copy(
                phase = SessionSyncPluginPhase.ERROR,
                detail = (error as? SyncContentException)?.reasonCode ?: "content_failed",
            ),
        )
        scheduleContentRetry(hostId)
    }

    private fun scheduleContentRetry(hostId: HostId) {
        val generation = runtimes.snapshot.value.hosts[hostId]?.generation ?: return
        lateinit var job: Job
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val attempt = contentRetryAttempts.merge(hostId, 1, Int::plus) ?: 1
                delay(baselineRetryDelayMillis(attempt))
                if (isCurrent(hostId, generation)) {
                    // Wait for the current fair round, not for a new UI/event trigger.
                    hostWorkers[hostId]?.join()
                    contentRetryJobs.remove(hostId, job)
                    ensureHostWorker(hostId)
                }
            } finally {
                contentRetryJobs.remove(hostId, job)
            }
        }
        if (contentRetryJobs.putIfAbsent(hostId, job) == null) job.start() else job.cancel()
    }

    private suspend fun persistLatestPage(
        ref: DshSessionRef,
        previous: DshSessionSyncState,
        page: DshSessionHistory,
        expectedHistoryEpoch: String,
    ): DshSessionSyncState? {
        val accumulator = ConversationHistoryAccumulator().apply { appendPage(page) }
        val seqs = accumulator.historyEntries().mapNotNull(DshHistoryEntry::serverSeq)
        val latestSeq = seqs.maxOrNull()
        if ((latestSeq ?: -1L) < previous.lastAppliedSeq ||
            (latestSeq == null && previous.lastKnownServerSeq >= 0L)
        ) {
            throw SyncContentException("history_behind_cursor")
        }
        if (seqs.isNotEmpty() && !isContiguous(accumulator.historyEntries(), seqs.min() - 1L)) {
            throw SyncContentException("history_page_gap")
        }
        if (!saveLatest(ref, accumulator, page.projectionsJson, expectedHistoryEpoch)) return null
        val updated = previous.copy(
            // An empty authoritative page is not permission to skip a known nonempty log.
            lastAppliedSeq = latestSeq ?: -1L,
            lastKnownServerSeq = maxOf(previous.lastKnownServerSeq, latestSeq ?: -1L),
            oldestCachedSeq = minOfNullable(previous.oldestCachedSeq, seqs.minOrNull()),
            historyComplete = !page.hasMore,
            updatedAt = System.currentTimeMillis(),
        )
        saveProgress(updated, expectedHistoryEpoch)
        page.entries.forEach { notifySemantic(ref, updated, it, expectedHistoryEpoch) }
        interactionRefresh.trySend(Unit)
        return updated
    }

    private suspend fun recoverDeltaFromHistory(
        ref: DshSessionRef,
        original: DshSessionSyncState,
        generation: Long,
    ): Boolean {
        val recoveryEpoch = historyEpochLease(ref.hostId)
        if (!isHistoryEpochLeaseCurrent(ref.hostId, recoveryEpoch)) return false
        // Recovery pages are an encrypted, resumable spool. The next cursor is in the Room key,
        // so a retry only opens the page it is about to apply and never starts from `before=null`
        // after a process or network interruption.
        val recoveryPages = cache.listRecoveryHistoryPageHeaders(ref.hostId.value, ref.sessionId)
            .map { header ->
                parseRecoveryHistoryPageKey(header.pageKey)
                    ?: throw SyncContentException("history_spool_key_invalid")
            }
            .associateBy { it.pageKey }
            .toMutableMap()
        val boundary = original.lastAppliedSeq + 1L
        var before = recoveryPages.values.minByOrNull { it.nextBefore }?.nextBefore
        var reachedCursor = recoveryPages.values.any { it.nextBefore <= boundary }
        while (!reachedCursor && isCurrent(ref.hostId, generation) && !isInteractive(ref.hostId)) {
            val requestedBefore = before
            val requestEpoch = historyEpochLease(ref.hostId)
            if (requestEpoch != recoveryEpoch || !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)) return false
            val page = when (val result = runtimes.history(ref, requestedBefore?.toIntCursor())) {
                is DshApiResult.Success -> result.value
                is DshApiResult.Failure -> throw result.error.toSyncContentException("history_request_failed")
            }
            if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId) ||
                !isHistoryEpochLeaseCurrent(ref.hostId, requestEpoch)
            ) {
                return false
            }
            val sequences = page.entries.mapNotNull(DshHistoryEntry::serverSeq)
            if (sequences.size != page.entries.size) throw SyncContentException("history_page_invalid")
            val oldest = sequences.minOrNull() ?: throw SyncContentException("history_page_invalid")
            if (requestedBefore != null && oldest >= requestedBefore) {
                throw SyncContentException("history_cursor_stalled")
            }
            val key = recoveryHistoryPageKey(requestedBefore, oldest)
            if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId)) return false
            if (!cache.saveRecoveryHistoryPage(
                    DshHistoryPage(
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        pageKey = key,
                        beforeSeq = requestedBefore,
                        hasMore = page.hasMore,
                        entriesJson = page.entries.toEntriesJson(),
                        projectionsJson = page.projectionsJson,
                    ),
                    expectedHistoryEpoch = requestEpoch,
                )
            ) {
                return false
            }
            val parsedKey = parseRecoveryHistoryPageKey(key)
                ?: throw SyncContentException("history_spool_key_invalid")
            recoveryPages[key] = parsedKey
            // The page is now durably resumable. Let a mature baseline retry preempt before
            // another remote page is fetched; the next worker will reopen this spool key.
            yield()
            if (shouldYieldForBaselineRetry(ref.hostId, generation)) return false
            if (oldest <= boundary) {
                reachedCursor = true
            } else {
                if (!page.hasMore) throw SyncContentException("history_boundary_missing")
                before = oldest
            }
        }
        if (!reachedCursor) return false

        var state = original
        var changed = false
        for (key in recoveryPages.values.sortedBy { it.nextBefore }.map { it.pageKey }) {
            var staleAttempts = 0
            while (isCurrent(ref.hostId, generation) && !isInteractive(ref.hostId)) {
                val slice = cache.loadRecoveryHistorySlice(ref.hostId.value, ref.sessionId, key) ?: break
                val page = slice.recoveryPage
                val parsedKey = parseRecoveryHistoryPageKey(key)
                    ?: throw SyncContentException("history_spool_key_invalid")
                val currentState = slice.syncState ?: state
                val decodedPageEntries = decodeEntries(page.entriesJson)
                val pageSequences = decodedPageEntries.mapNotNull(DshHistoryEntry::serverSeq)
                if (
                    decodedPageEntries.isEmpty() ||
                    pageSequences.size != decodedPageEntries.size ||
                    pageSequences.minOrNull() != parsedKey.nextBefore ||
                    page.beforeSeq != parsedKey.requestedBefore
                ) {
                    throw SyncContentException("history_spool_invalid")
                }
                val later = decodedPageEntries
                    .filter { (it.serverSeq() ?: Long.MIN_VALUE) > currentState.lastAppliedSeq }
                    .distinctBy { it.serverSeq() }
                    .sortedBy { it.serverSeq() }
                if (!isContiguous(later, currentState.lastAppliedSeq)) {
                    throw SyncContentException("history_page_gap")
                }
                val previousLatest = slice.latestPage
                val accumulator = ConversationHistoryAccumulator().apply {
                    // A malformed/legacy `latest` page must not make recovery unbounded. The recovery
                    // spool is one page at a time; retain only the canonical tail before applying it.
                    previousLatest?.let { append(decodeEntries(it.entriesJson).takeLast(HISTORY_CACHE_LATEST_EVENT_LIMIT)) }
                }
                later.forEach { entry ->
                    when (accumulator.appendLive(entry)) {
                        is LiveAppendResult.Applied, is LiveAppendResult.Duplicate -> Unit

                        is LiveAppendResult.Gap, LiveAppendResult.MissingSequence -> {
                            throw SyncContentException("history_page_gap")
                        }
                    }
                }
                val lastApplied = later.lastOrNull()?.serverSeq()
                val nextState = currentState.copy(
                    lastAppliedSeq = lastApplied ?: currentState.lastAppliedSeq,
                    lastKnownServerSeq = maxOf(currentState.lastKnownServerSeq, pageSequences.maxOrNull() ?: currentState.lastKnownServerSeq),
                    oldestCachedSeq = minOfNullable(currentState.oldestCachedSeq, pageSequences.minOrNull()),
                    historyComplete = currentState.historyComplete || !page.hasMore,
                    updatedAt = if (later.isEmpty()) currentState.updatedAt else System.currentTimeMillis(),
                )
                val canonicalPages = buildPagedHistoryPages(
                    DshHistoryCacheWrite(
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        entries = accumulator.historyEntries(),
                        hasMore = page.hasMore || accumulator.hasMore || previousLatest?.hasMore == true,
                        projectionsJson = page.projectionsJson ?: previousLatest?.projectionsJson,
                    ),
                )
                if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId) ||
                    !isHistoryEpochLeaseCurrent(ref.hostId, recoveryEpoch)
                ) {
                    return changed
                }
                when (
                    cache.commitRecoveredHistory(
                        canonicalPages = canonicalPages,
                        recoveryPageKeys = listOf(key),
                        progress = nextState,
                        expectedRevision = slice.revision,
                        expectedHistoryEpoch = recoveryEpoch,
                    )
                ) {
                    DshRecoveredHistoryCommit.Stale -> {
                        staleAttempts++
                        if (staleAttempts >= RECOVERY_COMMIT_STALE_RETRY_LIMIT) return changed
                        yield()
                        continue
                    }

                    DshRecoveredHistoryCommit.Committed -> Unit
                }
                if (later.isNotEmpty()) {
                    _appliedUpdates.emit(AppliedSessionUpdate(ref, generation, later))
                    later.forEach { notifySemantic(ref, nextState, it, recoveryEpoch) }
                    changed = true
                }
                interactionRefresh.trySend(Unit)
                // notifySemantic may have advanced the durable notification cursor for this page.
                state = cache.getSyncState(ref.hostId.value, ref.sessionId) ?: nextState
                // Commit/notification state is durable before yielding. A retry therefore resumes
                // from the remaining spool pages without re-fetching or re-notifying this page.
                yield()
                if (shouldYieldForBaselineRetry(ref.hostId, generation)) return changed
                break
            }
            if (!isCurrent(ref.hostId, generation) || isInteractive(ref.hostId)) return changed
        }
        state = drainPending(ref, generation, state)
        return changed || state.lastAppliedSeq > original.lastAppliedSeq
    }

    private suspend fun drainPending(
        ref: DshSessionRef,
        generation: Long,
        initial: DshSessionSyncState,
    ): DshSessionSyncState {
        val pending = pendingLiveEvents[ref] ?: return initial
        var state = initial
        val accumulator = latestAccumulator()
        val appliedEntries = mutableListOf<DshHistoryEntry>()
        var pendingEpoch: String? = null
        while (true) {
            val expected = state.lastAppliedSeq + 1L
            val event = pending[expected] ?: break
            if (event.generation != generation) {
                pending.remove(expected)
                continue
            }
            val eventEpoch = event.historyEpoch ?: DSH_HISTORY_EPOCH_LEGACY
            if (pendingEpoch != null && !historyEpochMatches(pendingEpoch, event.historyEpoch)) break
            pendingEpoch = eventEpoch
            pending.remove(expected)
            if (accumulator.appendLive(event.entry) !is LiveAppendResult.Applied) break
            state = state.copy(
                lastAppliedSeq = expected,
                lastKnownServerSeq = maxOf(state.lastKnownServerSeq, expected),
                updatedAt = System.currentTimeMillis(),
            )
            appliedEntries += event.entry
        }
        if (pending.isEmpty()) pendingLiveEvents.remove(ref)
        if (appliedEntries.isNotEmpty()) {
            val epoch = pendingEpoch ?: historyEpochLease(ref.hostId)
            if (!saveLatest(ref, accumulator, null, epoch)) {
                appliedEntries.forEach { entry ->
                    queue(
                        NativeSessionEvent(
                            ref,
                            generation,
                            entry,
                            historyEpoch = epoch.takeUnless { it == DSH_HISTORY_EPOCH_LEGACY },
                        ),
                    )
                }
                return initial
            }
            saveProgress(state, epoch)
            _appliedUpdates.emit(AppliedSessionUpdate(ref, generation, appliedEntries))
            appliedEntries.forEach { notifySemantic(ref, state, it, epoch) }
            interactionRefresh.trySend(Unit)
        }
        return state
    }

    private fun queue(event: NativeSessionEvent) {
        val seq = event.entry.serverSeq() ?: return
        if (!isKnownRuntimeRef(event.ref)) rememberOverflow(event.ref, event.generation, seq)
        val pending = pendingLiveEvents.computeIfAbsent(event.ref) { TreeMap() }
        pending[seq] = event
        // Distant events are recovered by server seq; they must not grow an unbounded heap queue.
        while (pending.size > HOST_OVERFLOW_HINT_CAPACITY) pending.pollLastEntry()
    }

    private fun isKnownRuntimeRef(ref: DshSessionRef): Boolean = runtimes.snapshot.value.hosts[ref.hostId]
        ?.sessions
        ?.any { it.ref == ref } == true

    /** The repository performs the bounded current-tail merge under its owner stripe. */
    private fun latestAccumulator(): ConversationHistoryAccumulator = ConversationHistoryAccumulator()

    private suspend fun saveLatest(
        ref: DshSessionRef,
        accumulator: ConversationHistoryAccumulator,
        projectionsJson: String?,
        expectedHistoryEpoch: String? = null,
    ): Boolean {
        val epoch = expectedHistoryEpoch ?: historyEpochLease(ref.hostId)
        if (!isHistoryEpochLeaseCurrent(ref.hostId, epoch)) return false
        return cache.savePagedHistory(
            DshHistoryCacheWrite(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                entries = accumulator.historyEntries(),
                hasMore = accumulator.hasMore,
                projectionsJson = projectionsJson,
                mergeWithLatest = true,
            ),
            expectedHistoryEpoch = epoch,
        )
    }

    private suspend fun notifySemantic(
        ref: DshSessionRef,
        state: DshSessionSyncState,
        entry: DshHistoryEntry,
        expectedHistoryEpoch: String,
    ) {
        val seq = entry.serverSeq() ?: return
        val observedLive = liveNotificationOrigins[ref]?.contains(state.generation to seq) == true
        val event = JSONObject(entry.eventJson)
        val approvalId = event.optJSONObject("data")?.optString("id")?.takeIf { it.isNotBlank() }
        if (approvalId != null) {
            when (event.optString("type")) {
                "approval/asked" -> approvalOrigins[ref to approvalId] = state.generation to seq
                "approval/decided" -> approvalOrigins.remove(ref to approvalId)
            }
        }
        val persisted = cache.getSyncState(ref.hostId.value, ref.sessionId) ?: state
        if (!isCurrent(ref.hostId, state.generation)) return
        val baselineEligible = baselineReadyGenerations[ref] == state.generation && shouldNotifyStage(persisted, seq)
        if (!baselineEligible && !(observedLive && seq > persisted.lastNotifiedSeq)) return
        val stage = notificationStageFor(entry) ?: return
        val summary = runtimes.snapshot.value.hosts[ref.hostId]
            ?.sessions
            ?.firstOrNull { it.ref == ref }
        if (!shouldNotifySessionStage(summary)) return
        val host = enabledHosts.value[ref.hostId]
        val title = cache.getSessionSummary(ref.hostId.value, ref.sessionId)?.title?.takeIf(String::isNotBlank) ?: "新会话"
        notifications.showSessionStage(host?.nickname.orEmpty().ifBlank { host?.hostname ?: ref.hostId.value }, title, ref, stage)
        cache.saveSyncState(
            persisted.copy(
                lastNotifiedSeq = seq,
                lastNotifiedKind = stage.name,
                updatedAt = System.currentTimeMillis(),
            ),
            expectedHistoryEpoch = expectedHistoryEpoch,
        )
        liveNotificationOrigins[ref]?.remove(state.generation to seq)
    }

    private suspend fun reconcilePendingInteractions(aggregate: NativeRuntimeSnapshot) {
        val active = mutableSetOf<DshSessionRef>()
        aggregate.hosts.values.flatMap { it.pending }.forEach { pending ->
            if (pending.session.hostId !in enabledHosts.value) return@forEach
            try {
                mutex(pending.session).withLock {
                    val stillPending = runtimes.snapshot.value.hosts[pending.session.hostId]?.pending
                        ?.any { it.ref == pending.ref && it.session == pending.session } == true
                    if (!stillPending) return@withLock
                    val expectedHistoryEpoch = historyEpochLease(pending.session.hostId)
                    active += pending.session
                    val state = cache.getSyncState(pending.session.hostId.value, pending.session.sessionId) ?: return@withLock
                    if (!isCurrent(pending.session.hostId, state.generation) || baselineReadyGenerations[pending.session] != state.generation || !state.baselineEstablished || state.lastAppliedSeq <= state.baselineSeq) return@withLock
                    val stage = when (pending.kind) {
                        PendingInteractionKind.APPROVAL -> DshSessionStage.APPROVAL
                        PendingInteractionKind.QUESTION -> DshSessionStage.QUESTION
                    }
                    val originSeq = pending.originSeq ?: if (pending.kind == PendingInteractionKind.APPROVAL) {
                        val approvalId = JSONObject(pending.payloadJson).optString("approvalId")
                        approvalOrigins[pending.session to approvalId]?.takeIf { it.first == state.generation }?.second
                    } else {
                        null
                    }
                    if (!isInteractionOriginEligible(state, originSeq)) return@withLock
                    val notifySeq = originSeq!!
                    if (state.lastNotifiedSeq >= notifySeq) return@withLock
                    val host = enabledHosts.value[pending.session.hostId]
                    val title = cache.getSessionSummary(pending.session.hostId.value, pending.session.sessionId)
                        ?.title?.takeIf(String::isNotBlank) ?: "新会话"
                    notifications.showSessionStage(host?.nickname.orEmpty().ifBlank { host?.hostname ?: pending.session.hostId.value }, title, pending.session, stage)
                    cache.saveSyncState(
                        state.copy(
                            lastNotifiedSeq = notifySeq,
                            lastNotifiedKind = stage.name,
                            updatedAt = System.currentTimeMillis(),
                        ),
                        expectedHistoryEpoch = expectedHistoryEpoch,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                markSyncFailure(pending.session.hostId, error)
            }
        }
        notifications.reconcileSessionInteractions(active)
    }

    private fun mutex(ref: DshSessionRef): Mutex = refMutexes.computeIfAbsent(ref) { Mutex() }

    private suspend fun historyEpochLease(hostId: HostId): String = activeHistoryEpochs[hostId] ?: cache.activeHistoryEpoch(hostId.value).also { activeHistoryEpochs[hostId] = it }

    private suspend fun isHistoryEpochLeaseCurrent(hostId: HostId, expectedEpoch: String): Boolean = !pendingHistoryEpochs.containsKey(hostId) && historyEpochLease(hostId) == expectedEpoch

    private fun isCurrent(hostId: HostId, generation: Long): Boolean = runtimes.snapshot.value.hosts[hostId]?.let { it.phase == HostConnectionPhase.ONLINE && it.generation == generation } == true

    override fun close() {
        workerSchedulingStopped.set(true)
        historyRepairScheduler.close()
        scope.cancel()
        (hostWorkers.keys + hostWorkerWakeups.keys).forEach(::cancelHostWorker)
        hostLanes.keys.toList().forEach(::cancelHostLane)
        contentRetryJobs.values.forEach(Job::cancel)
        contentRetryJobs.clear()
        contentRetryAttempts.clear()
        clearAllSessionFailures()
        baselineRetryJobs.values.forEach(Job::cancel)
        baselineRetryJobs.clear()
        baselineRetryGenerations.clear()
        baselineRetryAttempts.clear()
        synchronized(overflowLock) {
            overflowWatermarks.clear()
            hostOverflowRecovery.clear()
            hostOverflowRecoveryTokens.clear()
            hostOverflowRefreshRequested.clear()
            hostStreamGapGenerations.clear()
        }
        pendingLiveEvents.clear()
    }

    private companion object {
        const val REQUIRED_PROTOCOL = 2
        const val REQUIRED_CAPABILITY = "mobile-session-sync-v2"
        const val LATEST_PAGE = "latest"
        const val APPLIED_UPDATE_BUFFER = 256
        const val HOST_LANE_CAPACITY = 64
        const val HOST_OVERFLOW_HINT_CAPACITY = 64
        const val LIVE_EVENT_BATCH_SIZE = 32
        const val LIVE_EVENT_BATCH_MILLIS = 16L

        /** Format recovery may fetch at most two cursor-free histories for one host. */
        const val HISTORY_EPOCH_BASELINE_REQUEST_LIMIT = 2
        const val RECOVERY_COMMIT_STALE_RETRY_LIMIT = 2
        val FORCE_REPAIR_REASON_CODES = setOf(
            "unsequenced_entry",
            "unordered_page",
            "overlap_conflict",
            "history_gap",
            "unreadable_cache",
        )
    }
}

internal class SyncContentException(
    val reasonCode: String,
    val statusCode: Int? = null,
    val operation: String? = null,
    val remoteCode: String? = null,
    val remoteReason: String? = null,
) : Exception(reasonCode)

private fun DshApiError.toSyncContentException(reasonCode: String): SyncContentException = when (this) {
    is DshApiError.Transport -> SyncContentException(
        reasonCode = reasonCode,
        statusCode = statusCode,
        operation = operation,
    )

    is DshApiError.Rpc -> SyncContentException(
        reasonCode = reasonCode,
        operation = operation,
        remoteCode = code,
        remoteReason = catalogDiagnosticReason(),
    )

    else -> SyncContentException(reasonCode = reasonCode)
}

private enum class BaselineResult { ESTABLISHED, RETRY, UNSUPPORTED }

private fun DshHistoryEntry.requiresImmediatePersistence(): Boolean = ConversationHistoryParser.isFailure(this) || ConversationHistoryParser.isFinalAssistantMessage(this)

internal fun splitHistoryEventSegments(
    entries: List<DshHistoryEntry>,
    segmentSize: Int,
    latestWindow: Int,
): Pair<List<List<DshHistoryEntry>>, List<DshHistoryEntry>> {
    require(segmentSize > 0 && latestWindow >= segmentSize)
    val sealed = mutableListOf<List<DshHistoryEntry>>()
    var latest = entries
    while (latest.size > latestWindow) {
        sealed += latest.take(segmentSize)
        latest = latest.drop(segmentSize)
    }
    return sealed to latest
}

private fun List<DshHistoryEntry>.toEntriesJson(): String = JSONArray().apply {
    forEach { entry -> put(JSONObject().put("event", entry.eventJson).put("view", entry.viewJson)) }
}.toString()

private fun decodeEntries(json: String): List<DshHistoryEntry> = runCatching {
    val array = JSONArray(json)
    buildList {
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            add(
                DshHistoryEntry(
                    eventJson = item.get("event").toString(),
                    viewJson = item.opt("view")?.takeUnless { it == JSONObject.NULL }?.toString(),
                ),
            )
        }
    }
}.getOrDefault(emptyList())

private fun minOfNullable(left: Long?, right: Long?): Long? = when {
    left == null -> right
    right == null -> left
    else -> minOf(left, right)
}

private fun Long.toIntCursor(): Int = coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

/** Hosts already reconnecting have a scheduled retry owned by HostRuntimeRegistry. */
internal fun shouldConnectForHostPhase(phase: HostConnectionPhase?): Boolean = phase !in setOf(
    HostConnectionPhase.ONLINE,
    HostConnectionPhase.CONNECTING,
    HostConnectionPhase.RECONNECTING,
)
