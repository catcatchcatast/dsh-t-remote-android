/*
 * DSH T-remote: native multi-host runtime registry.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.runtime


import com.dsh.t.remote.connection.DshBootstrapMaterial
import com.dsh.t.remote.connection.DshCompatibilityPolicy
import com.dsh.t.remote.connection.FixedDshRemoteLauncher
import com.dsh.t.remote.connection.HostConnectResult
import com.dsh.t.remote.connection.HostConnectionConfig
import com.dsh.t.remote.connection.HostConnectionCoordinator
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.connection.HostDescribeProbe
import com.dsh.t.remote.connection.HostDescribeResponse
import com.dsh.t.remote.connection.HostReconnectBackoff
import com.dsh.t.remote.connection.RemoteLaunchStrategy
import com.dsh.t.remote.connection.SshBackedLocalForwardFactory
import com.dsh.t.remote.connection.SshDshBootstrapReader
import com.dsh.t.remote.connection.SshFixedDshCommandExecutor
import com.dsh.t.remote.connection.TerminalManagerDshSshChannelProvider
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.dsh.DshApiDiagnosticObserver
import com.dsh.t.remote.dsh.DshMobileApi
import com.dsh.t.remote.dsh.DshMobileApiClient
import com.dsh.t.remote.dsh.DshMuxEvent
import com.dsh.t.remote.dsh.DshQueuedItem
import com.dsh.t.remote.dsh.DshRpcReceipt
import com.dsh.t.remote.dsh.LoopbackDshAuthSession
import com.dsh.t.remote.dsh.LoopbackDshTransport
import com.dsh.t.remote.dsh.LoopbackDshWebSocketTransport
import com.dsh.t.remote.dsh.MobileSyncReadException
import com.dsh.t.remote.dsh.NegotiatedDshMobileApi
import com.dsh.t.remote.dsh.NegotiatingDshEventTransport
import com.dsh.t.remote.filetransfer.DshFileBrowserV1Client
import com.dsh.t.remote.filetransfer.DshFileTransferV2Client
import com.dsh.t.remote.filetransfer.FileTransferDescription
import com.dsh.t.remote.model.DshAcceptedResult
import com.dsh.t.remote.model.DshAgentPresetCatalog
import com.dsh.t.remote.model.DshAgentPresetSelection
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshArchivedSessions
import com.dsh.t.remote.model.DshAssistantStreamAttempt
import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshAssistantStreamTimedChunk
import com.dsh.t.remote.model.DshCommandExecution
import com.dsh.t.remote.model.DshContentBlock
import com.dsh.t.remote.model.DshDirectoryCreateResult
import com.dsh.t.remote.model.DshDirectoryListing
import com.dsh.t.remote.model.DshGoalClearResult
import com.dsh.t.remote.model.DshGoalMutationResult
import com.dsh.t.remote.model.DshGoalRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshPromptPart
import com.dsh.t.remote.model.DshQueueAction
import com.dsh.t.remote.model.DshResponseResult
import com.dsh.t.remote.model.DshSessionAttachmentResult
import com.dsh.t.remote.model.DshSessionForkResult
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionModels
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionRenameResult
import com.dsh.t.remote.model.DshSessionSearchResult
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSubagentCatalog
import com.dsh.t.remote.model.DshSubagentHistory
import com.dsh.t.remote.model.DshSubagentMode
import com.dsh.t.remote.model.DshSubagentPromptReceipt
import com.dsh.t.remote.model.DshThinkingTranslationDescription
import com.dsh.t.remote.model.DshThinkingTranslationProjection
import com.dsh.t.remote.model.DshThinkingTranslationRequest
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceCreateResult
import com.dsh.t.remote.model.DshWorkspaceDeleteResult
import com.dsh.t.remote.model.DshWorkspaceOrder
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.model.HostRpcRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.json.JSONObject
import timber.log.Timber
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

enum class PendingInteractionKind { APPROVAL, QUESTION }

internal enum class HostRefreshResult { SUCCESS, FAILED, NOT_CURRENT }

internal sealed interface HostHealthProbeResult {
    data class Healthy(val generation: Long) : HostHealthProbeResult

    data class Unhealthy(val generation: Long, val reasonCode: String) : HostHealthProbeResult

    data object NotCurrent : HostHealthProbeResult
}

internal suspend fun awaitHostHealthProbe(
    deferred: Deferred<HostHealthProbeResult>,
): HostHealthProbeResult = try {
    deferred.await()
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    HostHealthProbeResult.NotCurrent
}

internal fun healthProbeReasonCode(error: DshApiError): String = when (error) {
    is DshApiError.Transport -> error.statusCode?.let { "http_$it" } ?: "transport"
    is DshApiError.Protocol -> "protocol"
    is DshApiError.Rpc -> "rpc"
    is DshApiError.HostMismatch -> "host_mismatch"
}

internal fun hostRefreshResult(
    workspaceResult: DshApiResult<*>,
    sessionResult: DshApiResult<*>,
): HostRefreshResult = if (
    workspaceResult is DshApiResult.Success && sessionResult is DshApiResult.Success
) {
    HostRefreshResult.SUCCESS
} else {
    HostRefreshResult.FAILED
}

/** Preserves delivery uncertainty instead of presenting every rejected response as resolved. */
internal fun interactionResponseResult(receipt: DshRpcReceipt): DshApiResult<Boolean> = when {
    receipt.accepted -> DshApiResult.Success(true)

    receipt.reason in INTERACTION_ALREADY_RESOLVED_REASONS -> DshApiResult.Success(false)

    receipt.reason == "response_not_confirmed" -> DshApiResult.Failure(
        DshApiError.Transport(
            message = "interaction response delivery was not confirmed",
            operation = "client.respond",
            path = "/api/respond",
        ),
    )

    receipt.reason == "response_in_flight" -> DshApiResult.Failure(
        DshApiError.Protocol("交互响应正在发送，请稍后查看"),
    )

    receipt.reason == "invalid_response" -> DshApiResult.Failure(
        DshApiError.Protocol("交互响应无效"),
    )

    else -> DshApiResult.Failure(DshApiError.Protocol("交互响应未被接受"))
}

private val INTERACTION_ALREADY_RESOLVED_REASONS = setOf(
    "interaction_not_pending",
    "interaction_already_resolved",
    "not_pending",
    "already_resolved",
)

data class PendingInteraction(
    val ref: HostRpcRef,
    val session: DshSessionRef,
    val kind: PendingInteractionKind,
    val title: String,
    val detail: String?,
    val payloadJson: String,
    val originSeq: Long? = null,
)

/** One ordered session event emitted by a specific runtime generation. */
data class NativeSessionEvent(
    val ref: DshSessionRef,
    val generation: Long,
    val entry: DshHistoryEntry,
    /** Epoch authenticated by the v3 stream frame; null is reserved for legacy hosts. */
    val historyEpoch: String? = null,
)

/** One safe, cursorless assistant presentation frame emitted by a runtime generation. */
data class NativeAssistantStreamEvent(
    val ref: DshSessionRef,
    val generation: Long,
    val historyEpoch: String,
    val frame: DshAssistantStreamFrame,
)

private data class AssistantStreamBaselineKey(
    val ref: DshSessionRef,
    val generation: Long,
    val historyEpoch: String,
)

/** Authoritative Host watermark announced when a session event stream is subscribed. */
data class NativeSessionWatermark(
    val ref: DshSessionRef,
    val generation: Long,
    val lastSeq: Long,
    /** Epoch authenticated by the subscribed watermark; null is reserved for legacy hosts. */
    val historyEpoch: String? = null,
)

/** A session-scoped stream failure carried with the runtime generation that observed it. */
data class NativeSessionStreamFailure(
    val ref: DshSessionRef,
    val generation: Long,
    val failureKind: String,
    val action: String,
    val source: String?,
)

/** A host-wide v3 stream gap that must recover from durable cursors for this generation. */
data class NativeHostStreamGap(
    val hostId: HostId,
    val generation: Long,
)

data class NativeHostRuntimeSnapshot(
    val hostId: HostId,
    val phase: HostConnectionPhase = HostConnectionPhase.DISCONNECTED,
    val generation: Long = 0,
    val dshVersion: String? = null,
    val model: String? = null,
    val description: com.dsh.t.remote.model.DshHostDescription? = null,
    val workspaces: List<DshWorkspace> = emptyList(),
    val sessions: List<DshSessionSummary> = emptyList(),
    val archivedSessionIds: Set<String> = emptySet(),
    val queuedItems: Map<DshSessionRef, List<DshQueuedItem>> = emptyMap(),
    val pending: List<PendingInteraction> = emptyList(),
    val eventRevision: Long = 0,
    val error: String? = null,
)

/** A new mux subscription is an authoritative pending-interaction baseline. */
internal fun NativeHostRuntimeSnapshot.beginConnection(generation: Long): NativeHostRuntimeSnapshot = copy(
    phase = HostConnectionPhase.CONNECTING,
    generation = generation,
    queuedItems = emptyMap(),
    pending = emptyList(),
    error = null,
)

data class NativeRuntimeSnapshot(
    val hosts: Map<HostId, NativeHostRuntimeSnapshot> = emptyMap(),
) {
    val sessions: List<DshSessionSummary>
        get() = hosts.values.flatMap { it.sessions }.sortedByDescending { it.updatedAt }
}

/** Coalesces concurrent failures from a Host's independent event streams into one reconnect. */
internal class HostReconnectGenerationGate {
    class Ticket internal constructor(
        val hostId: HostId,
        val generation: Long,
    )

    private val pending = ConcurrentHashMap<HostId, Ticket>()

    fun tryAcquire(hostId: HostId, generation: Long): Ticket? {
        val ticket = Ticket(hostId, generation)
        return if (pending.putIfAbsent(hostId, ticket) == null) ticket else null
    }

    fun release(ticket: Ticket) {
        pending.remove(ticket.hostId, ticket)
    }

    fun clear(hostId: HostId) {
        pending.remove(hostId)
    }

    fun clear() {
        pending.clear()
    }
}

/** Serializes one Host's generation transitions without holding a lock across network I/O. */
internal class HostRuntimeLifecycleGate<R>(
    private val nextGeneration: (HostId) -> Long,
    private val currentGeneration: (HostId) -> Long?,
    private val onConnecting: (HostId, Long) -> Unit,
    private val onOnline: (HostId, Long, R) -> Unit,
    private val onDisconnected: (HostId, Long) -> Unit,
) {
    data class Begin<R>(val generation: Long, val previous: R?)

    data class Commit<R>(val accepted: Boolean, val previous: R? = null)

    data class Disconnection<R>(val generation: Long, val previous: R?)

    private class Slot<R>(var runtime: R? = null)

    private val slots = ConcurrentHashMap<HostId, Slot<R>>()

    fun begin(hostId: HostId): Begin<R> {
        val slot = slots.computeIfAbsent(hostId) { Slot<R>() }
        return synchronized(slot) {
            val generation = nextGeneration(hostId)
            val previous = slot.runtime
            slot.runtime = null
            onConnecting(hostId, generation)
            Begin(generation, previous)
        }
    }

    fun commit(hostId: HostId, generation: Long, runtime: R): Commit<R> {
        val slot = slots.computeIfAbsent(hostId) { Slot<R>() }
        return synchronized(slot) {
            if (currentGeneration(hostId) != generation) return@synchronized Commit(accepted = false)
            val previous = slot.runtime
            slot.runtime = runtime
            onOnline(hostId, generation, runtime)
            Commit(accepted = true, previous = previous)
        }
    }

    fun disconnect(hostId: HostId): Disconnection<R> {
        val slot = slots.computeIfAbsent(hostId) { Slot<R>() }
        return synchronized(slot) {
            val generation = nextGeneration(hostId)
            val previous = slot.runtime
            slot.runtime = null
            onDisconnected(hostId, generation)
            Disconnection(generation, previous)
        }
    }

    fun isCurrent(hostId: HostId, generation: Long, runtime: R): Boolean {
        val slot = slots[hostId] ?: return false
        return synchronized(slot) {
            currentGeneration(hostId) == generation && slot.runtime === runtime
        }
    }

    fun ifCurrent(hostId: HostId, generation: Long, action: () -> Unit): Boolean {
        val slot = slots[hostId] ?: return false
        return synchronized(slot) {
            if (currentGeneration(hostId) != generation) return@synchronized false
            action()
            true
        }
    }

    fun isCurrentGeneration(hostId: HostId, generation: Long): Boolean = currentGeneration(hostId) == generation
}

/** Uses only the bridge opened for this attempt, never a stale Host-wide disconnect reason. */
internal object SshAttemptWaitPolicy {
    fun failureReason(
        disconnected: Boolean,
        reason: DisconnectReason,
    ): DisconnectReason? = reason.takeIf { disconnected }
}

/** Maps stream failures to a bounded diagnostic code without retaining exception content. */
internal fun streamFailureReasonCode(
    error: Throwable,
): String = when (val apiError = (error as? MobileSyncReadException)?.apiError) {
    is DshApiError.Protocol -> when (apiError.message) {
        "stream-overflow" -> "stream_overflow"
        "stream-error" -> "stream_error"
        "history-epoch-unavailable" -> "stream_history_epoch_unavailable"
        "history-epoch-mismatch" -> "stream_history_epoch_mismatch"
        "event stream ended without control" -> "stream_v3_event_eof"
        else -> "stream_protocol"
    }

    is DshApiError.Transport -> "stream_transport"

    is DshApiError.Rpc -> "stream_rpc"

    is DshApiError.HostMismatch -> "stream_host_mismatch"

    null -> "stream_transport"
}

/** Workspace control frames in the v3 mobile stream are equivalent to a host-event refresh. */
internal fun isMobileV3WorkspaceRefreshControl(event: DshMuxEvent): Boolean = event is DshMuxEvent.Raw &&
    event.rpcId == MOBILE_V3_STREAM_RPC_ID &&
    event.method in MOBILE_V3_WORKSPACE_REFRESH_METHODS

/** A sticky global gap is handled once per runtime generation by durable cursor recovery. */
internal fun isMobileV3BaselineRequiredControl(event: DshMuxEvent): Boolean = event is DshMuxEvent.Raw &&
    event.rpcId == MOBILE_V3_STREAM_RPC_ID &&
    event.method == "baseline-required"

private const val MOBILE_V3_STREAM_RPC_ID = "mobile-v3-stream"

private val MOBILE_V3_WORKSPACE_REFRESH_METHODS = setOf(
    "workspace-baseline",
    "workspace-archived",
    "workspace-update",
)

/**
 * Owns one native DSH API client and two receive-only event streams for every connected Host.
 * SSH objects never leave this process and every public operation validates the Host-scoped ref.
 */
@Singleton
class HostRuntimeRegistry @Inject constructor(
    private val hostRepository: HostRepository,
    private val dispatchers: CoroutineDispatchers,
    private val diagnosticLog: SafeDiagnosticLog,
    private val sessionCache: com.dsh.t.remote.data.DshSessionCacheRepository,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val generations = ConcurrentHashMap<HostId, AtomicLong>()
    private val reconnectAttempts = ConcurrentHashMap<HostId, AtomicLong>()
    private val runtimes = ConcurrentHashMap<HostId, Runtime>()
    private val healthProbeFlights = ConcurrentHashMap<HostId, HealthProbeFlight>()
    private val refreshJobs = ConcurrentHashMap<HostId, Deferred<HostRefreshResult>>()
    private val connectionJobs = ConcurrentHashMap<HostId, Job>()
    private val reconnectJobs = ConcurrentHashMap<HostId, Job>()
    private val sshReplacementLocks = ConcurrentHashMap<HostId, Mutex>()
    private val reconnectGate = HostReconnectGenerationGate()

    private val lifecycle = HostRuntimeLifecycleGate<Runtime>(
        nextGeneration = { hostId -> generations.computeIfAbsent(hostId) { AtomicLong() }.incrementAndGet() },
        currentGeneration = { hostId -> generations[hostId]?.get() },
        onConnecting = { hostId, generation -> publish(hostId) { it.beginConnection(generation) } },
        onOnline = { hostId, generation, runtime -> publishOnline(hostId, generation, runtime) },
        onDisconnected = { hostId, generation -> publish(hostId) { NativeHostRuntimeSnapshot(hostId, generation = generation) } },
    )
    private val _snapshot = MutableStateFlow(NativeRuntimeSnapshot())
    val snapshot: StateFlow<NativeRuntimeSnapshot> = _snapshot.asStateFlow()
    private val _sessionEvents = MutableSharedFlow<NativeSessionEvent>(extraBufferCapacity = SESSION_EVENT_BUFFER)
    val sessionEvents: SharedFlow<NativeSessionEvent> = _sessionEvents.asSharedFlow()
    private val _assistantStreamEvents = MutableSharedFlow<NativeAssistantStreamEvent>(extraBufferCapacity = SESSION_EVENT_BUFFER)
    val assistantStreamEvents: SharedFlow<NativeAssistantStreamEvent> = _assistantStreamEvents.asSharedFlow()
    private val _sessionWatermarks = MutableSharedFlow<NativeSessionWatermark>(extraBufferCapacity = SESSION_EVENT_BUFFER)
    val sessionWatermarks: SharedFlow<NativeSessionWatermark> = _sessionWatermarks.asSharedFlow()
    private val _sessionStreamFailures = MutableSharedFlow<NativeSessionStreamFailure>(extraBufferCapacity = SESSION_EVENT_BUFFER)
    val sessionStreamFailures: SharedFlow<NativeSessionStreamFailure> = _sessionStreamFailures.asSharedFlow()
    private val _hostStreamGaps = MutableSharedFlow<NativeHostStreamGap>(extraBufferCapacity = SESSION_EVENT_BUFFER)
    val hostStreamGaps: SharedFlow<NativeHostStreamGap> = _hostStreamGaps.asSharedFlow()
    private val assistantStreamBaselines = ConcurrentHashMap<AssistantStreamBaselineKey, DshAssistantStreamBaseline>()

    @Volatile
    private var terminalManager: TerminalManager? = null

    /** Returns only a same-generation, same-history-epoch reconnect baseline. */
    fun assistantStreamBaseline(
        ref: DshSessionRef,
        generation: Long,
        historyEpoch: String,
    ): DshAssistantStreamBaseline? = assistantStreamBaselines[
        AssistantStreamBaselineKey(ref, generation, historyEpoch),
    ]

    @Volatile
    private var priorityHostId: HostId? = null
    private var connectivityObservation: Job? = null

    fun attachTerminalManager(manager: TerminalManager) {
        terminalManager = manager
        connectivityObservation?.cancel()
        connectivityObservation = scope.launch {
            manager.connectivityRestoredFlow.collect {
                retryPriorityHost()
            }
        }
    }

    fun detachTerminalManager(manager: TerminalManager) {
        if (terminalManager !== manager) return
        connectivityObservation?.cancel()
        connectivityObservation = null
        terminalManager = null
    }

    fun connect(host: Host): Job = launchConnection(HostId(host.id.toString())) { connectNow(host) }

    fun connect(hostId: HostId): Job = launchConnection(hostId) {
        val databaseId = hostId.value.toLongOrNull()
        val host = databaseId?.let { hostRepository.findHostById(it) }
        if (host == null) publishError(hostId, "Host is not available") else connectNow(host)
    }

    private fun launchConnection(hostId: HostId, block: suspend () -> Unit): Job = launchSingleConnection(scope, connectionJobs, hostId, block)

    suspend fun connectNow(host: Host) {
        val hostId = HostId(host.id.toString())
        val begin = lifecycle.begin(hostId)
        val generation = begin.generation
        clearAssistantStreamBaselines(hostId)
        cancelHealthProbe(hostId)
        begin.previous?.let { previous ->
            runtimes.remove(hostId, previous)
            previous.close()
        }
        cancelReconnect(hostId)

        val manager = terminalManager ?: run {
            publishIfCurrent(hostId, generation) { it.copy(phase = HostConnectionPhase.ERROR, error = "Terminal service is not attached") }
            return
        }
        Timber.i("Opening fresh SSH transport for DSH hostId=%s generation=%d", hostId.value, generation)
        val sshAttempt = sshReplacementLocks.computeIfAbsent(hostId) { Mutex() }.withLock {
            if (!isCurrentGeneration(hostId, generation)) return@withLock null
            manager.disconnectDshControlHost(host.id)
            val bridge = manager.openDshConnectionForHostId(host.id)
            if (bridge != null && !isCurrentGeneration(hostId, generation)) {
                manager.disconnectDshControlBridge(bridge)
            }
            bridge
        }
        if (!isCurrentGeneration(hostId, generation)) return
        if (sshAttempt == null) {
            scheduleReconnect(hostId, generation, "SSH connection could not be opened")
            return
        }
        val channels = TerminalManagerDshSshChannelProvider(sshAttempt)
        var attempt = 0
        try {
            while (channels.channel(hostId) == null && attempt < SSH_READY_ATTEMPTS) {
                val currentFailure = SshAttemptWaitPolicy.failureReason(
                    sshAttempt.isDisconnected,
                    sshAttempt.disconnectReason,
                )
                if (currentFailure != null) break
                delay(SSH_READY_DELAY_MILLIS)
                attempt++
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            manager.disconnectDshControlBridge(sshAttempt)
            throw cancelled
        }
        if (channels.channel(hostId) == null) {
            val currentFailure = SshAttemptWaitPolicy.failureReason(
                sshAttempt.isDisconnected,
                sshAttempt.disconnectReason,
            )
            if (currentFailure != null) {
                Timber.d(
                    "Current SSH attempt ended hostId=%s generation=%d reason=%s",
                    hostId.value,
                    generation,
                    currentFailure,
                )
            }
        }
        if (!isCurrentGeneration(hostId, generation)) {
            manager.disconnectDshControlBridge(sshAttempt)
            return
        }
        if (channels.channel(hostId) == null) {
            val reason = SshAttemptWaitPolicy.failureReason(sshAttempt.isDisconnected, sshAttempt.disconnectReason)
            val detail = if (reason == DisconnectReason.AUTH_FAIL) {
                "SSH authentication failed"
            } else {
                "SSH connection did not become ready${reason?.let { " ($it)" } ?: ""}"
            }
            Timber.w(
                "SSH connection did not become ready for DSH hostId=%s generation=%d reason=%s",
                hostId.value,
                generation,
                reason,
            )
            if (reason == DisconnectReason.AUTH_FAIL) {
                publishIfCurrent(hostId, generation) { it.copy(phase = HostConnectionPhase.ERROR, error = detail) }
            } else {
                scheduleReconnect(hostId, generation, detail)
            }
            return
        }

        val forwardFactory = SshBackedLocalForwardFactory(channels)
        val bootstrapReader = SshDshBootstrapReader(hostId, channels, dispatchers.io)
        var bootstrapLocalPort: Int? = null
        var bootstrapMaterial: DshBootstrapMaterial? = null
        var authSession: LoopbackDshAuthSession? = null

        suspend fun describe(
            target: com.dsh.t.remote.connection.DshLoopbackTarget,
            localPort: Int,
            session: LoopbackDshAuthSession?,
        ): HostDescribeResponse {
            val transport = LoopbackDshTransport(localPort, dispatchers.io, authSession = session)
            return when (
                val result = DshMobileApiClient(
                    target.hostId,
                    transport,
                    transport,
                    diagnosticObserver = diagnosticObserver(target.hostId),
                    parsingDispatcher = dispatchers.default,
                ).hostDescribe()
            ) {
                is DshApiResult.Success -> HostDescribeResponse(200, result.value)
                is DshApiResult.Failure -> result.error.toDescribeResponse()
            }
        }

        val probe = HostDescribeProbe { target, localPort ->
            // A missing helper is expected on legacy hosts and before a newly launched rc1 process has
            // published its material. Retry the read on the next probe while keeping one
            // material/cookie session for this forward and generation.
            if (bootstrapLocalPort != localPort || bootstrapMaterial == null) {
                bootstrapLocalPort = localPort
                bootstrapMaterial = bootstrapReader.read(target.port)
                // A local forward is the carrier scope of the cookie. Never carry a session to a
                // different forward, even when the allocator happens to reuse a port later.
                authSession = null
            }
            val currentSession = authSession
            if (currentSession != null) {
                describe(target, localPort, currentSession)
            } else {
                val anonymous = describe(target, localPort, null)
                val material = bootstrapMaterial
                if (anonymous.statusCode == 401 && material != null) {
                    // host.describe is read-only, so this is the sole request allowed to be
                    // retried after the one-time root-token-to-cookie exchange. Runtime RPCs are
                    // never replayed by the transports.
                    val candidate = LoopbackDshAuthSession(
                        localPort = localPort,
                        authenticatedRootUrl = material.authenticatedRootUrl,
                        ioDispatcher = dispatchers.io,
                    )
                    candidate.authenticate()
                    authSession = candidate
                    describe(target, localPort, candidate)
                } else {
                    if (anonymous.description != null && material != null) {
                        // Some compatible hosts expose host.describe anonymously but still guard
                        // the runtime surface. Defer the exchange until the first runtime request.
                        authSession = LoopbackDshAuthSession(
                            localPort = localPort,
                            authenticatedRootUrl = material.authenticatedRootUrl,
                            ioDispatcher = dispatchers.io,
                        )
                    }
                    anonymous
                }
            }
        }
        val coordinator = HostConnectionCoordinator(
            forwardFactory = forwardFactory,
            describeProbe = probe,
            commandLauncher = FixedDshRemoteLauncher(
                SshFixedDshCommandExecutor(hostId, channels, dispatchers.io),
            ),
            compatibilityPolicy = DshCompatibilityPolicy(requiredCapabilities = emptySet()),
            launchProbeAttempts = DSH_START_PROBE_ATTEMPTS,
            launchProbeDelay = DSH_START_PROBE_DELAY_MILLIS,
        )
        val config = HostConnectionConfig(
            hostId = hostId,
            dshPort = host.dshPort,
            launchStrategy = RemoteLaunchStrategy.DSH_HEADLESS,
        )
        var registered = false
        try {
            var result: HostConnectResult
            var connectionAttempt = 0
            do {
                result = coordinator.connect(config)
                connectionAttempt++
                if (result !is HostConnectResult.Failed || connectionAttempt >= DSH_CONNECT_ATTEMPTS) break
                delay(DSH_CONNECT_RETRY_MILLIS)
            } while (true)
            if (!isCurrentGeneration(hostId, generation)) {
                coordinator.disconnect(hostId)
                return
            }
            val online = result as? HostConnectResult.Online
            val localPort = online?.state?.localPort
            if (localPort == null) {
                publishIfCurrent(hostId, generation) {
                    val state = when (result) {
                        is HostConnectResult.Incompatible -> result.state
                        is HostConnectResult.PortOccupied -> result.state
                        is HostConnectResult.CliMissing -> result.state
                        is HostConnectResult.Failed -> result.state
                        is HostConnectResult.Online -> result.state
                    }
                    it.copy(phase = state.phase, generation = generation, error = state.error)
                }
                val failureState = when (result) {
                    is HostConnectResult.Incompatible -> result.state
                    is HostConnectResult.PortOccupied -> result.state
                    is HostConnectResult.CliMissing -> result.state
                    is HostConnectResult.Failed -> result.state
                    is HostConnectResult.Online -> result.state
                }
                Timber.w(
                    "DSH runtime connection failed hostId=%s generation=%d phase=%s detail=%s",
                    hostId.value,
                    generation,
                    failureState.phase,
                    failureState.error?.replace(Regex("[\\r\\n]+"), " ")?.take(240),
                )
                coordinator.disconnect(hostId)
                if (result is HostConnectResult.Failed && isCurrentGeneration(hostId, generation)) {
                    scheduleReconnect(hostId, generation, failureState.error)
                }
                return
            }

            Timber.i("DSH runtime online hostId=%s generation=%d localPort=%d", hostId.value, generation, localPort)

            val runtimeAuthSession = authSession?.takeIf { it.localPort == localPort }
            val http = LoopbackDshTransport(localPort, dispatchers.io, authSession = runtimeAuthSession)
            val events = NegotiatingDshEventTransport(
                webSocket = LoopbackDshWebSocketTransport(localPort, authSession = runtimeAuthSession),
                sse = http,
            )
            val rawApi = DshMobileApiClient(
                hostId,
                http,
                events,
                diagnosticObserver = diagnosticObserver(hostId),
                parsingDispatcher = dispatchers.default,
            )
            val api = NegotiatedDshMobileApi(
                rawApi,
                com.dsh.t.remote.dsh.DshV3EventNormalizer(rawApi, sessionCache.textBodyStore())::toHistoryEntry,
            )
            val runtime = Runtime(
                hostId = hostId,
                generation = generation,
                coordinator = coordinator,
                api = api,
                fileTransfer = DshFileTransferV2Client(http),
                fileBrowser = DshFileBrowserV1Client(http),
                description = online.state.description,
            )
            prepareStreamJobs(runtime)
            val commit = lifecycle.commit(hostId, generation, runtime)
            if (!commit.accepted) {
                runtime.close()
                return
            }
            registered = true
            commit.previous?.let { previous ->
                runtimes.remove(hostId, previous)
                previous.close()
            }
            cancelReconnect(hostId)
            reconnectAttempts.computeIfAbsent(hostId) { AtomicLong() }.set(0)
            startStreamJobs(runtime)
            if (isCurrent(runtime)) scope.launch { refresh(runtime) }
        } finally {
            if (!registered) coordinator.disconnect(hostId)
            if (!registered || !isCurrentGeneration(hostId, generation)) {
                manager.disconnectDshControlBridge(sshAttempt)
            }
        }
    }

    fun disconnect(hostId: HostId) {
        val disconnection = lifecycle.disconnect(hostId)
        connectionJobs.remove(hostId)?.cancel()
        refreshJobs.remove(hostId)?.cancel()
        cancelHealthProbe(hostId)
        cancelReconnect(hostId)
        reconnectAttempts.remove(hostId)
        clearAssistantStreamBaselines(hostId)
        disconnection.previous?.let { previous ->
            runtimes.remove(hostId, previous)
            previous.close()
        }
    }

    /** Stops every local DSH tunnel and prevents an in-flight or delayed reconnect from reviving it. */
    fun disconnectAll() {
        val hostIds = buildSet {
            addAll(_snapshot.value.hosts.keys)
            addAll(generations.keys)
            addAll(connectionJobs.keys)
            addAll(refreshJobs.keys)
            addAll(healthProbeFlights.keys)
            addAll(runtimes.keys)
        }
        hostIds.forEach(::disconnect)
    }

    /** Coalesces list refreshes so simultaneous mutations cannot queue duplicate full snapshots. */
    fun refresh(hostId: HostId): Job = refreshDeferred(hostId)

    /** Probes only the current Host generation; callers decide whether an unhealthy result reconnects. */
    internal suspend fun probeCurrentHostHealth(
        hostId: HostId,
        expectedGeneration: Long,
        timeoutMillis: Long = HOST_HEALTH_PROBE_TIMEOUT_MILLIS,
    ): HostHealthProbeResult {
        require(timeoutMillis > 0L) { "timeoutMillis must be positive" }
        val runtime = runtimes[hostId]?.takeIf { it.generation == expectedGeneration && isCurrent(it) }
            ?: return HostHealthProbeResult.NotCurrent
        val deferred = synchronized(healthProbeFlights) {
            val existing = healthProbeFlights[hostId]
            if (existing?.generation == expectedGeneration && existing.job.isActive) {
                existing.job
            } else {
                existing?.job?.cancel()
                lateinit var created: Deferred<HostHealthProbeResult>
                created = scope.async(start = CoroutineStart.LAZY) {
                    performHostHealthProbe(runtime, expectedGeneration, timeoutMillis)
                }
                val flight = HealthProbeFlight(expectedGeneration, created)
                healthProbeFlights[hostId] = flight
                created.invokeOnCompletion { healthProbeFlights.remove(hostId, flight) }
                created.start()
                created
            }
        }
        return awaitHostHealthProbe(deferred)
    }

    /** Requests the existing generation-checked reconnect path for a Host-level health failure. */
    internal fun requestReconnect(
        hostId: HostId,
        expectedGeneration: Long,
        detail: String,
        urgent: Boolean = true,
    ): Boolean {
        val runtime = runtimes[hostId] ?: return false
        if (runtime.generation != expectedGeneration || !isCurrent(runtime)) return false
        scheduleReconnect(hostId, expectedGeneration, detail, urgent)
        return true
    }

    private suspend fun performHostHealthProbe(
        runtime: Runtime,
        expectedGeneration: Long,
        timeoutMillis: Long,
    ): HostHealthProbeResult {
        val response = try {
            withTimeout(timeoutMillis) { runtime.api.hostDescribe() }
        } catch (_: TimeoutCancellationException) {
            return if (isCurrent(runtime) && runtime.generation == expectedGeneration) {
                HostHealthProbeResult.Unhealthy(expectedGeneration, "timeout")
            } else {
                HostHealthProbeResult.NotCurrent
            }
        }
        if (!isCurrent(runtime) || runtime.generation != expectedGeneration) {
            return HostHealthProbeResult.NotCurrent
        }
        return when (response) {
            is DshApiResult.Success -> HostHealthProbeResult.Healthy(expectedGeneration)

            is DshApiResult.Failure -> HostHealthProbeResult.Unhealthy(
                expectedGeneration,
                healthProbeReasonCode(response.error),
            )
        }
    }

    private fun cancelHealthProbe(hostId: HostId) {
        synchronized(healthProbeFlights) {
            healthProbeFlights.remove(hostId)?.job?.cancel()
        }
    }

    internal suspend fun refreshAndAwait(hostId: HostId): HostRefreshResult = try {
        refreshDeferred(hostId).await()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HostRefreshResult.FAILED
    }

    private fun refreshDeferred(hostId: HostId): Deferred<HostRefreshResult> {
        refreshJobs[hostId]?.let { existing ->
            if (existing.isActive) return existing
            refreshJobs.remove(hostId, existing)
        }
        lateinit var job: Deferred<HostRefreshResult>
        job = scope.async(start = CoroutineStart.LAZY) {
            runtimes[hostId]?.let { refresh(it) } ?: HostRefreshResult.NOT_CURRENT
        }
        val existing = refreshJobs.putIfAbsent(hostId, job)
        if (existing != null) {
            job.cancel()
            return existing
        }
        job.invokeOnCompletion { refreshJobs.remove(hostId, job) }
        job.start()
        return job
    }

    suspend fun toolDetails(
        session: DshSessionRef,
        ref: com.dsh.t.remote.model.DshDetailsRef,
        offset: Int,
        limit: Int,
    ): DshApiResult<com.dsh.t.remote.model.DshSessionSyncV3DetailChunk> = apiFor(session.hostId)?.sessionSyncV3Details(session, ref, offset, limit) ?: unavailable(session.hostId)

    suspend fun history(ref: DshSessionRef, beforeSeq: Int? = null): DshApiResult<DshSessionHistory> = apiFor(ref.hostId)?.history(ref, beforeSeq, HISTORY_PAGE_SIZE)
        ?: unavailable(ref.hostId)

    /** Uses the bounded repair page size without changing the UI's small history page contract. */
    internal suspend fun historyRepair128(ref: DshSessionRef, beforeSeq: Int? = null): DshApiResult<DshSessionHistory> = apiFor(ref.hostId)?.history(ref, beforeSeq, HISTORY_REPAIR_PAGE_SIZE)
        ?: unavailable(ref.hostId)

    suspend fun historyDelta(ref: DshSessionRef, afterSeq: Long): DshApiResult<com.dsh.t.remote.model.DshSessionDelta> = apiFor(ref.hostId)?.historyDelta(ref, afterSeq, HISTORY_DELTA_EVENT_LIMIT)
        ?: unavailable(ref.hostId)

    suspend fun sessionSyncDescription(hostId: HostId): DshApiResult<DshSessionSyncDescription> = apiFor(hostId)?.sessionSyncDescription() ?: unavailable(hostId)

    suspend fun sessionSyncSnapshot(hostId: HostId): DshApiResult<DshSessionSyncSnapshot> = apiFor(hostId)?.sessionSyncSnapshot() ?: unavailable(hostId)

    suspend fun createSession(workspace: DshWorkspaceRef): DshApiResult<DshSessionRef> {
        val api = apiFor(workspace.hostId) ?: return unavailable(workspace.hostId)
        return when (val result = api.createSession(workspace = workspace)) {
            is DshApiResult.Success -> {
                refresh(workspace.hostId)
                DshApiResult.Success(result.value.ref, result.rawEnvelope)
            }

            is DshApiResult.Failure -> result
        }
    }

    suspend fun createWorkspace(hostId: HostId, path: String): DshApiResult<DshWorkspaceCreateResult> {
        val api = apiFor(hostId) ?: return unavailable(hostId)
        return api.createWorkspace(path).also { result ->
            if (result is DshApiResult.Success) refresh(hostId)
        }
    }

    suspend fun listDirectory(hostId: HostId, path: String? = null): DshApiResult<DshDirectoryListing> = apiFor(hostId)?.listDirectory(path) ?: unavailable(hostId)

    suspend fun createDirectory(
        hostId: HostId,
        path: String,
        name: String,
    ): DshApiResult<DshDirectoryCreateResult> = apiFor(hostId)?.createDirectory(path, name) ?: unavailable(hostId)

    suspend fun searchSessions(hostId: HostId, query: String): DshApiResult<DshSessionSearchResult> = apiFor(hostId)?.searchSessions(query) ?: unavailable(hostId)

    suspend fun renameSession(ref: DshSessionRef, title: String): DshApiResult<DshSessionRenameResult> {
        val api = apiFor(ref.hostId) ?: return unavailable(ref.hostId)
        return api.renameSession(ref, title).also { result ->
            if (result is DshApiResult.Success) refresh(ref.hostId)
        }
    }

    suspend fun forkSession(ref: DshSessionRef, atSeq: Int? = null): DshApiResult<DshSessionForkResult> {
        val api = apiFor(ref.hostId) ?: return unavailable(ref.hostId)
        return api.forkSession(ref, atSeq).also { result ->
            if (result is DshApiResult.Success) refresh(ref.hostId)
        }
    }

    suspend fun loadAttachment(
        ref: DshSessionRef,
        attachmentId: String,
    ): DshApiResult<DshSessionAttachmentResult> = apiFor(ref.hostId)?.loadAttachment(ref, attachmentId) ?: unavailable(ref.hostId)

    suspend fun archiveSession(ref: DshSessionRef): DshApiResult<DshArchivedSessions> {
        val api = apiFor(ref.hostId) ?: return unavailable(ref.hostId)
        return api.archiveSession(ref).also { result ->
            if (result is DshApiResult.Success) refresh(ref.hostId)
        }
    }

    suspend fun updateQueue(
        ref: DshSessionRef,
        itemId: String,
        action: DshQueueAction,
    ): DshApiResult<DshAcceptedResult> = apiFor(ref.hostId)?.updateQueue(ref, itemId, action) ?: unavailable(ref.hostId)

    suspend fun renameWorkspace(workspace: DshWorkspaceRef, title: String): DshApiResult<DshWorkspace> {
        val api = apiFor(workspace.hostId) ?: return unavailable(workspace.hostId)
        return api.renameWorkspace(workspace, title).also { result ->
            if (result is DshApiResult.Success) refresh(workspace.hostId)
        }
    }

    suspend fun deleteWorkspace(workspace: DshWorkspaceRef): DshApiResult<DshWorkspaceDeleteResult> {
        val api = apiFor(workspace.hostId) ?: return unavailable(workspace.hostId)
        return api.deleteWorkspace(workspace).also { result ->
            if (result is DshApiResult.Success) refresh(workspace.hostId)
        }
    }

    suspend fun insertWorkspaceBefore(
        workspace: DshWorkspaceRef,
        beforeWorkspace: DshWorkspaceRef?,
    ): DshApiResult<DshWorkspaceOrder> {
        val api = apiFor(workspace.hostId) ?: return unavailable(workspace.hostId)
        if (beforeWorkspace != null && beforeWorkspace.hostId != workspace.hostId) {
            return DshApiResult.Failure(DshApiError.HostMismatch(workspace.hostId, beforeWorkspace.hostId))
        }
        return api.insertWorkspaceBefore(workspace, beforeWorkspace).also { result ->
            if (result is DshApiResult.Success) refresh(workspace.hostId)
        }
    }

    suspend fun insertSessionBefore(
        workspace: DshWorkspaceRef,
        session: DshSessionRef,
        beforeSession: DshSessionRef?,
    ): DshApiResult<DshWorkspace> {
        val api = apiFor(workspace.hostId) ?: return unavailable(workspace.hostId)
        val foreignHost = listOfNotNull(session.hostId, beforeSession?.hostId)
            .firstOrNull { it != workspace.hostId }
        if (foreignHost != null) {
            return DshApiResult.Failure(DshApiError.HostMismatch(workspace.hostId, foreignHost))
        }
        return api.insertSessionBefore(workspace, session, beforeSession).also { result ->
            if (result is DshApiResult.Success) refresh(workspace.hostId)
        }
    }

    suspend fun listSubagents(parent: DshSessionRef): DshApiResult<DshSubagentCatalog> = apiFor(parent.hostId)?.listSubagents(parent) ?: unavailable(parent.hostId)

    suspend fun subagentHistory(
        parent: DshSessionRef,
        child: DshSessionRef,
        mode: DshSubagentMode,
        beforeSeq: Int? = null,
    ): DshApiResult<DshSubagentHistory> = apiFor(parent.hostId)?.subagentHistory(parent, child, mode, beforeSeq, HISTORY_PAGE_SIZE)
        ?: unavailable(parent.hostId)

    suspend fun subagentPrompt(
        parent: DshSessionRef,
        child: DshSessionRef,
        content: List<DshContentBlock>,
    ): DshApiResult<DshSubagentPromptReceipt> = apiFor(parent.hostId)?.subagentPrompt(parent, child, content) ?: unavailable(parent.hostId)

    suspend fun interruptSubagent(
        parent: DshSessionRef,
        child: DshSessionRef,
    ): DshApiResult<DshAcceptedResult> = apiFor(parent.hostId)?.interruptSubagent(parent, child) ?: unavailable(parent.hostId)

    suspend fun listAgentPresets(hostId: HostId): DshApiResult<DshAgentPresetCatalog> = apiFor(hostId)?.listAgentPresets() ?: unavailable(hostId)

    suspend fun selectAgentPreset(
        ref: DshSessionRef,
        presetId: String,
    ): DshApiResult<DshAgentPresetSelection> = apiFor(ref.hostId)?.selectAgentPreset(ref, presetId) ?: unavailable(ref.hostId)

    suspend fun prompt(ref: DshSessionRef, text: String, mode: String): DshApiResult<Boolean> {
        if (text.isBlank()) return DshApiResult.Failure(DshApiError.Protocol("Prompt must not be blank"))
        return prompt(ref, listOf(DshPromptPart.Text(text.trim())), mode)
    }

    suspend fun prompt(
        ref: DshSessionRef,
        parts: List<DshPromptPart>,
        mode: String,
    ): DshApiResult<Boolean> {
        if (parts.isEmpty()) return DshApiResult.Failure(DshApiError.Protocol("Prompt must not be empty"))
        return apiFor(ref.hostId)?.prompt(ref, mode, parts)
            ?: unavailable(ref.hostId)
    }

    suspend fun executeCommand(ref: DshSessionRef, line: String): DshApiResult<DshCommandExecution> = apiFor(ref.hostId)?.executeCommand(ref, line) ?: unavailable(ref.hostId)

    suspend fun cancel(ref: DshSessionRef): DshApiResult<Boolean> = apiFor(ref.hostId)?.cancel(ref) ?: unavailable(ref.hostId)

    suspend fun models(ref: DshSessionRef): DshApiResult<DshSessionModels> = apiFor(ref.hostId)?.models(ref) ?: unavailable(ref.hostId)

    suspend fun selectModel(
        ref: DshSessionRef,
        selection: DshModelSelection,
    ): DshApiResult<DshModelSelection> = apiFor(ref.hostId)?.selectModel(ref, selection) ?: unavailable(ref.hostId)

    suspend fun createGoal(
        ref: DshSessionRef,
        objective: String,
        maxGoalRounds: Int? = null,
    ): DshApiResult<DshGoalMutationResult> = apiFor(ref.hostId)?.createGoal(ref, objective, maxGoalRounds) ?: unavailable(ref.hostId)

    suspend fun pauseGoal(ref: DshSessionRef, goal: DshGoalRef): DshApiResult<DshGoalMutationResult> = apiFor(ref.hostId)?.pauseGoal(ref, goal) ?: unavailable(ref.hostId)

    suspend fun resumeGoal(ref: DshSessionRef, goal: DshGoalRef): DshApiResult<DshGoalMutationResult> = apiFor(ref.hostId)?.resumeGoal(ref, goal) ?: unavailable(ref.hostId)

    suspend fun clearGoal(ref: DshSessionRef, goal: DshGoalRef): DshApiResult<DshGoalClearResult> = apiFor(ref.hostId)?.clearGoal(ref, goal) ?: unavailable(ref.hostId)

    suspend fun thinkingTranslationDescribe(
        hostId: HostId,
    ): DshApiResult<DshThinkingTranslationDescription> = apiFor(hostId)?.thinkingTranslationDescribe() ?: unavailable(hostId)

    suspend fun translateThinking(
        hostId: HostId,
        request: DshThinkingTranslationRequest,
    ): DshApiResult<DshThinkingTranslationProjection> = apiFor(hostId)?.translateThinking(request) ?: unavailable(hostId)

    suspend fun respond(ref: HostRpcRef, result: DshResponseResult): DshApiResult<Boolean> {
        val api = apiFor(ref.hostId) ?: return unavailable(ref.hostId)
        return when (val response = api.respond(ref.rpcId, result)) {
            is DshApiResult.Success -> interactionResponseResult(response.value).let { mapped ->
                when (mapped) {
                    is DshApiResult.Success -> mapped.copy(rawEnvelope = response.rawEnvelope)
                    is DshApiResult.Failure -> mapped
                }
            }

            is DshApiResult.Failure -> response
        }
    }

    private fun diagnosticObserver(hostId: HostId): DshApiDiagnosticObserver = DshApiDiagnosticObserver { failure ->
        diagnosticLog.record(
            category = "protocol",
            operation = "api_failure",
            outcome = "failed",
            hostId = hostId.value,
            eventType = "api/${failure.operation.lowercase().take(64)}",
            durationMs = failure.durationMs,
            statusCode = failure.statusCode,
            errorClass = failure.errorClass,
        )
    }

    private suspend fun refresh(runtime: Runtime): HostRefreshResult = runtime.refreshMutex.withLock {
        if (!isCurrent(runtime)) return@withLock HostRefreshResult.NOT_CURRENT
        val (workspaceResult, sessionResult) = coroutineScope {
            val workspaces = async { runtime.api.listWorkspaces() }
            val sessions = async { runtime.api.listSessions() }
            workspaces.await() to sessions.await()
        }
        if (!isCurrent(runtime)) return@withLock HostRefreshResult.NOT_CURRENT
        publishIfCurrent(runtime.hostId, runtime.generation) { state ->
            val workspaceValue = (workspaceResult as? DshApiResult.Success)?.value
            state.copy(
                workspaces = workspaceValue?.items ?: state.workspaces,
                sessions = (sessionResult as? DshApiResult.Success)?.value ?: state.sessions,
                archivedSessionIds = workspaceValue?.archivedSessionIds?.toSet() ?: state.archivedSessionIds,
                error = listOfNotNull(
                    (workspaceResult as? DshApiResult.Failure)?.error?.safeMessage(),
                    (sessionResult as? DshApiResult.Failure)?.error?.safeMessage(),
                ).firstOrNull(),
            )
        }
        hostRefreshResult(workspaceResult, sessionResult)
    }

    private suspend fun handleMux(runtime: Runtime, event: DshMuxEvent) {
        val refreshWorkspace = isMobileV3WorkspaceRefreshControl(event)
        val baselineRequired = isMobileV3BaselineRequiredControl(event)
        when (event) {
            is DshMuxEvent.SessionEvent -> _sessionEvents.emit(
                NativeSessionEvent(
                    ref = DshSessionRef(runtime.hostId, event.sessionId),
                    generation = runtime.generation,
                    entry = DshHistoryEntry(event.eventJson, event.viewJson),
                    historyEpoch = event.historyEpoch,
                ),
            )

            is DshMuxEvent.SessionSubscribed -> _sessionWatermarks.emit(
                NativeSessionWatermark(
                    ref = DshSessionRef(runtime.hostId, event.sessionId),
                    generation = runtime.generation,
                    lastSeq = event.lastSeq,
                    historyEpoch = event.historyEpoch,
                ),
            )

            is DshMuxEvent.SessionStreamFailure -> _sessionStreamFailures.emit(
                NativeSessionStreamFailure(
                    ref = DshSessionRef(runtime.hostId, event.sessionId),
                    generation = runtime.generation,
                    failureKind = event.failureKind,
                    action = event.action,
                    source = event.source,
                ),
            )

            is DshMuxEvent.AssistantStream -> {
                val ref = DshSessionRef(runtime.hostId, event.sessionId)
                val key = AssistantStreamBaselineKey(ref, runtime.generation, event.historyEpoch)
                assistantStreamBaselines.compute(key) { _, current ->
                    current.acceptAssistantStreamFrame(event.frame)
                }
                _assistantStreamEvents.emit(
                    NativeAssistantStreamEvent(
                        ref = ref,
                        generation = runtime.generation,
                        historyEpoch = event.historyEpoch,
                        frame = event.frame,
                    ),
                )
                // Transient assistant frames must not mutate Host state, durable watermarks, or
                // any path observed by the sync coordinator and notification router.
                return
            }

            else -> Unit
        }
        publishIfCurrent(runtime.hostId, runtime.generation) { state ->
            val revised = state.copy(eventRevision = state.eventRevision + 1)
            when (event) {
                is DshMuxEvent.ApprovalRequested -> revised.copy(
                    pending = revised.pending.upsert(
                        PendingInteraction(
                            ref = HostRpcRef(runtime.hostId, event.rpcId),
                            session = DshSessionRef(runtime.hostId, event.sessionId),
                            kind = PendingInteractionKind.APPROVAL,
                            title = event.toolName,
                            detail = event.reason,
                            payloadJson = event.payloadJson,
                            originSeq = event.originSeq,
                        ),
                    ),
                )

                is DshMuxEvent.ApprovalResolved -> revised.copy(
                    pending = revised.pending.filterNot {
                        it.kind == PendingInteractionKind.APPROVAL &&
                            JSONObject(it.payloadJson).optString("approvalId") == event.approvalId
                    },
                )

                is DshMuxEvent.QuestionRequested -> revised.copy(
                    pending = revised.pending.upsert(
                        PendingInteraction(
                            ref = HostRpcRef(runtime.hostId, event.rpcId),
                            session = DshSessionRef(runtime.hostId, event.sessionId),
                            kind = PendingInteractionKind.QUESTION,
                            title = "Question",
                            detail = null,
                            payloadJson = event.payloadJson,
                            originSeq = event.originSeq,
                        ),
                    ),
                )

                is DshMuxEvent.QuestionResolved -> revised.copy(
                    pending = revised.pending.filterNot {
                        it.kind == PendingInteractionKind.QUESTION && it.ref.rpcId == event.questionRpcId
                    },
                )

                is DshMuxEvent.QueueSnapshot -> {
                    val session = DshSessionRef(runtime.hostId, event.sessionId)
                    revised.copy(queuedItems = revised.queuedItems + (session to event.items))
                }

                else -> revised
            }
        }
        if (baselineRequired && isCurrent(runtime)) {
            _hostStreamGaps.emit(NativeHostStreamGap(runtime.hostId, runtime.generation))
        }
        if (refreshWorkspace && isCurrent(runtime)) refresh(runtime)
    }

    private fun onStreamFailure(runtime: Runtime, streamName: String, error: Throwable) {
        if (!isCurrent(runtime)) return
        val apiError = (error as? MobileSyncReadException)?.apiError
        diagnosticLog.record(
            category = "runtime",
            operation = "event_stream",
            outcome = "failed",
            hostId = runtime.hostId.value,
            generation = runtime.generation,
            errorClass = apiError?.javaClass?.simpleName ?: error.javaClass.simpleName,
            phase = streamName,
            reasonCode = streamFailureReasonCode(error),
        )
        // A Runtime that was already online should recover promptly even when its Host is not the
        // currently visible one. Cold-start failures still use the battery-friendly background
        // schedule below.
        scheduleReconnect(runtime.hostId, runtime.generation, error.message, urgent = true)
    }

    private fun scheduleReconnect(
        hostId: HostId,
        generation: Long,
        detail: String?,
        urgent: Boolean = false,
    ) {
        if (!isCurrentGeneration(hostId, generation)) return
        val ticket = reconnectGate.tryAcquire(hostId, generation)
        if (ticket == null) {
            Timber.d(
                "Coalescing duplicate DSH runtime failure hostId=%s generation=%d",
                hostId.value,
                generation,
            )
            return
        }
        if (!isCurrentGeneration(hostId, generation)) {
            reconnectGate.release(ticket)
            return
        }
        val attempt = reconnectAttempts.computeIfAbsent(hostId) { AtomicLong() }.incrementAndGet()
        val foreground = urgent || priorityHostId == hostId
        val delayMillis = HostReconnectBackoff.delayMillis(attempt, foreground)
        publish(hostId) {
            it.copy(
                phase = HostConnectionPhase.RECONNECTING,
                error = detail?.replace(Regex("[\\r\\n]+"), " ")?.take(240),
            )
        }
        Timber.i(
            "Scheduling DSH runtime reconnect hostId=%s generation=%d attempt=%d foreground=%s delayMs=%d",
            hostId.value,
            generation,
            attempt,
            foreground,
            delayMillis,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(delayMillis)
            if (!isCurrentGeneration(hostId, generation)) return@launch
            hostId.value.toLongOrNull()
                ?.let { hostRepository.findHostById(it) }
                ?.let(::connect)
        }
        reconnectJobs.put(hostId, job)?.cancel()
        job.invokeOnCompletion {
            reconnectJobs.remove(hostId, job)
            reconnectGate.release(ticket)
        }
        job.start()
    }

    private fun cancelReconnect(hostId: HostId) {
        reconnectGate.clear(hostId)
        reconnectJobs.remove(hostId)?.cancel()
    }

    private fun clearAssistantStreamBaselines(hostId: HostId) {
        assistantStreamBaselines.keys.removeIf { key -> key.ref.hostId == hostId }
    }

    /** A network-restored event immediately retries only the Host the user is viewing. */
    private fun retryPriorityHost() {
        val hostId = priorityHostId ?: return
        if (_snapshot.value.hosts[hostId]?.phase != HostConnectionPhase.RECONNECTING) return
        Timber.i("Network restored; retrying priority DSH Host hostId=%s", hostId.value)
        cancelReconnect(hostId)
        reconnectAttempts.computeIfAbsent(hostId) { AtomicLong() }.set(0)
        connect(hostId)
    }

    /** Gives a user-selected offline Host priority over background reconnect timers. */
    fun prioritize(hostId: HostId) {
        markPriority(hostId)
        val phase = _snapshot.value.hosts[hostId]?.phase
        if (phase == HostConnectionPhase.ONLINE || phase == HostConnectionPhase.CONNECTING) return
        cancelReconnect(hostId)
        reconnectAttempts.computeIfAbsent(hostId) { AtomicLong() }.set(0)
        connect(hostId)
    }

    /** Marks the foreground Host without creating a second cold-start connection job. */
    fun markPriority(hostId: HostId) {
        priorityHostId = hostId
    }

    private fun isCurrentGeneration(hostId: HostId, generation: Long): Boolean = lifecycle.isCurrentGeneration(hostId, generation)

    private fun isCurrent(runtime: Runtime): Boolean = lifecycle.isCurrent(runtime.hostId, runtime.generation, runtime)

    private fun publishIfCurrent(
        hostId: HostId,
        generation: Long,
        transform: (NativeHostRuntimeSnapshot) -> NativeHostRuntimeSnapshot,
    ): Boolean = lifecycle.ifCurrent(hostId, generation) { publish(hostId, transform) }

    private fun apiFor(hostId: HostId): DshMobileApi? = runtimes[hostId]?.takeIf(::isCurrent)?.api

    /** Returns only the current Host's SSH-loopback-bound uploader; no network route is exposed. */
    fun fileTransferClient(hostId: HostId): DshFileTransferV2Client? = runtimes[hostId]?.takeIf(::isCurrent)?.fileTransfer

    /** Returns only the current Host's SSH-loopback-bound native file browser. */
    fun fileBrowserClient(hostId: HostId): DshFileBrowserV1Client? = runtimes[hostId]?.takeIf(::isCurrent)?.fileBrowser

    /** Reads image policy without collapsing an unavailable Host into legacy compatibility. */
    suspend fun describeFileTransfer(hostId: HostId, sessionId: String): Result<FileTransferDescription> {
        val runtime = runtimes[hostId]?.takeIf(::isCurrent)
            ?: return Result.failure(IllegalStateException("Host runtime is unavailable"))
        return runCatching { runtime.fileTransfer.describe(sessionId) }
    }

    private fun publishError(hostId: HostId, message: String) = publish(hostId) {
        it.copy(phase = HostConnectionPhase.ERROR, error = message)
    }

    private fun publishOnline(hostId: HostId, generation: Long, runtime: Runtime) {
        runtimes[hostId] = runtime
        publish(hostId) {
            it.copy(
                phase = HostConnectionPhase.ONLINE,
                generation = generation,
                dshVersion = runtime.description?.version,
                model = runtime.description?.model,
                description = runtime.description,
                error = null,
            )
        }
    }

    private fun prepareStreamJobs(runtime: Runtime) {
        runtime.muxJob = scope.launch(start = CoroutineStart.LAZY) {
            if (!isCurrent(runtime)) return@launch
            runtime.api.muxEvents()
                .catch { onStreamFailure(runtime, "mux", it) }
                .collect { event -> if (isCurrent(runtime)) handleMux(runtime, event) }
        }
        runtime.hostJob = scope.launch(start = CoroutineStart.LAZY) {
            if (!isCurrent(runtime)) return@launch
            runtime.api.hostEvents()
                .catch { onStreamFailure(runtime, "host", it) }
                .collect {
                    if (isCurrent(runtime)) {
                        publishIfCurrent(runtime.hostId, runtime.generation) { state -> state.copy(eventRevision = state.eventRevision + 1) }
                        // Host events are authoritative mutations. Do not coalesce a later event
                        // into an older in-flight read: the first read can complete before the
                        // workspace registry has committed the mutation it announced.
                        refresh(runtime)
                    }
                }
        }
    }

    private fun startStreamJobs(runtime: Runtime) {
        if (!isCurrent(runtime)) return
        runtime.muxJob?.start()
        runtime.hostJob?.start()
    }

    private fun publish(hostId: HostId, transform: (NativeHostRuntimeSnapshot) -> NativeHostRuntimeSnapshot) {
        _snapshot.update { aggregate ->
            val current = aggregate.hosts[hostId] ?: NativeHostRuntimeSnapshot(hostId)
            aggregate.copy(hosts = aggregate.hosts + (hostId to transform(current)))
        }
    }

    override fun close() {
        connectionJobs.values.forEach(Job::cancel)
        connectionJobs.clear()
        refreshJobs.values.forEach(Job::cancel)
        refreshJobs.clear()
        reconnectJobs.values.forEach(Job::cancel)
        reconnectJobs.clear()
        healthProbeFlights.values.forEach { it.job.cancel() }
        healthProbeFlights.clear()
        reconnectGate.clear()
        disconnectAll()
        connectivityObservation?.cancel()
        runtimes.values.forEach(Runtime::close)
        runtimes.clear()
        scope.cancel()
    }

    private class Runtime(
        val hostId: HostId,
        val generation: Long,
        val coordinator: HostConnectionCoordinator,
        val api: DshMobileApi,
        val fileTransfer: DshFileTransferV2Client,
        val fileBrowser: DshFileBrowserV1Client,
        val description: com.dsh.t.remote.model.DshHostDescription?,
    ) : Closeable {
        val refreshMutex = Mutex()
        var muxJob: Job? = null
        var hostJob: Job? = null

        override fun close() {
            muxJob?.cancel()
            hostJob?.cancel()
            coordinator.disconnect(hostId)
        }
    }

    private data class HealthProbeFlight(
        val generation: Long,
        val job: Deferred<HostHealthProbeResult>,
    )

    private companion object {
        const val SESSION_EVENT_BUFFER = 256
        const val SSH_READY_ATTEMPTS = 1_200
        const val SSH_READY_DELAY_MILLIS = 50L
        const val DSH_CONNECT_ATTEMPTS = 2
        const val DSH_CONNECT_RETRY_MILLIS = 500L
        const val DSH_START_PROBE_ATTEMPTS = 80
        const val DSH_START_PROBE_DELAY_MILLIS = 250L
        const val HOST_HEALTH_PROBE_TIMEOUT_MILLIS = 2_000L

        // Large tool-heavy turns make 200-message history responses several megabytes over the
        // SSH loopback tunnel. Smaller pages reach the UI quickly and are backfilled in order.
        const val HISTORY_PAGE_SIZE = 8
        const val HISTORY_REPAIR_PAGE_SIZE = 128

        // Keep each plugin scan short so user-visible session/model RPCs are never queued behind a
        // multi-megabyte tool-heavy delta. The coordinator keeps paging until it is caught up.
        const val HISTORY_DELTA_EVENT_LIMIT = 64
    }
}

internal fun launchSingleConnection(
    scope: CoroutineScope,
    jobs: ConcurrentHashMap<HostId, Job>,
    hostId: HostId,
    block: suspend () -> Unit,
): Job = synchronized(jobs) {
    jobs[hostId]?.takeIf { it.isActive }?.let { return@synchronized it }

    val job = scope.launch(start = CoroutineStart.LAZY) { block() }
    jobs[hostId] = job
    job.invokeOnCompletion { jobs.remove(hostId, job) }
    job.start()
    job
}

private fun List<PendingInteraction>.upsert(value: PendingInteraction): List<PendingInteraction> = filterNot { it.ref == value.ref } + value

/**
 * Keeps the reconnect snapshot dense without ever inventing a durable sequence or carrying raw
 * model payloads. Invalid or out-of-order transient frames leave the last safe snapshot intact.
 */
private fun DshAssistantStreamBaseline?.acceptAssistantStreamFrame(
    frame: DshAssistantStreamFrame,
): DshAssistantStreamBaseline? {
    return when (frame) {
        is DshAssistantStreamFrame.Baseline -> {
            if (this == null || frame.revision >= revision) frame.baseline else this
        }

        is DshAssistantStreamFrame.Start -> {
            val current = this ?: return null
            if (current.revision == Long.MAX_VALUE || frame.revision != current.revision + 1L) return current
            DshAssistantStreamBaseline(
                revision = frame.revision,
                activeAttempt = DshAssistantStreamAttempt(
                    attemptId = frame.attemptId,
                    startedAfterSeq = frame.startedAfterSeq,
                    turn = frame.turn,
                    step = frame.step,
                    nextIndex = 0,
                    stream = emptyList(),
                ),
            )
        }

        is DshAssistantStreamFrame.Chunk -> {
            val current = this ?: return null
            val attempt = current.activeAttempt ?: return current
            if (
                current.revision == Long.MAX_VALUE ||
                frame.revision != current.revision + 1L ||
                attempt.nextIndex == Int.MAX_VALUE ||
                frame.attemptId != attempt.attemptId ||
                frame.index != attempt.nextIndex
            ) {
                return current
            }
            DshAssistantStreamBaseline(
                revision = frame.revision,
                activeAttempt = attempt.copy(
                    nextIndex = attempt.nextIndex + 1,
                    stream = attempt.stream + DshAssistantStreamTimedChunk(frame.time, frame.chunk),
                ),
            )
        }

        is DshAssistantStreamFrame.End -> {
            val current = this ?: return null
            val attempt = current.activeAttempt ?: return current
            if (
                current.revision == Long.MAX_VALUE ||
                frame.revision != current.revision + 1L ||
                frame.attemptId != attempt.attemptId ||
                frame.index != attempt.nextIndex
            ) {
                return current
            }
            DshAssistantStreamBaseline(revision = frame.revision)
        }
    }
}

private fun DshApiError.toDescribeResponse(): HostDescribeResponse = when (this) {
    is DshApiError.Transport -> HostDescribeResponse(
        statusCode = statusCode,
        bodyPreview = message.take(256),
        transportMessage = if (statusCode == null) message else null,
    )

    is DshApiError.Protocol -> HostDescribeResponse(statusCode = 200, bodyPreview = message.take(256))

    is DshApiError.Rpc -> HostDescribeResponse(statusCode = 200, bodyPreview = message.take(256))

    is DshApiError.HostMismatch -> HostDescribeResponse(transportMessage = "Host mismatch")
}

private fun DshApiError.safeMessage(): String = when (this) {
    is DshApiError.Transport -> message
    is DshApiError.Protocol -> message
    is DshApiError.Rpc -> message
    is DshApiError.HostMismatch -> "Host mismatch"
}.replace(Regex("[\\r\\n]+"), " ").take(240)

private fun <T> unavailable(hostId: HostId): DshApiResult<T> = DshApiResult.Failure(DshApiError.Transport(message = "Host ${hostId.value} is not online"))
