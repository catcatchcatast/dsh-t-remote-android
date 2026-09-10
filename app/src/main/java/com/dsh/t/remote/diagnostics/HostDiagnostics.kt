/*
 * DSH T-remote: Host-scoped, side-effect-bounded diagnostics.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.diagnostics



import com.dsh.t.remote.connection.DshLoopbackTarget
import com.dsh.t.remote.connection.DshSshChannel
import com.dsh.t.remote.connection.DshSshChannelProvider
import com.dsh.t.remote.connection.LocalForwardRequest
import com.dsh.t.remote.connection.RemoteCommandResult
import com.dsh.t.remote.connection.SshBackedLocalForwardFactory
import com.dsh.t.remote.data.HostDiagnosticKind
import com.dsh.t.remote.data.HostDiagnosticStatus
import com.dsh.t.remote.dsh.DshMobileApiClient
import com.dsh.t.remote.dsh.LoopbackDshTransport
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.tailnet.TsnetBackendState
import com.dsh.t.remote.tailnet.TsnetRuntime
import com.trilead.ssh2.LocalPortForwarder
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DiagnosticSshLease
import org.connectbot.service.DiagnosticSshOpenResult
import org.connectbot.service.TerminalManager
import org.connectbot.service.openDiagnosticSsh
import org.connectbot.service.sanitizedNetworkSnapshot
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.TimeSource

data class HostDiagnosticResult(
    val kind: HostDiagnosticKind,
    val status: HostDiagnosticStatus,
    val code: String,
    val durationMs: Long,
    val checkedAt: Long = System.currentTimeMillis(),
)

@Singleton
class HostDiagnostics @Inject constructor(
    private val tsnetRuntime: TsnetRuntime,
    private val dispatchers: CoroutineDispatchers,
) {
    suspend fun run(kind: HostDiagnosticKind, host: Host, manager: TerminalManager): HostDiagnosticResult {
        val started = TimeSource.Monotonic.markNow()
        val outcome = when (kind) {
            HostDiagnosticKind.NETWORK -> network(manager)
            HostDiagnosticKind.TAILNET -> tailnet(host)
            HostDiagnosticKind.SSH -> ssh(host, manager)
            HostDiagnosticKind.DSH -> dsh(host, manager)
        }
        return outcome.copy(durationMs = started.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L))
    }

    private fun network(manager: TerminalManager): HostDiagnosticResult {
        val snapshot = manager.sanitizedNetworkSnapshot()
            ?: return result(HostDiagnosticKind.NETWORK, HostDiagnosticStatus.FAILED, "network_unavailable")
        return if (snapshot.validated) {
            result(HostDiagnosticKind.NETWORK, HostDiagnosticStatus.SUCCESS, "network_validated_${snapshot.networkType}")
        } else {
            result(HostDiagnosticKind.NETWORK, HostDiagnosticStatus.FAILED, "network_not_validated")
        }
    }

    private suspend fun tailnet(host: Host): HostDiagnosticResult {
        if (host.routeKind != Host.ROUTE_TAILNET) {
            return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.FAILED, "tailnet_not_configured")
        }
        val snapshot = tsnetRuntime.snapshot()
        if (!snapshot.consentGranted) {
            return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.ACTION_REQUIRED, "tailnet_consent_required")
        }
        if (!snapshot.status.loggedIn) {
            val code = when (snapshot.status.state) {
                TsnetBackendState.NEEDS_LOGIN -> "tailnet_login_required"
                TsnetBackendState.NEEDS_MACHINE_AUTH -> "tailnet_machine_auth_required"
                else -> "tailnet_offline"
            }
            return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.ACTION_REQUIRED, code)
        }
        val stableId = host.tailnetPeerStableId
            ?: return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.ACTION_REQUIRED, "tailnet_peer_missing")
        val peers = tsnetRuntime.listPeers().getOrElse {
            return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.FAILED, "tailnet_peer_read_failed")
        }
        val peer = peers.firstOrNull { it.stableId == stableId }
            ?: return result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.FAILED, "tailnet_peer_unavailable")
        return if (peer.online) {
            result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.SUCCESS, "tailnet_peer_online")
        } else {
            result(HostDiagnosticKind.TAILNET, HostDiagnosticStatus.FAILED, "tailnet_peer_offline")
        }
    }

    private suspend fun ssh(host: Host, manager: TerminalManager): HostDiagnosticResult = when (val opened = manager.openDiagnosticSsh(host.id)) {
        is DiagnosticSshOpenResult.Authenticated -> {
            opened.lease.close()
            result(HostDiagnosticKind.SSH, HostDiagnosticStatus.SUCCESS, "ssh_authenticated")
        }

        is DiagnosticSshOpenResult.ActionRequired ->
            result(HostDiagnosticKind.SSH, HostDiagnosticStatus.ACTION_REQUIRED, opened.code)

        is DiagnosticSshOpenResult.Failed ->
            result(HostDiagnosticKind.SSH, HostDiagnosticStatus.FAILED, opened.code)
    }

    private suspend fun dsh(host: Host, manager: TerminalManager): HostDiagnosticResult = when (val opened = manager.openDiagnosticSsh(host.id)) {
        is DiagnosticSshOpenResult.ActionRequired ->
            result(HostDiagnosticKind.DSH, HostDiagnosticStatus.ACTION_REQUIRED, opened.code)

        is DiagnosticSshOpenResult.Failed ->
            result(HostDiagnosticKind.DSH, HostDiagnosticStatus.FAILED, opened.code)

        is DiagnosticSshOpenResult.Authenticated -> probeDsh(host, opened.lease)
    }

    private suspend fun probeDsh(host: Host, sshLease: DiagnosticSshLease): HostDiagnosticResult {
        sshLease.use { lease ->
            val hostId = HostId(host.id.toString())
            val channel = object : DshSshChannel {
                override fun openLocalForward(localPort: Int, remotePort: Int): LocalPortForwarder = lease.openLocalForward(localPort, remotePort)

                override suspend fun readDshBootstrap(remotePort: Int): String? = error("diagnostics never read DSH bootstrap")

                override suspend fun executeDshWebBackground(remotePort: Int): RemoteCommandResult = error("diagnostics never launch DSH")

                override fun installDshSessionSyncPlugin(packageBytes: ByteArray): RemoteCommandResult = error("diagnostics never install plugins")
            }
            val provider = DshSshChannelProvider { requested -> channel.takeIf { requested == hostId } }
            val forward = runCatching {
                SshBackedLocalForwardFactory(provider).open(
                    LocalForwardRequest(DshLoopbackTarget(hostId, host.dshPort)),
                )
            }.getOrElse {
                return result(HostDiagnosticKind.DSH, HostDiagnosticStatus.FAILED, "dsh_forward_failed")
            }
            forward.use {
                val transport = LoopbackDshTransport(
                    localPort = forward.localPort,
                    ioDispatcher = dispatchers.io,
                    connectTimeoutMillis = 5_000,
                    readTimeoutMillis = 8_000,
                )
                return when (
                    val described = DshMobileApiClient(
                        hostId,
                        transport,
                        transport,
                        parsingDispatcher = dispatchers.default,
                    ).hostDescribe()
                ) {
                    is DshApiResult.Success -> {
                        val compatible = described.value.protocolVersion?.let { it == 2 } != false &&
                            described.value.platform?.let { it in SUPPORTED_PLATFORMS } != false
                        if (compatible) {
                            result(HostDiagnosticKind.DSH, HostDiagnosticStatus.SUCCESS, "dsh_compatible")
                        } else {
                            result(HostDiagnosticKind.DSH, HostDiagnosticStatus.FAILED, "dsh_incompatible")
                        }
                    }

                    is DshApiResult.Failure ->
                        result(HostDiagnosticKind.DSH, HostDiagnosticStatus.FAILED, "dsh_unavailable")
                }
            }
        }
    }

    private fun result(
        kind: HostDiagnosticKind,
        status: HostDiagnosticStatus,
        code: String,
    ) = HostDiagnosticResult(kind, status, code, durationMs = 0L)

    companion object {
        private val SUPPORTED_PLATFORMS = setOf("linux", "darwin", "win32")
    }
}
