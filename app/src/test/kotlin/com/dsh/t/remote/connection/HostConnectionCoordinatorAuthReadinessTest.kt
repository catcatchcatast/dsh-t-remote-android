/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.connection


import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostConnectionCoordinatorAuthReadinessTest {
    private val host = HostId("dell")
    private val target = DshLoopbackTarget(host, 3081)
    private val description = DshHostDescription(
        protocolVersion = 2,
        installationId = "installation",
        platform = "linux",
        capabilities = emptyList(),
        version = "0.1.0",
        cwd = "/home/user",
        provider = null,
        model = null,
        attachedSessions = 0,
        home = "/home/user",
        canOpenPath = true,
    )

    @Test
    fun authenticationRequiredIsReprobedUntilBootstrapMakesTheSameForwardReady() = runBlocking {
        val localPorts = mutableListOf<Int>()
        var probeCount = 0
        var launchCount = 0
        val lease = FakeLease(target, 49_220)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, localPort ->
                localPorts += localPort
                probeCount++
                when (probeCount) {
                    1, 2 -> HostDescribeResponse(statusCode = 401)
                    else -> HostDescribeResponse(statusCode = 200, description = description)
                }
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launchCount++
                    RemoteCommandResult(0)
                },
            ),
            launchProbeAttempts = 3,
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(host, dshPort = target.port))

        assertTrue(result is HostConnectResult.Online)
        assertEquals(listOf(49_220, 49_220, 49_220), localPorts)
        assertEquals(0, launchCount)
        assertFalse(lease.closed)
    }

    @Test
    fun authenticationRequiredFollowedByRealNonDshServiceIsHardBlocked() = runBlocking {
        var probeCount = 0
        var launchCount = 0
        val lease = FakeLease(target, 49_221)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ ->
                probeCount++
                if (probeCount == 1) {
                    HostDescribeResponse(statusCode = 401)
                } else {
                    HostDescribeResponse(statusCode = 200, bodyPreview = "other service")
                }
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launchCount++
                    RemoteCommandResult(0)
                },
            ),
            launchProbeAttempts = 2,
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(host, dshPort = target.port))

        assertTrue(result is HostConnectResult.PortOccupied)
        assertEquals(2, probeCount)
        assertEquals(0, launchCount)
        assertTrue(lease.closed)
    }

    @Test
    fun persistentAuthenticationGateFailsWithoutLaunchingOrRetainingTunnel() = runBlocking {
        var probes = 0
        var launches = 0
        val lease = FakeLease(target, 49_222)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ ->
                probes++
                HostDescribeResponse(statusCode = 401)
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launches++
                    RemoteCommandResult(0)
                },
            ),
            launchProbeAttempts = 3,
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(host, dshPort = target.port))

        assertTrue(result is HostConnectResult.Failed)
        assertEquals(3, probes)
        assertEquals(0, launches)
        assertTrue(lease.closed)
        assertTrue(coordinator.state(host).error.orEmpty().contains("authentication"))
    }

    private class FakeLease(
        override val remoteTarget: DshLoopbackTarget,
        override val localPort: Int,
    ) : SshLocalForwardLease {
        var closed = false
            private set

        override val hostId: HostId = remoteTarget.hostId

        override fun close() {
            closed = true
        }
    }
}
