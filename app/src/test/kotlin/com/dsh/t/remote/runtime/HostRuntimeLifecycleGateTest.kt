/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.runtime

import com.dsh.t.remote.model.HostId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HostRuntimeLifecycleGateTest {
    @Test
    fun disconnectAfterCommitRemovesRuntimeBeforeOldStreamCanStart() {
        val host = HostId("laptop")
        val generations = ConcurrentHashMap<HostId, Long>()
        val published = mutableListOf<String>()
        val gate = gate(generations, published)
        val begin = gate.begin(host)
        val runtime = FakeRuntime()

        assertTrue(gate.commit(host, begin.generation, runtime).accepted)
        val disconnection = gate.disconnect(host)
        if (gate.isCurrent(host, begin.generation, runtime)) runtime.start()
        disconnection.previous?.close()

        assertSame(runtime, disconnection.previous)
        assertFalse(gate.isCurrent(host, begin.generation, runtime))
        assertEquals(0, runtime.startCount)
        assertEquals(1, runtime.closeCount)
        assertEquals(listOf("connecting:1", "online:1", "disconnected:2"), published)
    }

    @Test
    fun staleCoordinatorIsRejectedAfterDisconnectAndCanBeClosedOutsideLock() {
        val host = HostId("laptop")
        val generations = ConcurrentHashMap<HostId, Long>()
        val gate = gate(generations, mutableListOf())
        val begin = gate.begin(host)
        val coordinator = FakeRuntime()
        gate.disconnect(host)

        val result = gate.commit(host, begin.generation, coordinator)
        if (!result.accepted) coordinator.close()

        assertFalse(result.accepted)
        assertEquals(1, coordinator.closeCount)
        assertNull(gate.disconnect(host).previous)
    }

    @Test
    fun duplicateConnectReturnsPreviousRuntimeForReleaseBeforeNewCommit() {
        val host = HostId("laptop")
        val generations = ConcurrentHashMap<HostId, Long>()
        val gate = gate(generations, mutableListOf())
        val first = gate.begin(host)
        val oldRuntime = FakeRuntime()
        assertTrue(gate.commit(host, first.generation, oldRuntime).accepted)

        val second = gate.begin(host)
        oldRuntime.close()
        val newRuntime = FakeRuntime()
        assertTrue(gate.commit(host, second.generation, newRuntime).accepted)

        assertSame(oldRuntime, second.previous)
        assertEquals(1, oldRuntime.closeCount)
        assertSame(newRuntime, gate.disconnect(host).previous)
    }

    @Test
    fun disconnectCannotInterleaveInsideOnlineCommit() {
        val host = HostId("laptop")
        val generations = ConcurrentHashMap<HostId, Long>()
        val onlineEntered = CountDownLatch(1)
        val releaseOnline = CountDownLatch(1)
        val published = mutableListOf<String>()
        val gate = HostRuntimeLifecycleGate<FakeRuntime>(
            nextGeneration = { id -> generations.merge(id, 1L, Long::plus) ?: 1L },
            currentGeneration = { generations[it] },
            onConnecting = { id, generation -> published += "connecting:$generation" },
            onOnline = { _, generation, _ ->
                published += "online:$generation"
                onlineEntered.countDown()
                assertTrue(releaseOnline.await(2, TimeUnit.SECONDS))
            },
            onDisconnected = { _, generation -> published += "disconnected:$generation" },
        )
        val begin = gate.begin(host)
        val runtime = FakeRuntime()
        var disconnect: HostRuntimeLifecycleGate.Disconnection<FakeRuntime>? = null
        val disconnectThread = Thread {
            disconnect = gate.disconnect(host)
        }
        val commitThread = Thread { gate.commit(host, begin.generation, runtime) }
        commitThread.start()
        assertTrue(onlineEntered.await(2, TimeUnit.SECONDS))
        disconnectThread.start()
        Thread.sleep(100)
        assertFalse(disconnectThread.state == Thread.State.TERMINATED)
        releaseOnline.countDown()
        commitThread.join(2_000)
        disconnectThread.join(2_000)

        assertNotNull(disconnect)
        assertEquals(listOf("connecting:1", "online:1", "disconnected:2"), published)
    }

    private fun gate(
        generations: ConcurrentHashMap<HostId, Long>,
        published: MutableList<String>,
    ): HostRuntimeLifecycleGate<FakeRuntime> = HostRuntimeLifecycleGate(
        nextGeneration = { id -> generations.merge(id, 1L, Long::plus) ?: 1L },
        currentGeneration = { generations[it] },
        onConnecting = { _, generation -> published += "connecting:$generation" },
        onOnline = { _, generation, _ -> published += "online:$generation" },
        onDisconnected = { _, generation -> published += "disconnected:$generation" },
    )

    private class FakeRuntime {
        var closeCount = 0
        var startCount = 0

        fun start() {
            startCount++
        }

        fun close() {
            closeCount++
        }
    }
}
