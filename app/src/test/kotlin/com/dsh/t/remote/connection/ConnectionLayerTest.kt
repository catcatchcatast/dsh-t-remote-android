package com.dsh.t.remote.connection


import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class ConnectionContractsTest {
    @Test
    fun launchProbeBackoffIsExponentialAndCapped() {
        assertEquals(250L, boundedLaunchProbeDelayMillis(250L, 0))
        assertEquals(500L, boundedLaunchProbeDelayMillis(250L, 1))
        assertEquals(1_000L, boundedLaunchProbeDelayMillis(250L, 2))
        assertEquals(4_000L, boundedLaunchProbeDelayMillis(250L, 4))
        assertEquals(4_000L, boundedLaunchProbeDelayMillis(250L, 20))
        assertEquals(0L, boundedLaunchProbeDelayMillis(0L, 3))
    }

    @Test
    fun reconnectBackoffIsResponsiveThenStopsHammeringOfflineHosts() {
        assertEquals(1_000L, HostReconnectBackoff.delayMillis(1))
        assertEquals(2_000L, HostReconnectBackoff.delayMillis(2))
        assertEquals(5_000L, HostReconnectBackoff.delayMillis(3))
        assertEquals(30_000L, HostReconnectBackoff.delayMillis(5))
        assertEquals(60_000L, HostReconnectBackoff.delayMillis(6))
        assertEquals(300_000L, HostReconnectBackoff.delayMillis(8))
        assertEquals(300_000L, HostReconnectBackoff.delayMillis(100))
        assertEquals(1_000L, HostReconnectBackoff.delayMillis(0))
        assertEquals(30_000L, HostReconnectBackoff.delayMillis(1, foreground = false))
        assertEquals(60_000L, HostReconnectBackoff.delayMillis(2, foreground = false))
        assertEquals(120_000L, HostReconnectBackoff.delayMillis(3, foreground = false))
        assertEquals(300_000L, HostReconnectBackoff.delayMillis(4, foreground = false))
        assertEquals(300_000L, HostReconnectBackoff.delayMillis(100, foreground = false))
    }

    @Test
    fun launchCommandIsFixedAndPortIsValidated() {
        val command = DshLaunchCommandBuilder.build(RemoteLaunchStrategy.DSH_HEADLESS, 3080)!!
        assertEquals(listOf("node", "-e"), command.argv.take(2))
        assertEquals(3080, command.dshPort)
        val bootstrap = command.decodedNodeBootstrap()
        assertTrue(bootstrap.contains("['web','--host','127.0.0.1','--port','3080','--no-open']"))
        assertTrue(bootstrap.contains("process.platform==='win32'"))
        assertTrue(bootstrap.contains("@deepseek-ai','dsh','lib','bin.js"))
        assertTrue(bootstrap.contains("schtasks.exe"))
        assertTrue(bootstrap.contains("DSH-T-remote-Web-v3-"))
        assertTrue(bootstrap.contains("DSH-T-remote-Web-v2-"))
        assertTrue(bootstrap.contains("const originalTask='DSH-T-remote-Web-'+port"))
        assertTrue(bootstrap.contains("if(!fs.existsSync(cmdPath))"))
        assertTrue(bootstrap.contains("{flag:'wx',mode:384}"))
        assertTrue(bootstrap.contains("if(error?.code!=='EEXIST')throw error"))
        assertTrue(bootstrap.contains("cd /d "))
        assertTrue(bootstrap.contains("wscript.exe"))
        assertTrue(bootstrap.contains("WScript.Shell"))
        assertTrue(bootstrap.contains(", 0, False"))
        assertFalse(bootstrap.contains("<Command>cmd.exe</Command>"))
        assertTrue(bootstrap.contains("<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>"))
        assertTrue(bootstrap.contains("<StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>"))
        assertTrue(bootstrap.contains("<ExecutionTimeLimit>PT0S</ExecutionTimeLimit>"))
        assertTrue(bootstrap.contains("<LogonType>InteractiveToken</LogonType>"))
        assertFalse(bootstrap.contains("Invoke-CimMethod"))
        assertFalse(bootstrap.contains("web-background"))
        assertTrue(bootstrap.contains("flock"))
        assertTrue(bootstrap.contains("systemctl"))
        assertTrue(bootstrap.contains("dsh-web.service"))
        assertTrue(bootstrap.contains("systemd-run"))
        assertTrue(bootstrap.contains("dsh-t-remote-web-"))
        assertFalse(bootstrap.contains("detached:true"))
        assertFalse(bootstrap.contains("cp.spawn('dsh'"))
        assertFalse(bootstrap.contains("nohup"))
        assertTrue(command.asPortableShellCommand().startsWith("node -e \"eval(Buffer.from('"))
        assertEquals(null, DshLaunchCommandBuilder.build(RemoteLaunchStrategy.NONE, 3080))
    }

    @Test
    fun invalidPortAndArbitraryTmuxNameAreRejected() {
        listOf(0, -1, 65536).forEach { port ->
            assertThrows<IllegalArgumentException> { DshLaunchCommandBuilder.build(RemoteLaunchStrategy.DSH_HEADLESS, port) }
        }
        assertThrows<IllegalArgumentException> { TerminalRestoreStrategy.Tmux("x; rm -rf /") }
        assertThrows<IllegalArgumentException> { TerminalRestoreStrategy.Tmux(" ") }
    }

    @Test
    fun terminalCommandsArePlatformAndStrategyBound() {
        assertEquals(
            listOf("cmd.exe"),
            TerminalCommandBuilder.build(RemotePlatform.WINDOWS, TerminalRestoreStrategy.PlainShell).argv,
        )
        val tmux = TerminalCommandBuilder.build(
            RemotePlatform.DARWIN,
            TerminalRestoreStrategy.Tmux("dsh-main"),
        )
        assertEquals(listOf("tmux", "new-session", "-A", "-s", "dsh-main", "--", "sh", "-l"), tmux.argv)
        assertThrows<IllegalArgumentException> {
            HostConnectionConfig(
                hostId = HostId("windows"),
                platform = RemotePlatform.WINDOWS,
                terminalRestore = TerminalRestoreStrategy.Tmux("bad"),
            )
        }
    }

    @Test
    fun callbackLeaseClosesExactlyOnceAndExposesLoopbackAuthority() {
        var closes = 0
        val lease = CallbackSshLocalForwardLease(
            hostId = HostId("dell"),
            remoteTarget = DshLoopbackTarget(HostId("dell"), 3080),
            localPort = 49203,
            closeCallback = { closes++ },
        )
        assertEquals("127.0.0.1:49203", lease.localAuthority)
        lease.close()
        lease.close()
        assertEquals(1, closes)
    }

    @Test
    fun hostScopedRegistryKeepsDuplicateSessionIdsSeparate() {
        val registry = HostScopedRegistry<String>()
        val one = HostScopedSessionRef(HostId("one"), "same")
        val two = HostScopedSessionRef(HostId("two"), "same")
        registry.put(one, "first")
        registry.put(two, "second")
        assertEquals("first", registry.get(one))
        assertEquals("second", registry.get(two))
        assertEquals(2, registry.snapshot().size)
        assertEquals(listOf("first"), registry.removeHost(HostId("one")))
        assertEquals("second", registry.get(two))
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            assertTrue("expected ${T::class.simpleName}, got ${error::class.simpleName}", error is T)
            return
        }
        throw AssertionError("expected ${T::class.simpleName}")
    }

    @Test
    fun sessionSyncInstallerIsPinnedToOneProfilePackageAndChecksum() {
        val command = DshSessionSyncInstallSpec.command()
        assertEquals(listOf("node", "-e"), command.argv.take(2))
        val bootstrap = command.decodedNodeBootstrap()
        assertTrue(bootstrap.contains("'${DshSessionSyncInstallSpec.FILE_NAME}'"))
        assertTrue(bootstrap.contains(DshSessionSyncInstallSpec.SHA256))
        assertTrue(bootstrap.contains("['plugin','--profile','web','add',file]"))
        assertTrue(bootstrap.contains("createHash('sha256')"))
        assertTrue(bootstrap.contains("plugin-artifacts','mobile"))
        assertTrue(bootstrap.contains("copyFileSync(uploaded,file)"))
        assertTrue(bootstrap.contains("rmSync(uploaded,{force:true})"))
        assertFalse(bootstrap.contains("process.argv"))
        assertFalse(bootstrap.contains("eval(process"))
    }

    private fun FixedRemoteCommand.decodedNodeBootstrap(): String {
        val encoded = argv.single { it.startsWith("eval(Buffer.from('") }
            .substringAfter("eval(Buffer.from('")
            .substringBefore("','base64')")
        return String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)
    }
}

class DshServiceProbeTest {
    private val target = DshLoopbackTarget(HostId("dell"), 3080)
    private val description = DshHostDescription(
        protocolVersion = 2,
        installationId = "installation",
        platform = "linux",
        capabilities = listOf("remote-surface-v2"),
        version = "0.1.0",
        cwd = "/home/user",
        provider = null,
        model = null,
        attachedSessions = 0,
        home = "/home/user",
        canOpenPath = true,
    )

    @Test
    fun validDescriptionIsCompatibleOnlyWhenPolicyMatches() {
        val compatible = DshProbeClassifier.classify(
            target,
            HostDescribeResponse(statusCode = 200, description = description),
            DshCompatibilityPolicy(protocolVersion = 2, requiredCapabilities = setOf("remote-surface-v2")),
        )
        assertTrue(compatible is DshProbeResult.Compatible)

        val incompatible = DshProbeClassifier.classify(
            target,
            HostDescribeResponse(statusCode = 200, description = description.copy(protocolVersion = 1)),
        )
        assertTrue(incompatible is DshProbeResult.Incompatible)
        assertEquals(1, (incompatible as DshProbeResult.Incompatible).actualProtocolVersion)
    }

    @Test
    fun officialRc8DescriptionWithoutExtensionFieldsIsCompatibleForNativeMode() {
        val official = description.copy(
            protocolVersion = null,
            installationId = null,
            platform = null,
            capabilities = emptyList(),
        )

        val result = DshProbeClassifier.classify(
            target,
            HostDescribeResponse(statusCode = 200, description = official),
        )

        assertTrue(result is DshProbeResult.Compatible)
    }

    @Test
    fun nonDshAndUnavailableAreDistinct() {
        val nonDsh = DshProbeClassifier.classify(
            target,
            HostDescribeResponse(statusCode = 200, bodyPreview = "nginx"),
        )
        assertTrue(nonDsh is DshProbeResult.NonDshService)
        assertEquals(200, (nonDsh as DshProbeResult.NonDshService).statusCode)

        val unavailable = DshProbeClassifier.classify(
            target,
            HostDescribeResponse(transportMessage = "connection refused"),
        )
        assertTrue(unavailable is DshProbeResult.Unavailable)
    }

    @Test
    fun launcherNeverReceivesRawCommandAndClassifiesCliMissing() = runBlocking {
        var seen: FixedRemoteCommand? = null
        val launcher = FixedDshRemoteLauncher(
            RemoteCommandExecutor {
                seen = it
                RemoteCommandResult(127, stderrPreview = "dsh: command not found")
            },
        )
        val result = launcher.launch(RemoteLaunchStrategy.DSH_HEADLESS, 3080)
        assertTrue(result is DshLaunchResult.CliMissing)
        assertEquals(listOf("node", "-e"), seen!!.argv.take(2))
    }
}

class HostConnectionCoordinatorTest {
    private val description = DshHostDescription(
        protocolVersion = 2,
        installationId = "installation",
        platform = "linux",
        capabilities = listOf("remote-surface-v2"),
        version = "0.1.0",
        cwd = "/home/user",
        provider = null,
        model = null,
        attachedSessions = 1,
        home = "/home/user",
        canOpenPath = true,
    )

    @Test
    fun unavailableServiceIsStartedAndBecomesOnline() = runBlocking {
        val target = DshLoopbackTarget(HostId("dell"), 3080)
        var probeCount = 0
        val lease = FakeLease(target, 49200)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ ->
                probeCount++
                if (probeCount == 1) {
                    HostDescribeResponse(transportMessage = "refused")
                } else {
                    HostDescribeResponse(200, description)
                }
            },
            commandLauncher = FixedDshRemoteLauncher(RemoteCommandExecutor { RemoteCommandResult(0) }),
            launchProbeAttempts = 2,
            probeDelay = ProbeDelay { },
        )
        val result = coordinator.connect(HostConnectionConfig(HostId("dell")))
        assertTrue(result is HostConnectResult.Online)
        assertEquals(HostConnectionPhase.ONLINE, coordinator.state(HostId("dell")).phase)
        assertEquals(2, probeCount)
        assertFalse(lease.closed)
    }

    @Test
    fun concurrentConnectsForSameHostAndPortShareOneFlight() = runBlocking {
        val host = HostId("dell")
        val target = DshLoopbackTarget(host, 3080)
        val launchEntered = CompletableDeferred<Unit>()
        val releaseLaunch = CompletableDeferred<Unit>()
        var forwardCount = 0
        var launchCount = 0
        var ready = false
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory {
                forwardCount++
                FakeLease(target, 49_200 + forwardCount)
            },
            describeProbe = HostDescribeProbe { _, _ ->
                if (ready) HostDescribeResponse(200, description) else HostDescribeResponse(transportMessage = "refused")
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launchCount++
                    launchEntered.complete(Unit)
                    releaseLaunch.await()
                    ready = true
                    RemoteCommandResult(0)
                },
            ),
            launchProbeAttempts = 1,
            probeDelay = ProbeDelay { },
        )

        val results = coroutineScope {
            val first = async { coordinator.connect(HostConnectionConfig(host)) }
            launchEntered.await()
            val second = async { coordinator.connect(HostConnectionConfig(host)) }
            releaseLaunch.complete(Unit)
            listOf(first.await(), second.await())
        }

        assertTrue(results.all { it is HostConnectResult.Online })
        assertEquals(1, forwardCount)
        assertEquals(1, launchCount)
    }

    @Test
    fun oneHostSingleFlightDoesNotBlockAnotherHost() = runBlocking {
        val blockedHost = HostId("blocked")
        val readyHost = HostId("ready")
        val launchEntered = CompletableDeferred<Unit>()
        val releaseLaunch = CompletableDeferred<Unit>()
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { request -> FakeLease(request.target, if (request.target.hostId == blockedHost) 49_210 else 49_211) },
            describeProbe = HostDescribeProbe { target, _ ->
                if (target.hostId == readyHost) HostDescribeResponse(200, description) else HostDescribeResponse(transportMessage = "refused")
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launchEntered.complete(Unit)
                    releaseLaunch.await()
                    RemoteCommandResult(0)
                },
            ),
            launchProbeAttempts = 1,
            probeDelay = ProbeDelay { },
        )

        coroutineScope {
            val blocked = async { coordinator.connect(HostConnectionConfig(blockedHost)) }
            launchEntered.await()
            val ready = withTimeout(1_000) { coordinator.connect(HostConnectionConfig(readyHost)) }
            assertTrue(ready is HostConnectResult.Online)
            releaseLaunch.complete(Unit)
            blocked.await()
            Unit
        }
    }

    @Test
    fun addressInUseIsReprobedAndHealthyDshIsReused() = runBlocking {
        val host = HostId("dell")
        val target = DshLoopbackTarget(host, 3080)
        var probes = 0
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { FakeLease(target, 49_212) },
            describeProbe = HostDescribeProbe { _, _ ->
                probes++
                if (probes == 1) HostDescribeResponse(transportMessage = "refused") else HostDescribeResponse(200, description)
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor { RemoteCommandResult(73, stderrPreview = "EADDRINUSE") },
            ),
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(host))

        assertTrue(result is HostConnectResult.Online)
        assertEquals(2, probes)
    }

    @Test
    fun addressInUseByNonDshServiceIsHardBlocked() = runBlocking {
        val host = HostId("dell")
        val target = DshLoopbackTarget(host, 3080)
        var probes = 0
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { FakeLease(target, 49_213) },
            describeProbe = HostDescribeProbe { _, _ ->
                probes++
                if (probes == 1) {
                    HostDescribeResponse(transportMessage = "refused")
                } else {
                    HostDescribeResponse(statusCode = 200, bodyPreview = "other service")
                }
            },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor { RemoteCommandResult(73, stderrPreview = "EADDRINUSE") },
            ),
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(host))

        assertTrue(result is HostConnectResult.PortOccupied)
        assertEquals(2, probes)
    }

    @Test
    fun transientHttpDuringDshBootIsPolledInsteadOfMisclassifiedAsOccupied() = runBlocking {
        val target = DshLoopbackTarget(HostId("dell"), 3080)
        var probeCount = 0
        val lease = FakeLease(target, 49204)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ ->
                probeCount++
                when (probeCount) {
                    1 -> HostDescribeResponse(transportMessage = "refused")
                    2 -> HostDescribeResponse(statusCode = 503, bodyPreview = "starting")
                    else -> HostDescribeResponse(200, description)
                }
            },
            commandLauncher = FixedDshRemoteLauncher(RemoteCommandExecutor { RemoteCommandResult(0) }),
            launchProbeAttempts = 3,
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(HostId("dell")))

        assertTrue(result is HostConnectResult.Online)
        assertEquals(3, probeCount)
        assertFalse(lease.closed)
    }

    @Test
    fun persistentNonDshResponseAfterLaunchIsStillReportedAsOccupied() = runBlocking {
        val target = DshLoopbackTarget(HostId("dell"), 3080)
        var probeCount = 0
        val lease = FakeLease(target, 49205)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ ->
                probeCount++
                if (probeCount == 1) {
                    HostDescribeResponse(transportMessage = "refused")
                } else {
                    HostDescribeResponse(statusCode = 503, bodyPreview = "other service")
                }
            },
            commandLauncher = FixedDshRemoteLauncher(RemoteCommandExecutor { RemoteCommandResult(0) }),
            launchProbeAttempts = 3,
            probeDelay = ProbeDelay { },
        )

        val result = coordinator.connect(HostConnectionConfig(HostId("dell")))

        assertTrue(result is HostConnectResult.PortOccupied)
        assertEquals(4, probeCount)
        assertTrue(lease.closed)
    }

    @Test
    fun nonDshPortIsNotTerminatedOrLaunched() = runBlocking {
        val target = DshLoopbackTarget(HostId("dell"), 3080)
        val lease = FakeLease(target, 49201)
        var launched = false
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ -> HostDescribeResponse(statusCode = 200, bodyPreview = "nginx") },
            commandLauncher = FixedDshRemoteLauncher(
                RemoteCommandExecutor {
                    launched = true
                    RemoteCommandResult(0)
                },
            ),
            probeDelay = ProbeDelay { },
        )
        val result = coordinator.connect(HostConnectionConfig(HostId("dell")))
        assertTrue(result is HostConnectResult.PortOccupied)
        assertFalse(launched)
        assertTrue(lease.closed)
        assertEquals(HostConnectionPhase.ERROR, coordinator.state(HostId("dell")).phase)
    }

    @Test
    fun disconnectClosesEventsAndTunnelButDoesNotIssueRemoteStop() = runBlocking {
        val host = HostId("dell")
        val target = DshLoopbackTarget(host, 3080)
        val lease = FakeLease(target, 49202)
        val eventClosed = AtomicInteger(0)
        val coordinator = HostConnectionCoordinator(
            forwardFactory = SshLocalForwardFactory { lease },
            describeProbe = HostDescribeProbe { _, _ -> HostDescribeResponse(200, description) },
            commandLauncher = FixedDshRemoteLauncher(RemoteCommandExecutor { error("must not launch") }),
            probeDelay = ProbeDelay { },
        )
        assertTrue(coordinator.connect(HostConnectionConfig(host)) is HostConnectResult.Online)
        assertTrue(coordinator.attachEvents(host, HostEventSubscription { eventClosed.incrementAndGet() }))
        coordinator.disconnect(host)
        assertTrue(lease.closed)
        assertEquals(1, eventClosed.get())
        assertEquals(HostConnectionPhase.DISCONNECTED, coordinator.state(host).phase)
    }

    @Test
    fun sameSessionIdOnTwoHostsRemainsRoutable() {
        val first = HostScopedSessionRef(HostId("one"), "session")
        val second = HostScopedSessionRef(HostId("two"), "session")
        val routes = HostScopedRegistry<Int>()
        routes.put(first, 1)
        routes.put(second, 2)
        assertEquals(1, routes.get(first))
        assertEquals(2, routes.get(second))
        assertNotEquals(routes.get(first), routes.get(second))
    }

    private class FakeLease(
        override val remoteTarget: DshLoopbackTarget,
        override val localPort: Int,
    ) : SshLocalForwardLease {
        override val hostId: HostId = remoteTarget.hostId
        var closed = false
            private set

        override fun close() {
            closed = true
        }
    }
}
