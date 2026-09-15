/*
 * DSH T-remote: ViewModel model reconnect regression coverage.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui


import androidx.lifecycle.ViewModelStore
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.DshHistoryCacheWrite
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.data.HostDiagnosticRepository
import com.dsh.t.remote.diagnostics.HostDiagnostics
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.dsh.DshToolDetailsCache
import com.dsh.t.remote.filetransfer.AndroidSafFileBrowser
import com.dsh.t.remote.filetransfer.DshFileBrowserCoordinator
import com.dsh.t.remote.filetransfer.DshFileBrowserPersistence
import com.dsh.t.remote.filetransfer.DshFileTransferRepository
import com.dsh.t.remote.model.DshAgentPresetCatalog
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshModelOption
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshSessionModels
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.notification.DshNotificationRouter
import com.dsh.t.remote.runtime.AppliedSessionUpdate
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import com.dsh.t.remote.runtime.NativeAssistantStreamEvent
import com.dsh.t.remote.runtime.NativeHostRuntimeSnapshot
import com.dsh.t.remote.runtime.NativeRuntimeSnapshot
import com.dsh.t.remote.runtime.NativeSessionEvent
import com.dsh.t.remote.runtime.NativeSessionWatermark
import com.dsh.t.remote.runtime.SessionSyncCoordinator
import com.dsh.t.remote.runtime.SessionSyncPluginStatus
import com.dsh.t.remote.runtime.TerminalManagerAccess
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.connectbot.di.CoroutineDispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class DshHomeModelReconnectTest {
    private lateinit var dispatcher: kotlinx.coroutines.test.TestDispatcher
    private lateinit var viewModelStore: ViewModelStore

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        viewModelStore = ViewModelStore()
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test
    fun failedModelsReadRetriesWhenSelectedHostBecomesOnlineAtSameGeneration() = runTest {
        val currentHost = HostId("host-current")
        val otherHost = HostId("host-other")
        val selected = DshSessionRef(currentHost, "session-1")
        val runtimeFlow = MutableStateFlow(NativeRuntimeSnapshot())
        val cache = Mockito.mock(DshSessionCacheRepository::class.java)
        Mockito.`when`(cache.toolDetailsCache()).thenReturn(Mockito.mock(DshToolDetailsCache::class.java))
        Mockito.doReturn(true).`when`(cache).savePagedHistory(any(), Mockito.nullable(String::class.java))
        Mockito.`when`(cache.getDraft(currentHost.value, selected.sessionId)).thenReturn(null)
        Mockito.`when`(cache.observeFileUploads(currentHost.value, selected.sessionId)).thenReturn(emptyFlow())

        val modelsCalls = AtomicInteger()
        val serverCurrent = DshModelSelection("server", "current-model", "high")
        val serverModels = DshSessionModels(
            current = serverCurrent,
            routable = true,
            options = listOf(
                DshModelOption(
                    provider = "server",
                    providerName = "Server",
                    model = "current-model",
                    modelName = "Current model",
                ),
            ),
        )
        val failedModels: DshApiResult<DshSessionModels> = DshApiResult.Failure(
            DshApiError.Transport(message = "not-ready", operation = "session_models"),
        )
        val successfulModels: DshApiResult<DshSessionModels> = DshApiResult.Success(serverModels)

        val hostRepository = Mockito.mock(HostRepository::class.java)
        Mockito.`when`(hostRepository.observeHosts()).thenReturn(flowOf(emptyList()))
        val runtimes = Mockito.mock(HostRuntimeRegistry::class.java)
        Mockito.`when`(runtimes.snapshot).thenReturn(runtimeFlow)
        Mockito.`when`(runtimes.sessionEvents).thenReturn(MutableSharedFlow<NativeSessionEvent>())
        Mockito.`when`(runtimes.assistantStreamEvents).thenReturn(MutableSharedFlow<NativeAssistantStreamEvent>())
        Mockito.`when`(runtimes.sessionWatermarks).thenReturn(MutableSharedFlow<NativeSessionWatermark>())
        Mockito.`when`(runtimes.history(selected, null)).thenReturn(
            DshApiResult.Success(com.dsh.t.remote.model.DshSessionHistory(emptyList(), false, null)),
        )
        Mockito.`when`(runtimes.models(selected)).thenAnswer {
            if (modelsCalls.incrementAndGet() == 1) failedModels else successfulModels
        }
        Mockito.`when`(runtimes.listAgentPresets(currentHost)).thenReturn(
            DshApiResult.Success(DshAgentPresetCatalog(emptyList(), authorable = false, hasDocument = false)),
        )
        Mockito.`when`(runtimes.describeFileTransfer(currentHost, selected.sessionId)).thenReturn(
            Result.failure(IllegalStateException("fixture does not load file policy")),
        )

        val sessionSync = Mockito.mock(SessionSyncCoordinator::class.java)
        Mockito.`when`(sessionSync.pluginStatuses).thenReturn(
            MutableStateFlow<Map<HostId, SessionSyncPluginStatus>>(emptyMap()),
        )
        Mockito.`when`(sessionSync.appliedUpdates).thenReturn(MutableSharedFlow<AppliedSessionUpdate>())
        Mockito.`when`(sessionSync.acquireInteractiveRequest(currentHost)).thenReturn(Closeable {})
        Mockito.`when`(sessionSync.refreshLatestHistory(selected, 1L)).thenReturn(false)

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
        viewModelStore.put("home", viewModel)

        runtimeFlow.value = snapshot(currentHost, HostConnectionPhase.CONNECTING, generation = 1L, updatedAt = 1L)
        runCurrent()
        viewModel.selectSession(selected, knownBlank = true)
        runCurrent()

        assertEquals(1, modelsCalls.get())
        assertFalse(viewModel.uiState.value.isModelLoading)
        assertNotNull(viewModel.uiState.value.modelError)

        runtimeFlow.value = NativeRuntimeSnapshot(
            hosts = mapOf(
                currentHost to snapshot(currentHost, HostConnectionPhase.CONNECTING, generation = 1L, updatedAt = 1L).hosts.getValue(currentHost),
                otherHost to snapshot(otherHost, HostConnectionPhase.ONLINE, generation = 1L, updatedAt = 1L).hosts.getValue(otherHost),
            ),
        )
        runCurrent()
        assertEquals(1, modelsCalls.get())

        runtimeFlow.value = snapshot(currentHost, HostConnectionPhase.ONLINE, generation = 1L, updatedAt = 1L)
        runCurrent()
        assertEquals(2, modelsCalls.get())
        assertEquals(serverCurrent, viewModel.uiState.value.selectedModel)
        assertNull(viewModel.uiState.value.modelError)
        assertFalse(viewModel.uiState.value.isModelLoading)

        runtimeFlow.value = snapshot(currentHost, HostConnectionPhase.ONLINE, generation = 1L, updatedAt = 2L)
        runCurrent()
        assertEquals(2, modelsCalls.get())
    }

    private fun snapshot(
        hostId: HostId,
        phase: HostConnectionPhase,
        generation: Long,
        updatedAt: Long,
    ): NativeRuntimeSnapshot {
        val session = DshSessionSummary(
            ref = DshSessionRef(hostId, "session-1"),
            updatedAt = updatedAt,
            running = false,
            blank = true,
            parentSessionId = null,
            origin = null,
            cwd = "/tmp/project",
            agentPreset = null,
            rawJson = "{\"title\":\"Session\"}",
        )
        return NativeRuntimeSnapshot(
            hosts = mapOf(
                hostId to NativeHostRuntimeSnapshot(
                    hostId = hostId,
                    phase = phase,
                    generation = generation,
                    sessions = listOf(session),
                ),
            ),
        )
    }
}
