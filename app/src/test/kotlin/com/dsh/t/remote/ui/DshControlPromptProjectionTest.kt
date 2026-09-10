/*
 * DSH T-remote: DSH control prompt projection regression coverage.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui

import com.dsh.t.remote.runtime.selectLatestDshControlBridge
import org.connectbot.data.entity.Host
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalBridgeRole
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DshControlPromptProjectionTest {
    @Test
    fun latestDshControlBridgeWinsOverStaleBridgeForSameHost() {
        val host = Host(id = 42L, nickname = "fixture", hostname = "127.0.0.1")
        val stale = bridge(host, disconnected = true)
        val current = bridge(host, disconnected = false)

        assertSame(current, selectLatestDshControlBridge(listOf(stale, current), host.id))
    }

    private fun bridge(host: Host, disconnected: Boolean): TerminalBridge = Mockito.mock(TerminalBridge::class.java).also { bridge ->
        Mockito.`when`(bridge.host).thenReturn(host)
        Mockito.`when`(bridge.role).thenReturn(TerminalBridgeRole.DSH_CONTROL)
        Mockito.`when`(bridge.isDisconnected).thenReturn(disconnected)
    }
}
