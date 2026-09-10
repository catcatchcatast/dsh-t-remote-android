/*
 * DSH T-remote: side-effect-bounded SSH diagnostics.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.service

import com.trilead.ssh2.LocalPortForwarder
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.transport.SSH

data class SanitizedNetworkSnapshot(
    val validated: Boolean,
    val networkType: Int,
)

sealed interface DiagnosticSshOpenResult {
    data class Authenticated(val lease: DiagnosticSshLease) : DiagnosticSshOpenResult

    data class ActionRequired(val code: String) : DiagnosticSshOpenResult

    data class Failed(val code: String) : DiagnosticSshOpenResult
}

class DiagnosticSshLease internal constructor(
    private val bridge: TerminalBridge,
    private val ssh: SSH,
) : AutoCloseable {
    fun openLocalForward(localPort: Int, remotePort: Int): LocalPortForwarder = ssh.openDshLocalForward(localPort, remotePort)

    override fun close() {
        bridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
    }
}

/**
 * Authenticates without adding a terminal, opening a PTY, touching Host recency, or saving a new
 * host key. Any interactive prompt is surfaced as action-required and immediately cancelled.
 */
suspend fun TerminalManager.openDiagnosticSsh(
    hostId: Long,
    timeoutMillis: Long = 15_000L,
): DiagnosticSshOpenResult {
    val host = hostRepository.findHostById(hostId) ?: return DiagnosticSshOpenResult.Failed("host_missing")
    if (host.protocol != "ssh") return DiagnosticSshOpenResult.Failed("unsupported_protocol")
    val bridge = TerminalBridge(
        manager = this,
        host = host.copy(
            wantSession = false,
            stayConnected = false,
            quickDisconnect = true,
            postLogin = null,
        ),
        dispatchers = dispatchers,
        role = TerminalBridgeRole.DIAGNOSTIC,
    )
    bridge.startConnection()
    val result: DiagnosticSshOpenResult = withTimeoutOrNull<DiagnosticSshOpenResult>(timeoutMillis) {
        while (true) {
            if (bridge.promptManager.promptState.value != null) {
                return@withTimeoutOrNull DiagnosticSshOpenResult.ActionRequired("interactive_auth_required")
            }
            val ssh = bridge.transport as? SSH
            if (ssh?.isDshAuthenticated() == true) {
                return@withTimeoutOrNull DiagnosticSshOpenResult.Authenticated(DiagnosticSshLease(bridge, ssh))
            }
            if (bridge.isDisconnected) {
                return@withTimeoutOrNull DiagnosticSshOpenResult.Failed("ssh_disconnected")
            }
            delay(50L)
        }
        @Suppress("UNREACHABLE_CODE")
        DiagnosticSshOpenResult.Failed("ssh_timeout")
    } ?: DiagnosticSshOpenResult.Failed("ssh_timeout")
    if (result !is DiagnosticSshOpenResult.Authenticated) {
        bridge.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
    }
    return result
}

fun TerminalManager.sanitizedNetworkSnapshot(): SanitizedNetworkSnapshot? = connectivityMonitor.getCurrentNetworkInfo()?.let {
    SanitizedNetworkSnapshot(validated = it.isConnected, networkType = it.networkType)
}
