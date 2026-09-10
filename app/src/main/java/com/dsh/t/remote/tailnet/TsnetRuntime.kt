/*
 * DSH T-remote: serialized Android tsnet lifecycle.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.tailnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import com.dsh.t.remote.network.AllowlistedTailnetAddressVerifier
import com.dsh.t.remote.network.TailnetIpLiteral
import com.dsh.t.remote.network.TailnetSshRoute
import com.dsh.t.remote.network.TailnetSshRouteProvider
import com.dsh.t.remote.network.TailnetSshRouteResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import android.net.Proxy as AndroidProxy

/** Explicit user consent for embedded tsnet and its official log upload. */
interface TsnetConsentStore {
    val isGranted: Boolean

    fun grant()

    fun revoke()
}

class SharedPreferencesTsnetConsentStore(
    context: Context,
    preferenceName: String = DEFAULT_PREFERENCE_NAME,
) : TsnetConsentStore {
    private val preferences = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    override val isGranted: Boolean
        get() = preferences.getBoolean(CONSENT_KEY, false)

    override fun grant() {
        check(preferences.edit().putBoolean(CONSENT_KEY, true).commit()) {
            "could not persist tsnet consent"
        }
    }

    override fun revoke() {
        check(preferences.edit().remove(CONSENT_KEY).commit()) {
            "could not revoke tsnet consent"
        }
    }

    companion object {
        private const val DEFAULT_PREFERENCE_NAME = "dsh_t_remote_tsnet"
        private const val CONSENT_KEY = "embedded_tsnet_consent_v1"
    }
}

sealed interface TsnetStartResult {
    data object ConsentRequired : TsnetStartResult

    data class Started(val status: TsnetStatus) : TsnetStartResult

    data class Failed(val code: String, val message: String) : TsnetStartResult
}

sealed interface TsnetOperationResult {
    data object Success : TsnetOperationResult

    data class Failed(val code: String, val message: String) : TsnetOperationResult
}

/** Public lifecycle snapshot; authUrl remains memory-only and is never logged. */
data class TsnetRuntimeSnapshot(
    val status: TsnetStatus,
    val peers: List<TsnetPeer>,
    val hasProxy: Boolean,
    val consentGranted: Boolean,
    val closed: Boolean,
)

/**
 * Owns one generated Go Bridge and serializes all calls with a [Mutex].
 *
 * The instance is deliberately independent from Room, UI and SSH. Callers
 * should run these suspend methods on an IO dispatcher because the gomobile
 * calls are synchronous. A route returned by [resolve] must be closed by the
 * SSH connection owner; [logout] also closes every route it has handed out.
 */
class TsnetRuntime(
    private val stateDirectory: File,
    private val keyProtector: TsnetStateKeyProtector,
    private val consentStore: TsnetConsentStore,
    private val bridgeFactory: TsnetBridgeFactory = DefaultTsnetBridgeFactory,
    private val startConfigProvider: () -> String = { "" },
) : TailnetSshRouteProvider {
    private val mutex = Mutex()
    private val routes = Collections.newSetFromMap(ConcurrentHashMap<TailnetSshRoute, Boolean>())

    private var bridge: TsnetBridgeHandle? = null
    private var statusValue = stoppedStatus()
    private var peersValue = emptyList<TsnetPeer>()
    private var proxy: TsnetProxyEndpoint? = null
    private var closedValue = false

    /** Convenience Android constructor using Context.noBackupFilesDir. */
    constructor(
        context: Context,
        consentStore: TsnetConsentStore = SharedPreferencesTsnetConsentStore(context),
        bridgeFactory: TsnetBridgeFactory = DefaultTsnetBridgeFactory,
    ) : this(
        stateDirectory = File(context.noBackupFilesDir, AndroidTsnetStateKeyProtector.DEFAULT_STATE_DIRECTORY),
        keyProtector = AndroidTsnetStateKeyProtector(context),
        consentStore = consentStore,
        bridgeFactory = bridgeFactory,
        startConfigProvider = { androidTsnetStartConfig(context) },
    )

    /** Records consent; it does not start networking or open a login page. */
    suspend fun grantConsent(): TsnetOperationResult = mutex.withLock {
        if (closedValue) return@withLock TsnetOperationResult.Failed("closed", "tsnet runtime is closed")
        try {
            consentStore.grant()
            TsnetOperationResult.Success
        } catch (_: RuntimeException) {
            TsnetOperationResult.Failed("consent_storage", "could not persist Tailscale consent")
        }
    }

    suspend fun revokeConsent(): TsnetOperationResult = mutex.withLock {
        if (closedValue) return@withLock TsnetOperationResult.Failed("closed", "tsnet runtime is closed")
        try {
            consentStore.revoke()
            TsnetOperationResult.Success
        } catch (_: RuntimeException) {
            TsnetOperationResult.Failed("consent_storage", "could not revoke Tailscale consent")
        }
    }

    /** Starts the embedded backend only after explicit consent has been stored. */
    suspend fun start(configJson: String = startConfigProvider()): TsnetStartResult = mutex.withLock {
        if (closedValue) return@withLock TsnetStartResult.Failed("closed", "tsnet runtime is closed")
        if (!consentStore.isGranted) return@withLock TsnetStartResult.ConsentRequired
        bridge?.let {
            return@withLock try {
                refreshLocked(it, configJson)
                TsnetStartResult.Started(statusValue)
            } catch (error: RuntimeException) {
                TsnetStartResult.Failed("status", "could not read Tailscale status")
            }
        }

        val key = try {
            keyProtector.getOrCreate()
        } catch (_: RuntimeException) {
            return@withLock TsnetStartResult.Failed("state_key", "could not open encrypted Tailscale state")
        }
        if (key.size != TSNET_STATE_KEY_BYTES) {
            key.fill(0)
            return@withLock TsnetStartResult.Failed("state_key", "encrypted Tailscale state key is invalid")
        }

        val created = try {
            val bridgeKey = key.copyOf()
            try {
                bridgeFactory.create(stateDirectory.path, bridgeKey)
            } finally {
                bridgeKey.fill(0)
            }
        } catch (error: TsnetBridgeException) {
            return@withLock TsnetStartResult.Failed(
                if (error is TsnetBridgeUnavailableException) "bridge_unavailable" else "bridge_create",
                error.message ?: "embedded Tailscale runtime could not be created",
            )
        } catch (_: RuntimeException) {
            return@withLock TsnetStartResult.Failed(
                "bridge_create",
                "embedded Tailscale runtime could not be created",
            )
        } finally {
            // The generated Bridge copies the bytes into Go memory. The
            // Java/Kotlin array must not remain live after construction.
            key.fill(0)
        }
        val response = try {
            created.start(configJson)
        } catch (_: RuntimeException) {
            runCatching { created.close() }
            return@withLock TsnetStartResult.Failed("start", "embedded Tailscale runtime could not start")
        }
        val operationError = try {
            TsnetJsonParser.parseError(response)
        } catch (_: RuntimeException) {
            runCatching { created.close() }
            return@withLock TsnetStartResult.Failed(
                "protocol",
                "embedded Tailscale runtime returned an invalid response",
            )
        }
        if (operationError != null) {
            runCatching { created.close() }
            return@withLock TsnetStartResult.Failed(operationError.code, "embedded Tailscale runtime could not start")
        }
        val parsed = try {
            TsnetJsonParser.parseStatus(response)
        } catch (_: RuntimeException) {
            runCatching { created.close() }
            return@withLock TsnetStartResult.Failed("protocol", "embedded Tailscale runtime returned an invalid status")
        }
        bridge = created
        statusValue = parsed
        peersValue = if (parsed.loggedIn) {
            runCatching { readPeers(created) }.getOrElse { emptyList() }
        } else {
            emptyList()
        }
        TsnetStartResult.Started(parsed)
    }

    /** Returns the latest sanitized status, or a non-sensitive operation error. */
    suspend fun status(): Result<TsnetStatus> = mutex.withLock {
        if (closedValue) return@withLock Result.failure(IllegalStateException("tsnet runtime is closed"))
        val current = bridge ?: return@withLock Result.success(statusValue)
        try {
            refreshLocked(current)
            Result.success(statusValue)
        } catch (_: RuntimeException) {
            Result.failure(IllegalStateException("could not read Tailscale status"))
        }
    }

    /** Returns a stable-sorted sanitized peer snapshot. */
    suspend fun listPeers(): Result<List<TsnetPeer>> = mutex.withLock {
        if (closedValue) return@withLock Result.failure(IllegalStateException("tsnet runtime is closed"))
        val current = bridge ?: return@withLock Result.success(peersValue)
        try {
            peersValue = readPeers(current)
            Result.success(peersValue)
        } catch (_: RuntimeException) {
            Result.failure(IllegalStateException("could not read Tailscale peers"))
        }
    }

    /** Returns a copy suitable for UI state; it contains no proxy credential. */
    suspend fun snapshot(): TsnetRuntimeSnapshot = mutex.withLock {
        TsnetRuntimeSnapshot(statusValue, peersValue, proxy != null, consentStore.isGranted, closedValue)
    }

    /**
     * Logs out, closes all routes and removes both encrypted node state and
     * the wrapped 32-byte state key. Cleanup is attempted even if Go reports a
     * failure; the returned error is intentionally generic.
     */
    suspend fun logout(): TsnetOperationResult = mutex.withLock {
        if (closedValue) return@withLock TsnetOperationResult.Failed("closed", "tsnet runtime is closed")
        var failed = false
        bridge?.let { current ->
            try {
                parseOperation(current.logout())
            } catch (_: RuntimeException) {
                failed = true
            }
            try {
                current.close()
            } catch (_: RuntimeException) {
                failed = true
            }
        }
        bridge = null
        routes.toList().forEach { it.close() }
        routes.clear()
        proxy?.clear()
        proxy = null
        peersValue = emptyList()
        statusValue = stoppedStatus()
        try {
            keyProtector.delete()
            deleteControlledStateDirectory()
        } catch (_: RuntimeException) {
            failed = true
        }
        if (failed) {
            TsnetOperationResult.Failed("logout", "Tailscale logout cleanup did not complete")
        } else {
            TsnetOperationResult.Success
        }
    }

    /** Closes the Go Bridge and all route credentials but keeps encrypted state for resume. */
    suspend fun close(): TsnetOperationResult = mutex.withLock {
        if (closedValue) return@withLock TsnetOperationResult.Success
        var failed = false
        bridge?.let {
            try {
                it.close()
            } catch (_: RuntimeException) {
                failed = true
            }
        }
        bridge = null
        routes.toList().forEach { it.close() }
        routes.clear()
        proxy?.clear()
        proxy = null
        closedValue = true
        if (failed) TsnetOperationResult.Failed("close", "Tailscale runtime did not close cleanly") else TsnetOperationResult.Success
    }

    /** Resolves a current online peer into a verified SOCKS route. */
    override suspend fun resolve(peerStableId: String, targetPort: Int): TailnetSshRouteResult {
        var resumedWithFreshPeer = false
        val shouldResume = mutex.withLock {
            !closedValue && bridge == null && consentStore.isGranted
        }
        if (shouldResume) {
            when (val resumed = start()) {
                is TsnetStartResult.Started -> {
                    resumedWithFreshPeer = resumed.status.loggedIn && mutex.withLock {
                        peersValue.any { it.stableId == peerStableId }
                    }
                }

                TsnetStartResult.ConsentRequired -> Unit

                is TsnetStartResult.Failed -> {
                    return TailnetSshRouteResult.Failure(
                        TailnetSshRouteResult.Failure.Code.PROXY_UNAVAILABLE,
                        resumed.message,
                    )
                }
            }
        }

        val shouldAwaitReady = mutex.withLock {
            !resumedWithFreshPeer && !closedValue && bridge != null
        }
        if (shouldAwaitReady) {
            awaitRouteReady()?.let { return it }
        }

        return mutex.withLock {
            if (closedValue) {
                return@withLock TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.CLOSED,
                    "tsnet runtime is closed",
                )
            }
            if (peerStableId.isBlank() || targetPort !in 1..65535) {
                return@withLock TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.INVALID_REQUEST,
                    "Tailnet route request is invalid",
                )
            }
            val current = bridge ?: return@withLock TailnetSshRouteResult.Failure(
                TailnetSshRouteResult.Failure.Code.NOT_STARTED,
                "Tailscale is not started",
            )
            try {
                if (!statusValue.loggedIn) {
                    return@withLock TailnetSshRouteResult.Failure(
                        TailnetSshRouteResult.Failure.Code.NOT_LOGGED_IN,
                        "Tailscale is not logged in",
                    )
                }
                val peer = peersValue.firstOrNull { it.stableId == peerStableId }
                    ?: return@withLock TailnetSshRouteResult.Failure(
                        TailnetSshRouteResult.Failure.Code.PEER_NOT_FOUND,
                        "Tailnet peer was not found",
                    )
                if (!peer.online) {
                    return@withLock TailnetSshRouteResult.Failure(
                        TailnetSshRouteResult.Failure.Code.PEER_OFFLINE,
                        "Tailnet peer is offline",
                    )
                }
                val tailnetAddresses = peer.tailscaleIps.filter(::isTailnetAddress)
                val targetAddress = chooseTailnetAddress(tailnetAddresses)
                    ?: return@withLock TailnetSshRouteResult.Failure(
                        TailnetSshRouteResult.Failure.Code.NO_TAILNET_ADDRESS,
                        "Tailnet peer has no usable address",
                    )
                val proxyEndpoint = ensureProxyLocked(current)
                val verifier = AllowlistedTailnetAddressVerifier.fromLiterals(tailnetAddresses)
                val route = TailnetSshRoute(
                    peerStableId = peer.stableId,
                    targetAddress = targetAddress,
                    targetPort = targetPort,
                    socksHost = proxyEndpoint.host,
                    socksPort = proxyEndpoint.port,
                    username = proxyEndpoint.username,
                    password = proxyEndpoint.password,
                    addressVerifier = verifier,
                )
                routes += route
                TailnetSshRouteResult.Success(route)
            } catch (error: TsnetJsonException) {
                TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.PROXY_UNAVAILABLE,
                    "Tailscale returned an invalid route response",
                )
            } catch (_: RuntimeException) {
                TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.PROXY_UNAVAILABLE,
                    "Tailscale SOCKS proxy is unavailable",
                )
            }
        }
    }

    private suspend fun awaitRouteReady(): TailnetSshRouteResult.Failure? {
        repeat(ROUTE_READY_POLL_ATTEMPTS) { attempt ->
            val current = status().getOrElse {
                return TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.PROXY_UNAVAILABLE,
                    "could not read Tailscale status",
                )
            }
            if (current.loggedIn) return null
            if (
                current.state == TsnetBackendState.NEEDS_LOGIN ||
                current.state == TsnetBackendState.NEEDS_MACHINE_AUTH ||
                current.state == TsnetBackendState.RUNNING
            ) {
                return TailnetSshRouteResult.Failure(
                    TailnetSshRouteResult.Failure.Code.NOT_LOGGED_IN,
                    "Tailscale is not logged in",
                )
            }
            if (attempt + 1 < ROUTE_READY_POLL_ATTEMPTS) delay(ROUTE_READY_POLL_DELAY_MILLIS)
        }
        return TailnetSshRouteResult.Failure(
            TailnetSshRouteResult.Failure.Code.NOT_LOGGED_IN,
            "Tailscale did not become ready",
        )
    }

    private fun refreshLocked(current: TsnetBridgeHandle, configJson: String = startConfigProvider()) {
        // Bridge.start is idempotent. Reusing it here refreshes the Android
        // interface snapshot before Tailscale polls after a network change.
        statusValue = TsnetJsonParser.parseStatus(current.start(configJson))
        if (statusValue.loggedIn) peersValue = readPeers(current)
    }

    private fun readPeers(current: TsnetBridgeHandle): List<TsnetPeer> = TsnetJsonParser.parsePeers(current.listPeersJson()).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.hostname ?: it.stableId })

    private fun ensureProxyLocked(current: TsnetBridgeHandle): TsnetProxyEndpoint {
        proxy?.let { return it }
        val parsed = TsnetJsonParser.parseProxy(current.loopbackProxyJson())
        proxy = parsed
        return parsed
    }

    private fun parseOperation(raw: String) {
        TsnetJsonParser.parseError(raw)?.let { throw TsnetJsonException(it.code) }
        val json = JSONObject(raw)
        if (!json.optBoolean("ok", false)) throw TsnetJsonException("operation")
    }

    private fun deleteControlledStateDirectory() {
        if (!stateDirectory.exists()) return
        stateDirectory.listFiles()?.forEach { child ->
            if (child.isDirectory) child.deleteRecursively() else child.delete()
        }
        if (stateDirectory.isDirectory && stateDirectory.listFiles().isNullOrEmpty()) stateDirectory.delete()
    }

    private fun chooseTailnetAddress(addresses: List<String>): String? {
        val parsed = addresses.mapNotNull { value ->
            runCatching { TailnetIpLiteral.parse(value) }.getOrNull()
        }
        return parsed.filterIsInstance<java.net.Inet4Address>().firstOrNull()?.hostAddress
            ?: parsed.filterIsInstance<java.net.Inet6Address>().firstOrNull()?.hostAddress
    }

    private fun isTailnetAddress(value: String): Boolean {
        val address = runCatching { TailnetIpLiteral.parse(value) }.getOrNull() ?: return false
        val bytes = address.address
        return when (address) {
            is java.net.Inet4Address -> {
                val first = bytes[0].toInt() and 0xff
                val second = bytes[1].toInt() and 0xff
                first == 100 && second in 64..127
            }

            is java.net.Inet6Address -> {
                val prefix = byteArrayOf(
                    0xfd.toByte(),
                    0x7a.toByte(),
                    0x11.toByte(),
                    0x5c.toByte(),
                    0xa1.toByte(),
                    0xe0.toByte(),
                )
                bytes.size >= prefix.size && bytes.copyOf(prefix.size).contentEquals(prefix)
            }

            else -> false
        }
    }

    companion object {
        private fun stoppedStatus() = TsnetStatus(
            state = TsnetBackendState.STOPPED,
            backendState = "Stopped",
            version = null,
            loggedIn = false,
            tailscaleIps = emptyList(),
            authUrl = null,
            healthCount = 0,
            peerCount = 0,
        )
    }
}

@Suppress("DEPRECATION")
internal fun androidTsnetStartConfig(context: Context): String {
    val root = reachableLoopbackProxyConfig(
        AndroidProxy.getDefaultHost(),
        AndroidProxy.getDefaultPort(),
        ::canReachLoopbackProxy,
    ).takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()

    val interfaces = androidNetworkInterfaces()
    root.put(
        "networkInterfaces",
        JSONArray().apply {
            interfaces.forEach { snapshot ->
                put(
                    JSONObject().apply {
                        put("name", snapshot.name)
                        put("index", snapshot.index)
                        put("mtu", snapshot.mtu)
                        put("up", snapshot.up)
                        put("loopback", snapshot.loopback)
                        put("pointToPoint", snapshot.pointToPoint)
                        put("supportsMulticast", snapshot.supportsMulticast)
                        put("addresses", JSONArray(snapshot.addresses))
                    },
                )
            }
        },
    )
    activeInterfaceName(context)?.let { root.put("defaultInterface", it) }
    return root.toString()
}

internal data class AndroidNetworkInterfaceSnapshot(
    val name: String,
    val index: Int,
    val mtu: Int,
    val up: Boolean,
    val loopback: Boolean,
    val pointToPoint: Boolean,
    val supportsMulticast: Boolean,
    val addresses: List<String>,
)

internal fun androidNetworkInterfaces(): List<AndroidNetworkInterfaceSnapshot> = runCatching {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .mapNotNull(::networkInterfaceSnapshot)
        .sortedBy(AndroidNetworkInterfaceSnapshot::index)
}.getOrDefault(emptyList())

private fun networkInterfaceSnapshot(networkInterface: NetworkInterface): AndroidNetworkInterfaceSnapshot? = runCatching {
    val name = networkInterface.name?.trim().orEmpty()
    if (name.isBlank() || networkInterface.index <= 0) return@runCatching null
    val addresses = networkInterface.interfaceAddresses.mapNotNull { address ->
        val raw = address.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
        val prefixLength = address.networkPrefixLength.toInt()
        if (prefixLength < 0) return@mapNotNull null
        "$raw/$prefixLength"
    }
    AndroidNetworkInterfaceSnapshot(
        name = name,
        index = networkInterface.index,
        mtu = networkInterface.mtu.coerceAtLeast(0),
        up = networkInterface.isUp,
        loopback = networkInterface.isLoopback,
        pointToPoint = networkInterface.isPointToPoint,
        supportsMulticast = networkInterface.supportsMulticast(),
        addresses = addresses,
    )
}.getOrNull()

private fun activeInterfaceName(context: Context): String? = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
    val active = manager.activeNetwork ?: return@runCatching null
    val properties: LinkProperties = manager.getLinkProperties(active) ?: return@runCatching null
    properties.interfaceName?.trim()?.takeIf(String::isNotBlank)
}.getOrNull()

internal fun reachableLoopbackProxyConfig(
    host: String?,
    port: Int,
    reachability: (String, Int) -> Boolean,
): String {
    val config = loopbackProxyConfig(host, port)
    if (config.isBlank()) return ""
    val normalizedHost = host?.trim()?.lowercase() ?: return ""
    return if (runCatching { reachability(normalizedHost, port) }.getOrDefault(false)) config else ""
}

private fun canReachLoopbackProxy(host: String, port: Int): Boolean = Socket().use { socket ->
    socket.connect(InetSocketAddress(host, port), LOOPBACK_PROXY_PROBE_TIMEOUT_MILLIS)
    socket.isConnected
}

internal fun loopbackProxyConfig(host: String?, port: Int): String {
    val normalizedHost = host?.trim()?.lowercase() ?: return ""
    if (normalizedHost !in setOf("127.0.0.1", "::1", "localhost") || port !in 1..65535) return ""
    val authorityHost = if (normalizedHost == "::1") "[::1]" else normalizedHost
    return JSONObject().put("proxyUrl", "http://$authorityHost:$port").toString()
}

private const val LOOPBACK_PROXY_PROBE_TIMEOUT_MILLIS = 250
private const val ROUTE_READY_POLL_ATTEMPTS = 200
private const val ROUTE_READY_POLL_DELAY_MILLIS = 100L
