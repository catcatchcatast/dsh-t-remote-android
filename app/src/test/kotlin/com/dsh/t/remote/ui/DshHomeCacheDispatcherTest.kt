/*
 * DSH T-remote: ViewModel cache dispatcher regression coverage.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui

import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.diagnostics.HostDiagnostics
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.dsh.DshToolDetailsCache
import com.dsh.t.remote.filetransfer.AndroidSafFileBrowser
import com.dsh.t.remote.filetransfer.DshFileBrowserCoordinator
import com.dsh.t.remote.filetransfer.DshFileBrowserPersistence
import com.dsh.t.remote.filetransfer.DshFileTransferRepository
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.notification.DshNotificationRouter
import com.dsh.t.remote.runtime.AppliedSessionUpdate
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import com.dsh.t.remote.runtime.NativeHostRuntimeSnapshot
import com.dsh.t.remote.runtime.NativeRuntimeSnapshot
import com.dsh.t.remote.runtime.NativeSessionEvent
import com.dsh.t.remote.runtime.NativeSessionWatermark
import com.dsh.t.remote.runtime.SessionSyncCoordinator
import com.dsh.t.remote.runtime.SessionSyncPluginStatus
import com.dsh.t.remote.runtime.TerminalManagerAccess
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.dsh.t.remote.data.DshSessionSummary as CachedSessionSummary
import com.dsh.t.remote.data.DshWorkspaceSummary as CachedWorkspaceSummary

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class DshHomeCacheDispatcherTest {
    private lateinit var mainDispatcher: ExecutorCoroutineDispatcher
    private lateinit var ioDispatcher: ExecutorCoroutineDispatcher
    private val viewModelStore = androidx.lifecycle.ViewModelStore()

    @Before
    fun setUp() {
        mainDispatcher = namedDispatcher("dsh-test-main")
        ioDispatcher = namedDispatcher("dsh-test-io")
        kotlinx.coroutines.Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        kotlinx.coroutines.runBlocking(mainDispatcher) { viewModelStore.clear() }
        kotlinx.coroutines.Dispatchers.resetMain()
        mainDispatcher.close()
        ioDispatcher.close()
    }

    @Test
    fun initCacheReadsAndRuntimeSnapshotWritesRunOffMain() = runTest {
        val hostId = HostId("42")
        val host = Host(id = 42L, nickname = "fixture", hostname = "127.0.0.1")
        val runtimeFlow = MutableStateFlow(NativeRuntimeSnapshot())
        val cache = Mockito.mock(DshSessionCacheRepository::class.java)
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val readDone = java.util.concurrent.CountDownLatch(2)
        val cacheDone = java.util.concurrent.CountDownLatch(2)

        val cachedWorkspace = CachedWorkspaceSummary(
            hostId = hostId.value,
            workspaceId = "workspace-1",
            title = "Cached workspace",
            path = "/tmp/cached",
        )
        val cachedSession = CachedSessionSummary(
            hostId = hostId.value,
            sessionId = "session-cached",
            workspaceId = "workspace-1",
            title = "Cached session",
        )
        Mockito.`when`(cache.toolDetailsCache()).thenReturn(Mockito.mock(DshToolDetailsCache::class.java))
        Mockito.`when`(cache.getUiSnapshot()).thenReturn(com.dsh.t.remote.data.DshUiSnapshot())
        Mockito.`when`(cache.listWorkspaceSummaries(hostId.value)).thenAnswer {
            reads += Thread.currentThread().name
            readDone.countDown()
            listOf(cachedWorkspace)
        }
        Mockito.`when`(cache.listSessionSummaries(hostId.value, includeArchived = true)).thenAnswer {
            reads += Thread.currentThread().name
            readDone.countDown()
            listOf(cachedSession)
        }
        Mockito.doAnswer {
            writes += Thread.currentThread().name
            cacheDone.countDown()
            Unit
        }.`when`(cache).saveWorkspaceSummaries(Mockito.anyList<CachedWorkspaceSummary>())
        Mockito.doAnswer {
            writes += Thread.currentThread().name
            cacheDone.countDown()
            Unit
        }.`when`(cache).saveSessionSummaries(Mockito.anyList<CachedSessionSummary>())

        val hostRepository = Mockito.mock(HostRepository::class.java)
        Mockito.`when`(hostRepository.observeHosts()).thenReturn(flowOf(listOf(host)))
        val runtimes = Mockito.mock(HostRuntimeRegistry::class.java)
        Mockito.`when`(runtimes.snapshot).thenReturn(runtimeFlow)
        Mockito.`when`(runtimes.sessionEvents).thenReturn(MutableSharedFlow<NativeSessionEvent>())
        Mockito.`when`(runtimes.sessionWatermarks).thenReturn(MutableSharedFlow<NativeSessionWatermark>())
        val sessionSync = Mockito.mock(SessionSyncCoordinator::class.java)
        Mockito.`when`(sessionSync.pluginStatuses).thenReturn(MutableStateFlow<Map<HostId, SessionSyncPluginStatus>>(emptyMap()))
        Mockito.`when`(sessionSync.appliedUpdates).thenReturn(MutableSharedFlow<AppliedSessionUpdate>())

        val notificationRouter = Mockito.mock(DshNotificationRouter::class.java)
        Mockito.`when`(notificationRouter.route).thenReturn(MutableStateFlow(null))
        val diagnosticRepository = Mockito.mock(com.dsh.t.remote.data.HostDiagnosticRepository::class.java)
        Mockito.`when`(diagnosticRepository.observeAll()).thenReturn(emptyFlow())
        val dispatchers = CoroutineDispatchers(
            default = ioDispatcher,
            io = ioDispatcher,
            main = mainDispatcher,
        )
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
            dispatchers = dispatchers,
            diagnosticLog = Mockito.mock(SafeDiagnosticLog::class.java),
            terminalManagerAccess = TerminalManagerAccess(),
        )

        viewModelStore.put("cache-dispatch-test", viewModel)
        assertTrue(readDone.await(5, TimeUnit.SECONDS))
        runtimeFlow.value = NativeRuntimeSnapshot(
            hosts = mapOf(
                hostId to NativeHostRuntimeSnapshot(
                    hostId = hostId,
                    phase = HostConnectionPhase.ONLINE,
                    generation = 1L,
                    workspaces = listOf(
                        DshWorkspace(
                            ref = DshWorkspaceRef(hostId, "workspace-live"),
                            path = "/tmp/live",
                            title = "Live workspace",
                            sessionRefs = listOf(DshSessionRef(hostId, "session-live")),
                            createdAt = "2026-01-01T00:00:00Z",
                            updatedAt = "2026-01-01T00:00:01Z",
                            rawJson = "{}",
                        ),
                    ),
                    sessions = listOf(
                        DshSessionSummary(
                            ref = DshSessionRef(hostId, "session-live"),
                            updatedAt = 1L,
                            running = false,
                            blank = false,
                            parentSessionId = null,
                            origin = null,
                            cwd = "/tmp/live",
                            agentPreset = null,
                            rawJson = "{}",
                        ),
                    ),
                ),
            ),
        )

        assertTrue(cacheDone.await(5, TimeUnit.SECONDS))
        assertEquals(2, reads.size)
        assertEquals(2, writes.size)
        assertTrue(reads.all { it.contains("dsh-test-io") })
        assertTrue(writes.all { it.contains("dsh-test-io") })
    }

    private fun namedDispatcher(name: String): ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, name)
    }.asCoroutineDispatcher()
}
