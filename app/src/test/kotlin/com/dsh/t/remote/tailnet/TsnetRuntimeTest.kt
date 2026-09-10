/*
 * DSH T-remote: serialized tsnet runtime tests.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.tailnet

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dsh.t.remote.network.TailnetSshRouteResult
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TsnetRuntimeTest {
    private val temporaryDirectories = mutableListOf<File>()

    @After
    fun cleanup() {
        temporaryDirectories.forEach { it.deleteRecursively() }
    }

    @Test
    fun loopbackSystemProxyBecomesRestrictedTsnetConfig() {
        assertEquals(
            "http://127.0.0.1:52198",
            JSONObject(loopbackProxyConfig("127.0.0.1", 52198)).getString("proxyUrl"),
        )
        assertEquals(
            "http://[::1]:52198",
            JSONObject(loopbackProxyConfig("::1", 52198)).getString("proxyUrl"),
        )
    }

    @Test
    fun nonLoopbackOrInvalidSystemProxyIsIgnored() {
        assertEquals("", loopbackProxyConfig("192.0.2.1", 52198))
        assertEquals("", loopbackProxyConfig("127.0.0.1", 0))
        assertEquals("", loopbackProxyConfig(null, 52198))
    }

    @Test
    fun staleLoopbackSystemProxyIsIgnored() {
        assertEquals("", reachableLoopbackProxyConfig("127.0.0.1", 52198) { _, _ -> false })
        assertEquals(
            "http://127.0.0.1:52198",
            JSONObject(reachableLoopbackProxyConfig("127.0.0.1", 52198) { _, _ -> true }).getString("proxyUrl"),
        )
    }

    @Test
    fun startRequiresExplicitConsent() = runTest {
        val bridgeFactory = FakeBridgeFactory()
        val runtime = runtime(bridgeFactory, granted = false)

        assertEquals(TsnetStartResult.ConsentRequired, runtime.start())
        assertEquals(0, bridgeFactory.createCount.get())

        assertEquals(TsnetOperationResult.Success, runtime.grantConsent())
        val started = runtime.start()
        assertTrue(started is TsnetStartResult.Started)
        assertEquals(1, bridgeFactory.createCount.get())
        runtime.close()
    }

    @Test
    fun routeUsesCurrentOnlinePeerAndDoesNotExposeCredentialInString() = runTest {
        val bridgeFactory = FakeBridgeFactory()
        val runtime = runtime(bridgeFactory, granted = true)
        assertTrue(runtime.start() is TsnetStartResult.Started)

        val result = runtime.resolve("peer-stable-1", 22)
        assertTrue(result is TailnetSshRouteResult.Success)
        val route = (result as TailnetSshRouteResult.Success).route
        assertEquals("100.64.0.8", route.targetAddress)
        assertEquals(22, route.targetPort)
        assertFalse(route.toString().contains("secret"))
        route.openProxyData().close()

        assertEquals(TsnetOperationResult.Success, runtime.logout())
        assertThrowsClosedRoute(route)
    }

    @Test
    fun routeResumesPersistedTailnetWithoutOpeningSetupScreen() = runTest {
        val bridgeFactory = FakeBridgeFactory()
        val runtime = runtime(bridgeFactory, granted = true)

        val result = runtime.resolve("peer-stable-1", 22)

        assertTrue(result is TailnetSshRouteResult.Success)
        assertEquals(1, bridgeFactory.createCount.get())
        assertEquals(1, bridgeFactory.bridge?.startCallCount?.get())
        assertEquals(1, bridgeFactory.bridge?.listPeersCallCount?.get())
        runtime.close()
    }

    @Test
    fun routeWaitsForPersistedTailnetToBecomeReady() = runTest {
        val bridgeFactory = FakeBridgeFactory(startupStatusReads = 3)
        val runtime = runtime(bridgeFactory, granted = true)

        val result = runtime.resolve("peer-stable-1", 22)

        assertTrue(result is TailnetSshRouteResult.Success)
        assertEquals(3, bridgeFactory.bridge?.transitionalStatusCount?.get())
        runtime.close()
    }

    @Test
    fun offlinePeerIsNotRouted() = runTest {
        val bridgeFactory = FakeBridgeFactory(offline = true)
        val runtime = runtime(bridgeFactory, granted = true)
        runtime.start()

        val result = runtime.resolve("peer-stable-1", 22)
        assertEquals(TailnetSshRouteResult.Failure.Code.PEER_OFFLINE, (result as TailnetSshRouteResult.Failure).code)
    }

    @Test
    fun logoutRemovesControlledStateAndClearsProxyAvailability() = runTest {
        val bridgeFactory = FakeBridgeFactory()
        val stateDirectory = Files.createTempDirectory("dsh-tsnet-runtime").toFile().also(temporaryDirectories::add)
        File(stateDirectory, "tailscale.state").writeText("encrypted-state")
        val keyFile = File(stateDirectory, "state-key.bin").apply { writeText("encrypted-key") }
        val protector = FakeStateKeyProtector(keyFile)
        val runtime = TsnetRuntime(
            stateDirectory = stateDirectory,
            keyProtector = protector,
            consentStore = FakeConsentStore(true),
            bridgeFactory = bridgeFactory,
        )
        runtime.start()
        runtime.resolve("peer-stable-1", 22)

        assertEquals(TsnetOperationResult.Success, runtime.logout())
        assertFalse(stateDirectory.exists())
        assertTrue(protector.deleted)
        assertEquals(TsnetBackendState.STOPPED, runtime.snapshot().status.state)
        assertFalse(runtime.snapshot().hasProxy)
    }

    private fun runtime(factory: FakeBridgeFactory, granted: Boolean): TsnetRuntime {
        val directory = Files.createTempDirectory("dsh-tsnet-runtime").toFile().also(temporaryDirectories::add)
        return TsnetRuntime(
            stateDirectory = directory,
            keyProtector = FakeStateKeyProtector(File(directory, "state-key.bin")),
            consentStore = FakeConsentStore(granted),
            bridgeFactory = factory,
        )
    }

    private fun assertThrowsClosedRoute(route: com.dsh.t.remote.network.TailnetSshRoute) {
        try {
            route.openProxyData()
            throw AssertionError("closed route unexpectedly created a proxy factory")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    private class FakeConsentStore(initial: Boolean) : TsnetConsentStore {
        override var isGranted: Boolean = initial
            private set

        override fun grant() {
            isGranted = true
        }

        override fun revoke() {
            isGranted = false
        }
    }

    private class FakeStateKeyProtector(private val keyFile: File) : TsnetStateKeyProtector {
        var deleted = false
        private val key = ByteArray(TSNET_STATE_KEY_BYTES) { (it + 3).toByte() }

        override fun getOrCreate(): ByteArray {
            keyFile.parentFile?.mkdirs()
            if (!keyFile.exists()) keyFile.writeText("ciphertext")
            return key.copyOf()
        }

        override fun delete() {
            deleted = true
            keyFile.delete()
        }
    }

    private class FakeBridgeFactory(
        private val offline: Boolean = false,
        private val startupStatusReads: Int = 0,
    ) : TsnetBridgeFactory {
        val createCount = AtomicInteger()
        var bridge: FakeBridge? = null
            private set

        override fun create(stateDir: String, stateKey: ByteArray): TsnetBridgeHandle {
            createCount.incrementAndGet()
            assertEquals(TSNET_STATE_KEY_BYTES, stateKey.size)
            return FakeBridge(offline, startupStatusReads).also { bridge = it }
        }
    }

    private class FakeBridge(
        private val offline: Boolean,
        startupStatusReads: Int,
    ) : TsnetBridgeHandle {
        val transitionalStatusCount = AtomicInteger()
        val startCallCount = AtomicInteger()
        val listPeersCallCount = AtomicInteger()
        private val remainingStartupStatusReads = AtomicInteger(startupStatusReads)

        override fun start(configJson: String): String {
            startCallCount.incrementAndGet()
            return statusJson()
        }

        override fun statusJson(): String = if (remainingStartupStatusReads.getAndUpdate { value -> (value - 1).coerceAtLeast(0) } > 0) {
            transitionalStatusCount.incrementAndGet()
            transitionalStatusJson()
        } else {
            runningStatusJson()
        }

        private fun transitionalStatusJson(): String = """
            {"state":"no_state","backendState":"NoState","version":"1.98.8","loggedIn":false,"tailscaleIps":[],"peerCount":0}
        """.trimIndent()

        private fun runningStatusJson(): String = """
            {"state":"running","backendState":"Running","version":"1.98.8","loggedIn":true,"tailscaleIps":["100.64.0.9"],"peerCount":1}
        """.trimIndent()

        override fun listPeersJson(): String {
            listPeersCallCount.incrementAndGet()
            return """
                [{"stableId":"peer-stable-1","hostname":"dell","dnsName":"dell.tailnet.ts.net.","os":"linux","tailscaleIps":["100.64.0.8","fd7a:115c:a1e0::8"],"online":${!offline},"active":${!offline}}]
            """.trimIndent()
        }

        override fun loopbackProxyJson(): String = """{"addr":"127.0.0.1:49001","username":"tsnet","proxyCred":"secret"}"""

        override fun logout(): String = "{" + "\"ok\":true}"

        override fun close(): String = "{" + "\"ok\":true}"
    }
}
