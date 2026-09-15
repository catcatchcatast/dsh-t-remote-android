/*
 * DSH T-remote: Host detail known-host refresh regression coverage.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui


import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.data.HostDiagnosticRepository
import com.dsh.t.remote.diagnostics.HostDiagnostics
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.dsh.DshToolDetailsCache
import com.dsh.t.remote.filetransfer.AndroidSafFileBrowser
import com.dsh.t.remote.filetransfer.DshFileBrowserCoordinator
import com.dsh.t.remote.filetransfer.DshFileBrowserPersistence
import com.dsh.t.remote.filetransfer.DshFileTransferRepository
import com.dsh.t.remote.notification.DshNotificationRouter
import com.dsh.t.remote.runtime.AppliedSessionUpdate
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import com.dsh.t.remote.runtime.NativeAssistantStreamEvent
import com.dsh.t.remote.runtime.NativeSessionEvent
import com.dsh.t.remote.runtime.NativeSessionWatermark
import com.dsh.t.remote.runtime.SessionSyncCoordinator
import com.dsh.t.remote.runtime.SessionSyncPluginStatus
import com.dsh.t.remote.runtime.TerminalManagerAccess
import com.trilead.ssh2.crypto.fingerprint.KeyFingerprint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.KnownHost
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.TerminalManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class DshHomeHostFingerprintRefreshTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test
    fun hostKeyConfirmationStatusRefreshesVisibleHostFingerprint() = runTest {
        val host = Host(id = 42L, nickname = "fixture", hostname = "127.0.0.1")
        val knownHosts = MutableStateFlow<List<KnownHost>>(emptyList())
        val hostStatusChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val bridges = MutableStateFlow(emptyList<org.connectbot.service.TerminalBridge>())

        val hostRepository = Mockito.mock(HostRepository::class.java)
        Mockito.`when`(hostRepository.observeHosts()).thenReturn(flowOf(listOf(host)))
        Mockito.`when`(hostRepository.getKnownHostsForHost(host.id)).thenAnswer { knownHosts.value }

        val cache = Mockito.mock(DshSessionCacheRepository::class.java)
        Mockito.`when`(cache.toolDetailsCache()).thenReturn(Mockito.mock(DshToolDetailsCache::class.java))
        Mockito.`when`(cache.getUiSnapshot()).thenReturn(com.dsh.t.remote.data.DshUiSnapshot())
        Mockito.`when`(cache.listWorkspaceSummaries(host.id.toString())).thenReturn(emptyList())
        Mockito.`when`(cache.listSessionSummaries(host.id.toString(), includeArchived = true)).thenReturn(emptyList())
        val runtimes = Mockito.mock(HostRuntimeRegistry::class.java)
        Mockito.`when`(runtimes.snapshot).thenReturn(MutableStateFlow(com.dsh.t.remote.runtime.NativeRuntimeSnapshot()))
        Mockito.`when`(runtimes.sessionEvents).thenReturn(MutableSharedFlow<NativeSessionEvent>())
        Mockito.`when`(runtimes.assistantStreamEvents).thenReturn(MutableSharedFlow<NativeAssistantStreamEvent>())
        Mockito.`when`(runtimes.sessionWatermarks).thenReturn(MutableSharedFlow<NativeSessionWatermark>())
        Mockito.`when`(runtimes.connect(host)).thenReturn(Job())

        val sessionSync = Mockito.mock(SessionSyncCoordinator::class.java)
        Mockito.`when`(sessionSync.pluginStatuses).thenReturn(
            MutableStateFlow<Map<com.dsh.t.remote.model.HostId, SessionSyncPluginStatus>>(emptyMap()),
        )
        Mockito.`when`(sessionSync.appliedUpdates).thenReturn(MutableSharedFlow<AppliedSessionUpdate>())

        val notificationRouter = Mockito.mock(DshNotificationRouter::class.java)
        Mockito.`when`(notificationRouter.route).thenReturn(MutableStateFlow(null))
        val diagnosticRepository = Mockito.mock(HostDiagnosticRepository::class.java)
        Mockito.`when`(diagnosticRepository.observeAll()).thenReturn(emptyFlow())

        val viewModel = DshHomeViewModel(
            hostRepository = hostRepository,
            runtimes = runtimes,
            cache = cache,
            fileTransfers = Mockito.mock(DshFileTransferRepository::class.java),
            fileBrowserCoordinator = Mockito.mock(DshFileBrowserCoordinator::class.java),
            fileBrowserPersistence = Mockito.mock(DshFileBrowserPersistence::class.java),
            localFileBrowser = Mockito.mock(AndroidSafFileBrowser::class.java),
            notificationRouter = notificationRouter,
            sessionSync = sessionSync,
            hostDiagnostics = Mockito.mock(HostDiagnostics::class.java),
            diagnosticRepository = diagnosticRepository,
            dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
            diagnosticLog = Mockito.mock(SafeDiagnosticLog::class.java),
            terminalManagerAccess = TerminalManagerAccess(),
        )
        val terminalManager = Mockito.mock(TerminalManager::class.java)
        Mockito.`when`(terminalManager.bridgesFlow).thenReturn(bridges)
        Mockito.`when`(terminalManager.hostStatusChangedFlow).thenReturn(hostStatusChanged)

        viewModel.setTerminalManager(terminalManager)
        runCurrent()
        viewModel.openHostDetail(host.id)
        runCurrent()
        assertEquals("", viewModel.uiState.value.hostFingerprints[host.id])

        val key = byteArrayOf(1, 2, 3, 4)
        knownHosts.value = listOf(
            KnownHost(
                hostId = host.id,
                hostname = host.hostname,
                port = host.port,
                hostKeyAlgo = "ssh-ed25519",
                hostKey = key,
            ),
        )
        hostStatusChanged.emit(Unit)
        runCurrent()

        assertEquals(
            "ssh-ed25519 ${KeyFingerprint.createSHA256Fingerprint(key)}",
            viewModel.uiState.value.hostFingerprints[host.id],
        )
    }
}
