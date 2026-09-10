/*
 * DSH T-remote: host connection lifecycle coordinator.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.connection


import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

private const val MAX_LAUNCH_PROBE_DELAY_MILLIS = 4_000L

internal fun boundedLaunchProbeDelayMillis(baseDelayMillis: Long, attempt: Int): Long {
    require(baseDelayMillis >= 0L) { "baseDelayMillis must not be negative" }
    require(attempt >= 0) { "attempt must not be negative" }
    if (baseDelayMillis == 0L) return 0L
    val multiplier = 1L shl attempt.coerceAtMost(4)
    return (baseDelayMillis * multiplier).coerceAtMost(MAX_LAUNCH_PROBE_DELAY_MILLIS)
}

/** Stable phase values exposed to the UI and background service. */
enum class HostConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    RECONNECTING,
    ONLINE,
    INCOMPATIBLE,
    ERROR,
}

data class HostConnectionState(
    val hostId: HostId,
    val phase: HostConnectionPhase,
    val target: DshLoopbackTarget? = null,
    val localPort: Int? = null,
    val description: DshHostDescription? = null,
    val error: String? = null,
)

sealed interface HostConnectResult {
    data class Online(val state: HostConnectionState) : HostConnectResult
    data class Incompatible(val state: HostConnectionState) : HostConnectResult
    data class PortOccupied(val state: HostConnectionState) : HostConnectResult
    data class CliMissing(val state: HostConnectionState) : HostConnectResult
    data class Failed(val state: HostConnectionState) : HostConnectResult
}

/** Allows tests and platform implementations to control launch polling without sleeping. */
fun interface ProbeDelay {
    suspend fun delayMillis(millis: Long)
}

/**
 * Owns one tunnel/event lease per Host. It does not own the remote process: disconnecting only
 * closes the local SSH forward and event subscription.
 */
class HostConnectionCoordinator(
    private val forwardFactory: SshLocalForwardFactory,
    private val describeProbe: HostDescribeProbe,
    private val commandLauncher: FixedDshRemoteLauncher,
    private val compatibilityPolicy: DshCompatibilityPolicy = DshCompatibilityPolicy(),
    private val launchProbeAttempts: Int = DEFAULT_LAUNCH_PROBE_ATTEMPTS,
    private val launchProbeDelay: Long = DEFAULT_LAUNCH_PROBE_DELAY_MILLIS,
    private val probeDelay: ProbeDelay = ProbeDelay { millis -> delay(millis) },
) {
    private val states = ConcurrentHashMap<HostId, HostConnectionState>()
    private val leases = ConcurrentHashMap<HostId, SshLocalForwardLease>()
    private val events = ConcurrentHashMap<HostId, HostEventSubscription>()
    private val connectionsInFlight = ConcurrentHashMap<DshLoopbackTarget, CompletableDeferred<HostConnectResult>>()

    init {
        require(launchProbeAttempts >= 1) { "launchProbeAttempts must be positive" }
        require(launchProbeDelay >= 0) { "launchProbeDelay must not be negative" }
    }

    fun state(hostId: HostId): HostConnectionState = states[hostId]
        ?: HostConnectionState(hostId, HostConnectionPhase.DISCONNECTED)

    fun states(): Map<HostId, HostConnectionState> = states.toMap()

    suspend fun connect(config: HostConnectionConfig): HostConnectResult {
        val flight = CompletableDeferred<HostConnectResult>()
        val existing = connectionsInFlight.putIfAbsent(config.target, flight)
        if (existing != null) return existing.await()
        return try {
            connectOnce(config).also(flight::complete)
        } catch (error: Throwable) {
            flight.completeExceptionally(error)
            throw error
        } finally {
            connectionsInFlight.remove(config.target, flight)
        }
    }

    private suspend fun connectOnce(config: HostConnectionConfig): HostConnectResult {
        val target = config.target
        publish(HostConnectionState(config.hostId, HostConnectionPhase.CONNECTING, target = target))
        closeOwnedLeases(config.hostId)

        val lease = try {
            forwardFactory.open(LocalForwardRequest(target, config.preferredLocalPort))
        } catch (error: Throwable) {
            val state = fail(config.hostId, target, "SSH tunnel failed: ${safeMessage(error)}")
            return HostConnectResult.Failed(state)
        }
        if (lease.hostId != config.hostId || lease.remoteTarget != target || lease.localPort !in 1024..65535) {
            lease.close()
            val state = fail(config.hostId, target, "SSH tunnel target or local port was not valid")
            return HostConnectResult.Failed(state)
        }
        leases[config.hostId] = lease

        val initial = try {
            classify(target, lease.localPort)
        } catch (error: Throwable) {
            val state = fail(config.hostId, target, "host.describe probe failed: ${safeMessage(error)}")
            closeOwnedLeases(config.hostId)
            return HostConnectResult.Failed(state)
        }
        when (initial) {
            is DshProbeResult.Compatible -> return online(config.hostId, lease, initial.description)

            is DshProbeResult.Incompatible -> {
                val state = incompatible(
                    config.hostId,
                    target,
                    lease.localPort,
                    initial.reason,
                    initial.actualProtocolVersion,
                )
                closeOwnedLeases(config.hostId)
                return HostConnectResult.Incompatible(state)
            }

            is DshProbeResult.AuthenticationRequired -> return awaitAuthentication(
                hostId = config.hostId,
                target = target,
                lease = lease,
            )

            is DshProbeResult.NonDshService -> {
                val state = fail(
                    config.hostId,
                    target,
                    "127.0.0.1:${target.port} is occupied by a non-DSH service " +
                        "(HTTP ${initial.statusCode})",
                )
                closeOwnedLeases(config.hostId)
                return HostConnectResult.PortOccupied(state)
            }

            is DshProbeResult.Unavailable -> Unit
        }

        val launch = try {
            commandLauncher.launch(config.launchStrategy, target.port)
        } catch (error: Throwable) {
            val state = fail(config.hostId, target, "remote DSH launch failed: ${safeMessage(error)}")
            closeOwnedLeases(config.hostId)
            return HostConnectResult.Failed(state)
        }
        when (launch) {
            DshLaunchResult.Skipped -> {
                val state = fail(config.hostId, target, "DSH service is unavailable and automatic launch is disabled")
                closeOwnedLeases(config.hostId)
                return HostConnectResult.Failed(state)
            }

            is DshLaunchResult.CliMissing -> {
                val state = fail(config.hostId, target, "remote dsh CLI is missing: ${launch.detail}")
                closeOwnedLeases(config.hostId)
                return HostConnectResult.CliMissing(state)
            }

            is DshLaunchResult.AddressInUse -> return resolveAddressInUse(config.hostId, target, lease, launch.detail)

            is DshLaunchResult.Failed -> {
                val state = fail(
                    config.hostId,
                    target,
                    "remote DSH launch failed (${launch.exitCode}): ${launch.detail}",
                )
                closeOwnedLeases(config.hostId)
                return HostConnectResult.Failed(state)
            }

            is DshLaunchResult.Started -> Unit
        }

        var lastPostLaunchProbe: DshProbeResult = DshProbeResult.Unavailable(target, "not probed")
        val probeDeadlineNanos = launchProbeDeadlineNanos()
        for (attempt in 0 until launchProbeAttempts) {
            if (attempt > 0 && !delayBeforeProbe(attempt - 1, probeDeadlineNanos)) break
            val result = try {
                classify(target, lease.localPort)
            } catch (error: Throwable) {
                val state = fail(config.hostId, target, "host.describe probe failed: ${safeMessage(error)}")
                closeOwnedLeases(config.hostId)
                return HostConnectResult.Failed(state)
            }
            lastPostLaunchProbe = result
            when (result) {
                is DshProbeResult.Compatible -> return online(config.hostId, lease, result.description)

                is DshProbeResult.Incompatible -> {
                    val state = incompatible(
                        config.hostId,
                        target,
                        lease.localPort,
                        result.reason,
                        result.actualProtocolVersion,
                    )
                    closeOwnedLeases(config.hostId)
                    return HostConnectResult.Incompatible(state)
                }

                is DshProbeResult.NonDshService -> {
                    // The DSH TCP listener can accept HTTP before host.describe is ready. Keep
                    // polling after our own fixed launch; only a persistent final non-DSH result
                    // is classified as an occupied port.
                }

                is DshProbeResult.AuthenticationRequired -> Unit

                is DshProbeResult.Unavailable -> Unit
            }
        }
        if (lastPostLaunchProbe is DshProbeResult.NonDshService) {
            val state = fail(
                config.hostId,
                target,
                "127.0.0.1:${target.port} is occupied by a non-DSH service after launch",
            )
            closeOwnedLeases(config.hostId)
            return HostConnectResult.PortOccupied(state)
        }
        val state = fail(config.hostId, target, "DSH service did not become available after remote launch")
        closeOwnedLeases(config.hostId)
        return HostConnectResult.Failed(state)
    }

    /** Waits for the trusted bootstrap helper without launching over an auth-gated listener. */
    private suspend fun awaitAuthentication(
        hostId: HostId,
        target: DshLoopbackTarget,
        lease: SshLocalForwardLease,
    ): HostConnectResult {
        var result: DshProbeResult = DshProbeResult.AuthenticationRequired(target)
        val probeDeadlineNanos = launchProbeDeadlineNanos()
        for (attempt in 0 until (launchProbeAttempts - 1)) {
            if (!delayBeforeProbe(attempt, probeDeadlineNanos)) break
            result = try {
                classify(target, lease.localPort)
            } catch (error: Throwable) {
                val state = fail(
                    hostId,
                    target,
                    "host.describe probe failed: ${safeMessage(error)}",
                )
                closeOwnedLeases(hostId)
                return HostConnectResult.Failed(state)
            }
            when (result) {
                is DshProbeResult.Compatible -> return online(hostId, lease, result.description)

                is DshProbeResult.Incompatible -> {
                    val state = incompatible(
                        hostId,
                        target,
                        lease.localPort,
                        result.reason,
                        result.actualProtocolVersion,
                    )
                    closeOwnedLeases(hostId)
                    return HostConnectResult.Incompatible(state)
                }

                is DshProbeResult.NonDshService -> {
                    val state = fail(
                        hostId,
                        target,
                        "127.0.0.1:${target.port} is occupied by a non-DSH service " +
                            "(HTTP ${result.statusCode})",
                    )
                    closeOwnedLeases(hostId)
                    return HostConnectResult.PortOccupied(state)
                }

                is DshProbeResult.AuthenticationRequired,
                is DshProbeResult.Unavailable,
                -> Unit
            }
        }

        val state = fail(
            hostId,
            target,
            "DSH authentication material was not ready after bounded probing",
        )
        closeOwnedLeases(hostId)
        return HostConnectResult.Failed(state)
    }

    private suspend fun delayBeforeProbe(attempt: Int, deadlineNanos: Long): Boolean {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0L) return false
        val remainingMillis = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
        probeDelay.delayMillis(minOf(boundedLaunchProbeDelayMillis(launchProbeDelay, attempt), remainingMillis))
        return System.nanoTime() < deadlineNanos
    }

    private fun launchProbeDeadlineNanos(): Long {
        val budgetMillis = launchProbeAttempts.toLong() * launchProbeDelay.coerceAtLeast(1L)
        return System.nanoTime() + budgetMillis * 1_000_000L
    }

    private suspend fun resolveAddressInUse(
        hostId: HostId,
        target: DshLoopbackTarget,
        lease: SshLocalForwardLease,
        detail: String,
    ): HostConnectResult {
        val result = try {
            classify(target, lease.localPort)
        } catch (error: Throwable) {
            val state = fail(hostId, target, "DSH port conflict verification failed: ${safeMessage(error)}")
            closeOwnedLeases(hostId)
            return HostConnectResult.Failed(state)
        }
        return when (result) {
            is DshProbeResult.Compatible -> online(hostId, lease, result.description)

            is DshProbeResult.Incompatible -> {
                val state = incompatible(hostId, target, lease.localPort, result.reason, result.actualProtocolVersion)
                closeOwnedLeases(hostId)
                HostConnectResult.Incompatible(state)
            }

            is DshProbeResult.NonDshService -> {
                val state = fail(
                    hostId,
                    target,
                    "127.0.0.1:${target.port} is occupied by a non-DSH service (HTTP ${result.statusCode})",
                )
                closeOwnedLeases(hostId)
                HostConnectResult.PortOccupied(state)
            }

            is DshProbeResult.AuthenticationRequired -> awaitAuthentication(hostId, target, lease)

            is DshProbeResult.Unavailable -> {
                val state = fail(
                    hostId,
                    target,
                    "remote DSH could not start because 127.0.0.1:${target.port} is already in use; " +
                        "the listener could not be verified as DSH (${detail.take(160)})",
                )
                closeOwnedLeases(hostId)
                HostConnectResult.PortOccupied(state)
            }
        }
    }

    /** Registers an event stream only for the matching host's current connection. */
    fun attachEvents(hostId: HostId, subscription: HostEventSubscription): Boolean {
        if (leases[hostId] == null) {
            subscription.close()
            return false
        }
        events.put(hostId, subscription)?.close()
        return true
    }

    /** Closes tunnel and events; it never sends a stop command to the remote DSH process. */
    fun disconnect(hostId: HostId) {
        events.remove(hostId)?.close()
        leases.remove(hostId)?.close()
        publish(HostConnectionState(hostId, HostConnectionPhase.DISCONNECTED))
    }

    private suspend fun classify(target: DshLoopbackTarget, localPort: Int): DshProbeResult = DshProbeClassifier.classify(target, describeProbe.probe(target, localPort), compatibilityPolicy)

    private fun online(
        hostId: HostId,
        lease: SshLocalForwardLease,
        description: DshHostDescription,
    ): HostConnectResult.Online {
        val state = HostConnectionState(
            hostId = hostId,
            phase = HostConnectionPhase.ONLINE,
            target = lease.remoteTarget,
            localPort = lease.localPort,
            description = description,
        )
        publish(state)
        return HostConnectResult.Online(state)
    }

    private fun incompatible(
        hostId: HostId,
        target: DshLoopbackTarget,
        localPort: Int,
        reason: String,
        actualProtocolVersion: Int?,
    ): HostConnectionState = HostConnectionState(
        hostId = hostId,
        phase = HostConnectionPhase.INCOMPATIBLE,
        target = target,
        localPort = localPort,
        error = buildString {
            append(reason)
            if (actualProtocolVersion != null) append(" (remote protocol $actualProtocolVersion)")
        },
    ).also(::publish)

    private fun fail(hostId: HostId, target: DshLoopbackTarget, message: String): HostConnectionState = HostConnectionState(hostId, HostConnectionPhase.ERROR, target = target, error = message)
        .also(::publish)

    private fun publish(state: HostConnectionState) {
        states[state.hostId] = state
    }

    private fun closeOwnedLeases(hostId: HostId) {
        events.remove(hostId)?.close()
        leases.remove(hostId)?.close()
    }

    private fun safeMessage(error: Throwable): String = error.message?.replace(Regex("[\\r\\n]+"), " ")?.take(240)
        ?.ifBlank { error::class.simpleName ?: "unknown failure" }
        ?: error::class.simpleName
        ?: "unknown failure"

    companion object {
        private const val DEFAULT_LAUNCH_PROBE_ATTEMPTS = 6
        private const val DEFAULT_LAUNCH_PROBE_DELAY_MILLIS = 250L
    }
}
