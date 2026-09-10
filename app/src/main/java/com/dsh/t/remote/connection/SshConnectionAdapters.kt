/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.connection


import com.dsh.t.remote.model.HostId
import com.trilead.ssh2.LocalPortForwarder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.transport.SSH
import java.io.IOException
import java.security.SecureRandom

/** HostId values backed by ConnectBot Room rows use their decimal primary key. */
fun HostId.asDatabaseHostId(): Long? = value.toLongOrNull()?.takeIf { it > 0L }

/** Minimal multi-channel SSH capability consumed by DSH transports. */
interface DshSshChannel {
    fun openLocalForward(localPort: Int, remotePort: Int): LocalPortForwarder

    /**
     * Reads only the server-owned bootstrap helper's bounded stdout.
     *
     * A null result means the helper is unavailable (the legacy compatibility path); stderr and
     * any command preview are deliberately not exposed to callers.
     */
    suspend fun readDshBootstrap(remotePort: Int): String?

    suspend fun executeDshWebBackground(remotePort: Int): RemoteCommandResult

    fun installDshSessionSyncPlugin(packageBytes: ByteArray): RemoteCommandResult
}

fun interface DshSshChannelProvider {
    fun channel(hostId: HostId): DshSshChannel?
}

/** Adapts the already authenticated ConnectBot SSH transport without exposing raw Connection. */
class TerminalManagerDshSshChannelProvider(
    private val sshForHost: (Long) -> SSH?,
) : DshSshChannelProvider {
    constructor(manager: TerminalManager) : this({ hostId ->
        manager.getConnectedBridges(hostId)
            .firstNotNullOfOrNull { bridge -> bridge.transport as? SSH }
    })

    constructor(bridge: TerminalBridge) : this({ hostId ->
        bridge
            .takeIf { it.host.id == hostId && !it.isDisconnected }
            ?.transport as? SSH
    })

    override fun channel(hostId: HostId): DshSshChannel? {
        val databaseHostId = hostId.asDatabaseHostId() ?: return null
        val ssh = sshForHost(databaseHostId)?.takeIf(SSH::isDshAuthenticated)
            ?: return null
        return object : DshSshChannel {
            override fun openLocalForward(localPort: Int, remotePort: Int): LocalPortForwarder = ssh.openDshLocalForward(localPort, remotePort)

            override suspend fun readDshBootstrap(remotePort: Int): String? = ssh.readDshBootstrap(remotePort)

            override suspend fun executeDshWebBackground(remotePort: Int): RemoteCommandResult = ssh.executeDshWebBackground(remotePort)

            override fun installDshSessionSyncPlugin(packageBytes: ByteArray): RemoteCommandResult = ssh.installDshSessionSyncPlugin(packageBytes)
        }
    }
}

/** Opens a loopback-only SSH forward, preferring a Host's persisted stable port when available. */
class SshBackedLocalForwardFactory(
    private val channels: DshSshChannelProvider,
    private val random: SecureRandom = SecureRandom(),
) : SshLocalForwardFactory {
    override suspend fun open(request: LocalForwardRequest): SshLocalForwardLease {
        val channel = channels.channel(request.target.hostId)
            ?: throw IOException("authenticated SSH connection is not available")
        var lastFailure: IOException? = null
        for (candidate in candidates(request.preferredLocalPort)) {
            val forward = try {
                channel.openLocalForward(candidate, request.target.port)
            } catch (error: IOException) {
                lastFailure = error
                continue
            }
            return CallbackSshLocalForwardLease(
                hostId = request.target.hostId,
                remoteTarget = request.target,
                localPort = candidate,
                closeCallback = forward::close,
            )
        }
        val detail = lastFailure?.message?.replace(Regex("[\\r\\n]+"), " ")?.take(160)
        throw IOException(
            "no loopback port was available for the DSH tunnel" +
                (detail?.let { ": $it" } ?: ""),
            lastFailure,
        )
    }

    private fun candidates(preferred: Int?): Sequence<Int> = sequence {
        if (preferred != null) yield(preferred)
        repeat(MAX_RANDOM_PORT_ATTEMPTS) {
            val candidate = random.nextInt(EPHEMERAL_PORT_END - EPHEMERAL_PORT_START + 1) + EPHEMERAL_PORT_START
            if (candidate != preferred) yield(candidate)
        }
    }

    companion object {
        private const val EPHEMERAL_PORT_START = 49_152
        private const val EPHEMERAL_PORT_END = 65_535
        private const val MAX_RANDOM_PORT_ATTEMPTS = 32
    }
}

/** Runs the allow-listed DSH launcher on a separate SSH channel. */
class SshFixedDshCommandExecutor(
    private val hostId: HostId,
    private val channels: DshSshChannelProvider,
    private val ioDispatcher: CoroutineDispatcher,
) : RemoteCommandExecutor {
    override suspend fun execute(command: FixedRemoteCommand): RemoteCommandResult {
        val expected = DshLaunchCommandBuilder.build(RemoteLaunchStrategy.DSH_HEADLESS, extractPort(command))
        require(command == expected) { "only the fixed DSH background command is permitted" }
        return withContext(ioDispatcher) {
            channels.channel(hostId)?.executeDshWebBackground(extractPort(command))
                ?: throw IOException("authenticated SSH connection is not available")
        }
    }

    private fun extractPort(command: FixedRemoteCommand): Int = command.dshPort?.takeIf { it in 1..65535 }
        ?: throw IllegalArgumentException("fixed DSH command has no valid port")
}

/** Reads and validates rc.1 startup material without using the launcher's diagnostic channel. */
class SshDshBootstrapReader(
    private val hostId: HostId,
    private val channels: DshSshChannelProvider,
    private val ioDispatcher: CoroutineDispatcher,
) : DshBootstrapReader {
    override suspend fun read(remotePort: Int): DshBootstrapMaterial? {
        require(remotePort in 1..65535) { "dshPort must be between 1 and 65535" }
        return withContext(ioDispatcher) {
            val channel = channels.channel(hostId)
                ?: throw IOException("authenticated SSH connection is not available")
            channel.readDshBootstrap(remotePort)?.let { stdout ->
                DshBootstrapMaterialParser.parse(stdout, remotePort)
            }
        }
    }
}
