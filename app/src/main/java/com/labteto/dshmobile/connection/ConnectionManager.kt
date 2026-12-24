package com.labteto.dshmobile.connection

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.core.content.ContextCompat
import com.labteto.dshmobile.core.wire.ConnectionLoop
import com.labteto.dshmobile.core.wire.ConnectionState
import com.labteto.dshmobile.core.wire.DshApiClient
import com.labteto.dshmobile.core.wire.dto.HostDescription
import com.labteto.dshmobile.core.wire.LoopConfig
import com.labteto.dshmobile.core.wire.GenerationFailure
import com.labteto.dshmobile.core.wire.HandshakeStep
import com.labteto.dshmobile.core.wire.LoopSinks
import com.labteto.dshmobile.ui.screens.connect.ConnectFailure
import com.labteto.dshmobile.core.wire.HostGeneration
import com.labteto.dshmobile.core.wire.RemoteStreamMux
import com.labteto.dshmobile.core.wire.dto.RemoteEventFrame
import com.labteto.dshmobile.core.wire.TransportFailure
import com.labteto.dshmobile.core.wire.TransportFailures
import com.labteto.dshmobile.tailnet.PeerMeshManager
import com.labteto.dshmobile.tailnet.TailnetManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the live connection to one harness: the ConnectionLoop (readiness
 * handshake + reconnect/backoff), the foreground service binding for
 * background operation, and the UI state mirror. Single active host at a time.
 */
@Singleton
class ConnectionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clientFactory: HarnessClientFactory,
    private val hostsStore: HostsStore,
    private val peerMeshManager: PeerMeshManager,
    private val tailnetManager: TailnetManager,
) : HarnessConnection {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(ConnectionUiState())
    override val state: StateFlow<ConnectionUiState> = _state.asStateFlow()

    private var loop: ConnectionLoop? = null
    private var api: DshApiClient? = null
    private var activeHost: HostConfig? = null

    /** Handshakes completed over the manager's life: each CONNECTED state is numbered (`connectedGeneration`). */
    private var generationsOpened = 0

    /**
     * The current generation, or null while disconnected.
     *
     * Screens need it for two things the unary client cannot give them: the mux, to open a
     * session journal or the control stream, and the `clientId` every waterfall answer has to
     * carry. It is replaced wholesale on each reconnect, so nothing may cache the mux out of it.
     */
    @Volatile
    override var generation: HostGeneration? = null
        private set

    /**
     * Host event frames (screens subscribe here).
     *
     * One flow now, where there were two: 0.1.2 delivers notifications and pending waterfalls
     * on the single `$events` stream, and the mux/host split it replaced no longer exists.
     *
     * Nothing here is replayed after a reconnect. State that must survive one has to come from
     * a query or a stream baseline instead — an `emit` that arrives while disconnected is gone.
     */
    override val eventFrames = kotlinx.coroutines.flow.MutableSharedFlow<RemoteEventFrame>(extraBufferCapacity = 256)

    private val sinks = object : LoopSinks {
        override fun onEventFrame(frame: RemoteEventFrame) {
            eventFrames.tryEmit(frame)
        }

        override fun onConnected(generation: HostGeneration) {
            this@ConnectionManager.generation = generation
            val host = activeHost
            if (host != null) scope.launch { hostsStore.touchHost(host.id) }
            // Numbered, so a reconnect is a new value even to a collector that missed the drop before it: the
            // state is otherwise equal to the last generation's (see ConnectionUiState.connectedGeneration).
            generationsOpened += 1
            _state.value = ConnectionUiState(
                phase = ConnectionPhase.CONNECTED,
                host = activeHost,
                description = generation.description,
                stage = ConnectStage.Connected,
                failure = null,
                attempts = 0,
                hasConnected = true,
                connectedGeneration = generationsOpened,
            )
            maybeStartService()
        }

        override fun onStateChange(state: ConnectionState) {
            val current = _state.value
            val phase = when {
                state == ConnectionState.CONNECTED -> ConnectionPhase.CONNECTED
                // The loop opens every generation the same way, but the first one is not a
                // *re*connect — calling it that is what let a never-connected attempt look like a
                // healthy session dropping, and hid it from the connect screen entirely.
                current.hasConnected -> ConnectionPhase.RECONNECTING
                else -> ConnectionPhase.CONNECTING
            }
            // Note: does not clear `failure`. The loop emits this on every retry, so clearing here
            // would erase the explanation a fraction of a second after showing it.
            _state.value = current.copy(phase = phase)
        }

        override fun onHandshakeStep(step: HandshakeStep) {
            val stage = when (step) {
                HandshakeStep.OPENING_MUX -> ConnectStage.OpeningStreams
                HandshakeStep.AWAITING_READY -> ConnectStage.Verifying
            }
            _state.value = _state.value.copy(stage = stage)
        }

        override fun onGenerationFailed(attempt: Int, failure: GenerationFailure) {
            val host = activeHost
            _state.value = _state.value.copy(
                failure = ConnectFailure.from(failure, relay = host?.isRelay == true),
                attempts = attempt,
            )
            if (host != null && isTerminalForRelay(host, failure)) stopRetrying()
        }
    }

    override val connectedApi: DshApiClient? get() = api

    /**
     * Start driving [config]. Progress and failure arrive through [state], not a callback.
     *
     * There used to be a 2500ms timer here that reported failure if the phase was still CONNECTING.
     * It could never fire: the loop's first act is to publish RECONNECTING, so the phase had always
     * moved on by the time the timer checked. The result was a Connect button that stayed disabled
     * forever with nothing on screen. The loop now reports each failed generation directly, which
     * is both sooner and specific.
     */
    override suspend fun connect(config: HostConfig) {
        disconnect()
        activeHost = config
        _state.value = ConnectionUiState(
            phase = ConnectionPhase.CONNECTING,
            host = config,
            stage = ConnectStage.OpeningStreams,
        )
        api = clientFactory.clientFor(config)
        val loop = ConnectionLoop(muxFactory(config), sinks, LoopConfig())
        this.loop = loop
        loop.start()
        hostsStore.upsertHost(config)
    }

    override fun disconnect() {
        loop?.stop()
        loop = null
        api = null
        generation = null
        activeHost = null
        stopService()
        _state.value = ConnectionUiState()
    }

    override fun reconnectIfNeeded() {
        val host = activeHost ?: return
        loop?.stop()
        scope.launch {
            // Rebuilding through the factory rather than reusing `api` blindly: a relay token can be
            // rotated or dropped while the app is backgrounded, and the credential is baked into the
            // client at construction. This is the path [KeepAliveWorker] takes, which is exactly
            // when that is most likely to have happened.
            api = clientFactory.clientFor(host)
            loop = ConnectionLoop(muxFactory(host), sinks, LoopConfig()).also { it.start() }
        }
    }

    /**
     * A per-generation mux builder for [host].
     *
     * The loop calls this once per attempt and owns the socket's lifetime, so the credential is
     * re-read on every reconnect rather than baked in once. That matters for the same reason
     * [reconnectIfNeeded] rebuilds its client: a relay token can rotate while the app is
     * backgrounded, and a socket built with the old one is refused at the upgrade.
     */
    private fun muxFactory(host: HostConfig): () -> RemoteStreamMux = {
        kotlinx.coroutines.runBlocking { clientFactory.muxFor(host) }
    }

    /**
     * Whether this failure means retrying is pointless against [host].
     *
     * The relay answers 403 for a missing, expired or revoked credential, and none of those come
     * back on their own — the client integration contract says so outright: "prompt to pair again,
     * do not retry with backoff". A changed certificate is the same kind of fact. The loop's default
     * is to retry forever, which against a relay that revoked this device is a request every few
     * seconds until the app is killed.
     */
    private fun isTerminalForRelay(host: HostConfig, failure: GenerationFailure): Boolean {
        if (!host.isRelay) return false
        val kind = when (failure) {
            is GenerationFailure.MuxFailed -> failure.kind
            is GenerationFailure.ReadyFailed -> TransportFailures.of(failure.error)
            is GenerationFailure.MuxTimedOut -> null
        }
        // UNAUTHENTICATED is terminal for a different reason. Behind a relay it is the harness
        // refusing the relay's own request, not this device's credential — but nothing the phone
        // retries will make the relay sign in; that takes a relay fixed on its own computer.
        return kind == TransportFailure.TRUST_FENCE ||
            kind == TransportFailure.CERTIFICATE_PIN ||
            kind == TransportFailure.UNAUTHENTICATED
    }

    /**
     * Stop the loop but keep the failure on screen.
     *
     * Not [disconnect]: that resets the whole state object, which would wipe the very explanation
     * the user needs in order to know that pairing again is the fix.
     */
    private fun stopRetrying() {
        loop?.stop()
        loop = null
        _state.value = _state.value.copy(
            phase = ConnectionPhase.DISCONNECTED,
            // Back to Idle, not left on whatever handshake step the last generation died at. The
            // connect screen derives "still connecting" from the stage, so a stage frozen mid-
            // handshake leaves the Connect button disabled with a spinner that will never finish —
            // which is precisely the failure this screen already learned once.
            stage = ConnectStage.Idle,
            attempts = 0,
        )
    }

    /** The person wants the connection kept in the background and one is open (or reopening). */
    @Volatile
    private var serviceWanted = false

    /** User's "Keep connected in background" preference (enabled by default for minimum-power live push & zero-reconnect resume). */
    @Volatile
    private var keepConnectedSetting = true

    /** True while at least one session is actively running or waiting for approval/question. */
    @Volatile
    private var hasActiveWork = false

    /** Optional hook invoked when app returns to foreground or default network recovers. */
    @Volatile
    private var onWakeCallback: (() -> Unit)? = null

    private data class NetworkFingerprint(
        val handle: Long,
        val iface: String? = null,
        val addrs: String = "",
        val transports: Int = 0,
    )

    private var idleSleepJob: Job? = null
    private var networkRecoveryJob: Job? = null
    @Volatile
    private var lastFingerprint: NetworkFingerprint? = null
    @Volatile
    private var lastValidated: Boolean = true
    @Volatile
    private var networkLost = false

    fun bindOnWakeCallback(callback: () -> Unit) {
        onWakeCallback = callback
    }

    /**
     * Called by [SessionStore] whenever active work (any running session or pending interaction)
     * changes. Keeps [ConnectionService] alive automatically while tasks run so real-time
     * completion/approval notifications arrive in background, and lets it sleep cleanly once idle
     * to save battery.
     */
    fun setHasActiveWork(active: Boolean) {
        if (hasActiveWork == active) return
        hasActiveWork = active
        scope.launch { reconcileBackgroundService() }
    }

    private val startedActivities = StartedActivities(
        context = context,
        onBecameVisible = {
            scope.launch {
                idleSleepJob?.cancel()
                idleSleepJob = null
                peerMeshManager.setBackgroundMode(false)
                reconcileBackgroundService()
                serviceStarter.onAppVisible()
                if (peerMeshManager.hasOfflinePeers()) {
                    runCatching { tailnetManager.notifyNetworkChanged() }
                    clientFactory.evictIdleConnections()
                }
                loop?.nudgeNow()
                peerMeshManager.nudgeOfflinePeers()
                onWakeCallback?.invoke()
            }
        },
        onBecameHidden = {
            scope.launch {
                peerMeshManager.setBackgroundMode(true)
                reconcileBackgroundService()
            }
        },
    )

    init {
        scope.launch {
            hostsStore.settings
                .map { it.keepConnectedInBackground }
                .distinctUntilChanged()
                .collect { enabled ->
                    keepConnectedSetting = enabled
                    reconcileBackgroundService()
                }
        }
        // Kick off Tailnet mesh auto-connect at process startup in parallel with tsnet warmup,
        // without waiting for ConnectScreen composition.
        scope.launch {
            val settings = runCatching { hostsStore.settingsOnce() }.getOrNull() ?: return@launch
            if (settings.autoConnectLast &&
                settings.connectMode != ConnectMode.LOOPBACK &&
                activeHost == null &&
                peerMeshManager.peers.value.any { it.enabled }
            ) {
                connect(peerMeshManager.meshHostConfig())
            }
        }
        registerNetworkMonitor()
    }

    private fun registerNetworkMonitor() {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val handle = network.networkHandle
                    val prev = lastFingerprint
                    val wasLost = networkLost
                    networkLost = false
                    if (prev == null) {
                        lastFingerprint = NetworkFingerprint(handle = handle)
                        return
                    }
                    if (prev.handle != handle || wasLost) {
                        lastFingerprint = prev.copy(handle = handle)
                        scheduleNetworkRecovery(if (wasLost) "network-restored" else "default-network-changed")
                    }
                }

                override fun onLost(network: Network) {
                    if (lastFingerprint == null || lastFingerprint?.handle == network.networkHandle) {
                        networkLost = true
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val handle = network.networkHandle
                    val iface = linkProperties.interfaceName?.trim()
                    val addrs = linkProperties.linkAddresses
                        .mapNotNull { it.address?.hostAddress?.substringBefore('%') }
                        .sorted()
                        .joinToString(",")
                    val prev = lastFingerprint
                    if (prev == null) {
                        lastFingerprint = NetworkFingerprint(handle = handle, iface = iface, addrs = addrs)
                        return
                    }
                    val changed = prev.handle != handle ||
                        (prev.iface != null && prev.iface != iface) ||
                        (prev.addrs.isNotEmpty() && prev.addrs != addrs)
                    lastFingerprint = prev.copy(handle = handle, iface = iface, addrs = addrs)
                    if (changed) {
                        networkLost = false
                        scheduleNetworkRecovery("link-properties-changed:$iface")
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val handle = network.networkHandle
                    val transports = transportMask(caps)
                    val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val prev = lastFingerprint
                    val prevValidated = lastValidated
                    lastValidated = validated
                    if (prev == null) {
                        lastFingerprint = NetworkFingerprint(handle = handle, transports = transports)
                        return
                    }
                    val transportChanged = prev.transports != 0 && prev.transports != transports
                    val recoveredValidation = !prevValidated && validated
                    val handleChanged = prev.handle != handle
                    lastFingerprint = prev.copy(handle = handle, transports = transports)
                    if (handleChanged || transportChanged || (recoveredValidation && (networkLost || peerMeshManager.hasOfflinePeers()))) {
                        networkLost = false
                        scheduleNetworkRecovery("capabilities-changed:t=$transports,v=$validated")
                    }
                }
            })
        }
    }

    private fun transportMask(caps: NetworkCapabilities): Int {
        var mask = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or 1
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or 2
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or 4
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or 8
        return mask
    }

    private fun scheduleNetworkRecovery(reason: String) {
        networkRecoveryJob?.cancel()
        networkRecoveryJob = scope.launch {
            delay(NETWORK_RECOVERY_DEBOUNCE_MS)
            if (activeHost == null) return@launch
            Log.i("ConnectionManager", "network recovery ($reason): rebinding tsnet and recycling peer sockets")
            // 1. Push updated Android interface snapshot + immediate DERP break / UDP rebind / ReSTUN into tsnet FIRST.
            runCatching { tailnetManager.notifyNetworkChanged() }
            // 2. Evict pooled OkHttp sockets so fresh dials never reuse half-open connections.
            clientFactory.evictIdleConnections()
            // 3. Immediately recycle all peer sockets and reset backoff.
            loop?.nudgeNow()
            peerMeshManager.onNetworkChanged(forceAll = true)
            if (startedActivities.visible) {
                onWakeCallback?.invoke()
            }
            // 4. Follow-up safety nudges in case DERP/STUN handshake on cellular/VPN took >1s.
            delay(NETWORK_RECOVERY_FOLLOWUP_MS)
            if (activeHost == null) return@launch
            if (peerMeshManager.hasOfflinePeers()) {
                Log.i("ConnectionManager", "network recovery follow-up #1: nudging offline peers")
                peerMeshManager.nudgeOfflinePeers()
            }
            delay(NETWORK_RECOVERY_SECOND_FOLLOWUP_MS)
            if (activeHost == null) return@launch
            if (peerMeshManager.allPeersOffline()) {
                Log.w("ConnectionManager", "network recovery follow-up #2: all peers still offline, re-rebinding tsnet")
                runCatching { tailnetManager.notifyNetworkChanged() }
                clientFactory.evictIdleConnections()
                peerMeshManager.nudgeOfflinePeers()
            } else if (peerMeshManager.hasOfflinePeers()) {
                peerMeshManager.nudgeOfflinePeers()
            }
        }
    }

    /**
     * How [ConnectionService] is asked for, by the same rules as the built-in harness's service
     * (#110): `startService` while the app is on screen, so no foreground clock runs against a busy
     * main thread; `startForegroundService` otherwise; a refusal (Android 12+ refuses most
     * background starts) is not a crash but a request made again when the app is next visible. The connection itself
     * never depended on the service, only its protection from being killed.
     *
     * `onConnected` runs on every reconnect, including ones in the background (a network change, the
     * periodic job), which is where the old `startForegroundService` call could throw.
     */
    internal val serviceStarter: com.labteto.dshmobile.runtime.RuntimeServiceStarter =
        com.labteto.dshmobile.runtime.RuntimeServiceStarter(object : com.labteto.dshmobile.runtime.RuntimeServiceStarter.Platform {
            override val appVisible: Boolean get() = startedActivities.visible

            override fun wanted(): Boolean = serviceWanted && activeHost != null

            override fun startService(): Boolean = launchService(foreground = false)

            override fun startForegroundService(): Boolean = launchService(foreground = true)
        })

    /** Whether the service still has a connection to cover; the service asks when the system restarts it. */
    internal fun serviceStillWanted(): Boolean = serviceWanted && activeHost != null

    private fun maybeStartService() {
        scope.launch { reconcileBackgroundService() }
    }

    /**
     * Battery-smart minimum background keep-alive:
     * - While visible and connected: pre-arms [ConnectionService] (zero WakeLock, silent low-priority
     *   notification) so brief app-switches never freeze sockets.
     * - While backgrounded: keeps alive if user explicitly opted in OR while any session is running /
     *   awaiting approval (so real-time notifications arrive). Once idle in background, stops the
     *   service cleanly after [BACKGROUND_IDLE_GRACE_MS] (2 minutes) for near-zero idle battery drain.
     */
    private fun reconcileBackgroundService() {
        if (activeHost == null) {
            idleSleepJob?.cancel()
            idleSleepJob = null
            if (serviceWanted) stopService()
            return
        }
        val visible = startedActivities.visible
        if (visible || keepConnectedSetting || hasActiveWork) {
            idleSleepJob?.cancel()
            idleSleepJob = null
            serviceWanted = true
            serviceStarter.ensureStarted()
            return
        }
        // Hidden, not pinned in settings, and no running/pending work: hold a brief grace window
        // for quick app-switches, then release the foreground service cleanly to save battery.
        if (idleSleepJob?.isActive != true && serviceWanted) {
            idleSleepJob = scope.launch {
                delay(BACKGROUND_IDLE_GRACE_MS)
                if (!startedActivities.visible && !keepConnectedSetting && !hasActiveWork) {
                    stopService()
                }
            }
        }
    }

    private fun launchService(foreground: Boolean): Boolean {
        val intent = Intent(context, ConnectionService::class.java)
        return serviceStartAccepted(onRefused = { android.util.Log.w("ConnectionService", "service start refused: ${it.javaClass.simpleName}") }) {
            if (foreground) ContextCompat.startForegroundService(context, intent) else context.startService(intent)
        }
    }

    private fun stopService() {
        serviceWanted = false
        context.stopService(Intent(context, ConnectionService::class.java))
    }

    private companion object {
        const val BACKGROUND_IDLE_GRACE_MS = 120_000L
        const val NETWORK_RECOVERY_DEBOUNCE_MS = 450L
        const val NETWORK_RECOVERY_FOLLOWUP_MS = 2_500L
        const val NETWORK_RECOVERY_SECOND_FOLLOWUP_MS = 3_500L
    }
}
