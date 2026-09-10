/*
 * DSH T-remote: application-scoped terminal service seam.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package com.dsh.t.remote.runtime

import android.annotation.SuppressLint
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalBridgeRole
import org.connectbot.service.TerminalInstanceId
import org.connectbot.service.TerminalManager
import javax.inject.Inject
import javax.inject.Singleton

data class TerminalInstanceSummary(
    val id: TerminalInstanceId,
    val hostId: Long,
    val inNetworkRecovery: Boolean,
    val connecting: Boolean,
    val online: Boolean,
    val disconnected: Boolean,
    val awaitingClose: Boolean,
    val progress: Int?,
)


/** Selects the newest live DSH control bridge so a stale disconnect cannot own a prompt response. */
internal fun selectLatestDshControlBridge(
    bridges: List<TerminalBridge>,
    hostId: Long,
): TerminalBridge? = bridges.asReversed().firstOrNull { bridge ->
    bridge.host.id == hostId &&
        bridge.role == TerminalBridgeRole.DSH_CONTROL &&
        !bridge.isDisconnected
}

/** Keeps the Android service reference and mutable bridges out of screen ViewModels. */
@Singleton
class TerminalManagerAccess @Inject constructor() {
    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var attached: TerminalManager? = null

    val current: TerminalManager?
        get() = attached

    fun attach(manager: TerminalManager) {
        attached = manager
    }

    fun summaries(bridges: List<TerminalBridge> = attached?.bridgesFlow?.value.orEmpty()): Map<Long, List<TerminalInstanceSummary>> = bridges.asSequence()
        .filter(TerminalBridge::isInteractiveTerminal)
        .map { bridge ->
            TerminalInstanceSummary(
                id = bridge.terminalInstanceId,
                hostId = bridge.host.id,
                inNetworkRecovery = bridge.isInGracePeriod(),
                connecting = bridge.isConnecting,
                online = bridge.isSessionOpen,
                disconnected = bridge.isDisconnected,
                awaitingClose = bridge.isAwaitingClose(),
                progress = bridge.progressState.value?.progress,
            )
        }
        .groupBy(TerminalInstanceSummary::hostId)

    fun reconnect(id: TerminalInstanceId) {
        val manager = attached ?: return
        manager.bridgesFlow.value.firstOrNull { it.terminalInstanceId == id }?.let(manager::requestReconnect)
    }

    fun close(id: TerminalInstanceId) {
        attached?.bridgesFlow?.value
            ?.firstOrNull { it.terminalInstanceId == id }
            ?.dispatchDisconnect(DisconnectReason.USER_REQUESTED)
    }
}
