/*
 * DSH T-remote: native multi-host project tree and conversation state.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui


import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.DshFileUpload
import com.dsh.t.remote.data.DshFileUploadState
import com.dsh.t.remote.data.DshHistoryCacheWrite
import com.dsh.t.remote.data.DshHistoryPage
import com.dsh.t.remote.data.DshHistoryPageHeader
import com.dsh.t.remote.data.DshHistoryPreview
import com.dsh.t.remote.data.DshLocalBodyVerificationResult
import com.dsh.t.remote.data.DshPendingImageRef
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.data.DshSessionDraft
import com.dsh.t.remote.data.DshSessionSyncState
import com.dsh.t.remote.data.DshSortMode
import com.dsh.t.remote.data.DshUiSnapshot
import com.dsh.t.remote.data.HISTORY_CACHE_LATEST_EVENT_LIMIT
import com.dsh.t.remote.data.HISTORY_CACHE_SEGMENT_SIZE
import com.dsh.t.remote.data.HISTORY_PREVIEW_EVENT_LIMIT
import com.dsh.t.remote.data.HistoryPreviewReadMetric
import com.dsh.t.remote.data.HostDiagnosticEntity
import com.dsh.t.remote.data.HostDiagnosticKind
import com.dsh.t.remote.data.HostDiagnosticRepository
import com.dsh.t.remote.data.decodeHistoryEntriesJson
import com.dsh.t.remote.data.historyToolReferenceCounts
import com.dsh.t.remote.diagnostics.HostDiagnostics
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.dsh.DshQueuedItem
import com.dsh.t.remote.filetransfer.AndroidFileBrowserEntry
import com.dsh.t.remote.filetransfer.AndroidSafFileBrowser
import com.dsh.t.remote.filetransfer.AndroidSafFileCapabilities
import com.dsh.t.remote.filetransfer.AttachmentHandling
import com.dsh.t.remote.filetransfer.DshBrowserEntryKind
import com.dsh.t.remote.filetransfer.DshFileBrowserCoordinator
import com.dsh.t.remote.filetransfer.DshFileBrowserDescription
import com.dsh.t.remote.filetransfer.DshFileBrowserEntry
import com.dsh.t.remote.filetransfer.DshFileBrowserListing
import com.dsh.t.remote.filetransfer.DshFileBrowserLocation
import com.dsh.t.remote.filetransfer.DshFileBrowserPersistence
import com.dsh.t.remote.filetransfer.DshFileConflictPolicy
import com.dsh.t.remote.filetransfer.DshFileTransferRepository
import com.dsh.t.remote.filetransfer.DshGenericFileTransfer
import com.dsh.t.remote.filetransfer.DshImageIntakePolicy
import com.dsh.t.remote.model.DshAgentPreset
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshContentBlock
import com.dsh.t.remote.model.DshDirectoryEntry
import com.dsh.t.remote.model.DshDirectoryListing
import com.dsh.t.remote.model.DshGoalRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshModelOption
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshPromptPart
import com.dsh.t.remote.model.DshQueueAction
import com.dsh.t.remote.model.DshResponseResult
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSubagentListEntry
import com.dsh.t.remote.model.DshSubagentMode
import com.dsh.t.remote.model.DshThinkingTranslationRef
import com.dsh.t.remote.model.DshThinkingTranslationRequest
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.model.HostRpcRef
import com.dsh.t.remote.notification.DshNotificationRouter
import com.dsh.t.remote.runtime.AppliedSessionUpdate
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import com.dsh.t.remote.runtime.NativeAssistantStreamEvent
import com.dsh.t.remote.runtime.NativeHostRuntimeSnapshot
import com.dsh.t.remote.runtime.NativeSessionEvent
import com.dsh.t.remote.runtime.NativeSessionWatermark
import com.dsh.t.remote.runtime.PendingInteraction
import com.dsh.t.remote.runtime.PendingInteractionKind
import com.dsh.t.remote.runtime.SessionSyncCoordinator
import com.dsh.t.remote.runtime.SessionSyncPluginPhase
import com.dsh.t.remote.runtime.SessionSyncPluginStatus
import com.dsh.t.remote.runtime.TerminalInstanceSummary
import com.dsh.t.remote.runtime.TerminalManagerAccess
import com.dsh.t.remote.runtime.isCanonicalHistoryCacheLayout
import com.dsh.t.remote.runtime.isContiguous
import com.dsh.t.remote.runtime.isHistoryCacheTrusted
import com.dsh.t.remote.runtime.previousCachedHistorySegment
import com.dsh.t.remote.runtime.usesLegacyVisibleSync
import com.dsh.t.remote.ui.conversation.AssistantStreamPresentationKey
import com.dsh.t.remote.ui.conversation.AssistantStreamPresentationSlot
import com.dsh.t.remote.ui.conversation.ConversationHistoryAccumulator
import com.dsh.t.remote.ui.conversation.ConversationHistoryParser
import com.dsh.t.remote.ui.conversation.ConversationItem
import com.dsh.t.remote.ui.conversation.ConversationTodoItem
import com.dsh.t.remote.ui.conversation.ConversationTodoStatus
import com.dsh.t.remote.ui.conversation.LiveAppendResult
import com.dsh.t.remote.ui.conversation.PromptDeliveryStatus
import com.dsh.t.remote.ui.conversation.ThinkingTranslationSegmenter
import com.dsh.t.remote.ui.conversation.contiguousHistoryEntriesAfter
import com.dsh.t.remote.ui.sessiontree.SessionTreeOptions
import com.dsh.t.remote.ui.sessiontree.SessionTreeProject
import com.dsh.t.remote.ui.sessiontree.SessionTreeProjection
import com.dsh.t.remote.ui.sessiontree.SessionTreeSort
import com.dsh.t.remote.ui.sessiontree.findReusableBlankSession
import com.dsh.t.remote.ui.sessiontree.projectSessionTree
import com.dsh.t.remote.ui.sessiontree.redundantBlankSessions
import com.dsh.t.remote.ui.sessiontree.sessionTreeTitle
import com.dsh.t.remote.ui.sessiontree.toggleExpandedProject
import com.trilead.ssh2.crypto.fingerprint.KeyFingerprint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalInstanceId
import org.connectbot.service.TerminalManager
import org.connectbot.transport.SSH
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import com.dsh.t.remote.data.DshSessionSummary as CachedSessionSummary
import com.dsh.t.remote.data.DshWorkspaceSummary as CachedWorkspaceSummary

data class NativeQuestionAnswer(
    val id: String,
    val selected: List<String>,
    val custom: String? = null,
)

data class HostProjectData(
    val workspaces: List<DshWorkspace> = emptyList(),
    val sessions: List<DshSessionSummary> = emptyList(),
    val archivedSessionIds: Set<String> = emptySet(),
    val fromEncryptedCache: Boolean = false,
)

internal data class DshCachedHostSnapshot(
    val workspaces: List<CachedWorkspaceSummary>,
    val sessions: List<CachedSessionSummary>,
) {
    fun deltaFrom(durable: DshCachedHostSnapshot?): DshCachedHostSnapshot {
        if (durable == null) return this
        val durableWorkspaces = durable.workspaces.associateBy { it.hostId to it.workspaceId }
        val durableSessions = durable.sessions.associateBy { it.hostId to it.sessionId }
        return copy(
            workspaces = workspaces.filter { current ->
                durableWorkspaces[current.hostId to current.workspaceId]?.sameContentAs(current) != true
            },
            sessions = sessions.filter { current ->
                durableSessions[current.hostId to current.sessionId]?.sameContentAs(current) != true
            },
        )
    }

    fun merge(next: DshCachedHostSnapshot): DshCachedHostSnapshot {
        val mergedWorkspaces = workspaces.associateBy { it.hostId to it.workspaceId }.toMutableMap()
        next.workspaces.forEach { mergedWorkspaces[it.hostId to it.workspaceId] = it }
        val mergedSessions = sessions.associateBy { it.hostId to it.sessionId }.toMutableMap()
        next.sessions.forEach { mergedSessions[it.hostId to it.sessionId] = it }
        return DshCachedHostSnapshot(mergedWorkspaces.values.toList(), mergedSessions.values.toList())
    }
}

private fun CachedWorkspaceSummary.sameContentAs(other: CachedWorkspaceSummary): Boolean = hostId == other.hostId &&
    workspaceId == other.workspaceId &&
    title == other.title &&
    path == other.path &&
    sessionIds == other.sessionIds &&
    createdAt == other.createdAt &&
    updatedAt == other.updatedAt &&
    rawJson == other.rawJson

private fun CachedSessionSummary.sameContentAs(other: CachedSessionSummary): Boolean = hostId == other.hostId &&
    sessionId == other.sessionId &&
    workspaceId == other.workspaceId &&
    title == other.title &&
    updatedAt == other.updatedAt &&
    running == other.running &&
    blank == other.blank &&
    archived == other.archived &&
    parentSessionId == other.parentSessionId &&
    cwd == other.cwd &&
    agentPreset == other.agentPreset &&
    rawJson == other.rawJson

/** Serializes one Host's summary writes while retaining only the newest pending snapshot. */
internal class DshHostCacheWriteScheduler(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val persist: suspend (DshCachedHostSnapshot) -> Unit,
    private val onFailure: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var pending: DshCachedHostSnapshot? = null
    private var durable: DshCachedHostSnapshot? = null
    private var worker: Job? = null
    private var closed = false

    fun submit(snapshot: DshCachedHostSnapshot) {
        synchronized(lock) {
            if (closed) return
            pending = snapshot
            startWorkerLocked()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            pending = null
            worker?.cancel()
            worker = null
        }
    }

    private fun startWorkerLocked() {
        if (!closed && worker?.isActive != true) {
            worker = scope.launch(dispatcher) { drain() }
        }
    }

    private suspend fun drain() {
        while (true) {
            val next = synchronized(lock) {
                pending?.also { pending = null } ?: run {
                    worker = null
                    return
                }
            }
            val delta = synchronized(lock) { next.deltaFrom(durable) }
            if (durable != null && delta.workspaces.isEmpty() && delta.sessions.isEmpty()) continue
            try {
                persist(delta)
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    durable = null
                    worker = null
                    if (!closed && pending == null) pending = next
                }
                throw cancelled
            } catch (error: Exception) {
                val retryNewer: Boolean
                synchronized(lock) {
                    durable = null
                    val hadPendingSubmission = pending != null
                    if (pending == null) pending = next
                    worker = null
                    // Retry one snapshot already waiting; retain a lone failed snapshot for a
                    // later submit instead of spinning on a permanently failing write.
                    retryNewer = hadPendingSubmission
                    if (retryNewer) startWorkerLocked()
                }
                runCatching { onFailure(error) }
                return
            }
            synchronized(lock) { durable = durable?.merge(next) ?: next }
        }
    }
}

data class PendingImageUi(
    val reference: String,
    val mediaType: String,
    val name: String?,
    val bytes: ByteArray,
    val width: Int? = null,
    val height: Int? = null,
    val policyFingerprint: String? = null,
    val adapted: Boolean = false,
)

data class ConversationTranslationUi(
    val sourceHash: String,
    val text: String,
)

private data class ConversationTranslationCandidate(
    val key: String,
    val source: String,
    val seq: Long?,
    val blockIndex: Int,
)

private data class ConversationTranslationBatch(
    val session: DshSessionRef?,
    val generation: Long,
    val candidates: List<ConversationTranslationCandidate>,
)


private data class CachedHistoryPreview(
    val preview: DshHistoryPreview,
    val entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
)

private data class CachedHistoryDisplay(
    val imageLimits: DshImageLimitsUi?,
    val projection: SessionProjectionUi?,
    val runningTurn: DshRunningTurnUi?,
)

private data class CachedHistoryTail(
    val latestEntries: List<com.dsh.t.remote.model.DshHistoryEntry>,
    val latestPage: CachedHistoryPageMetadata,
    val headers: List<DshHistoryPageHeader>,
    val projectionsJson: String?,
)

internal data class CachedHistoryWindow(
    val entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
    val hasMore: Boolean,
)

private enum class CachedHistoryWindowCompletion {
    THREE_ROUND_EVENTS_READY,
    CACHE_EXHAUSTED,
}

private data class CachedHistoryWindowResult(
    val window: CachedHistoryWindow,
    val userRoundCount: Int,
    val completion: CachedHistoryWindowCompletion,
)

internal data class HistoryRefreshKey(
    val ref: DshSessionRef,
    val generation: Long,
)

internal data class HistoryRefreshRequest(
    val targetSeq: Long,
    val force: Boolean,
)

/** Coalesces display refreshes without creating a second event/sequence state machine. */
internal class HistoryRefreshCoalescer(
    private val scope: CoroutineScope,
    private val refresh: suspend (HistoryRefreshKey, HistoryRefreshRequest) -> Unit,
    private val beforeIdleCleanup: suspend () -> Unit = {},
) {
    private val lock = Any()
    private val pendingTargets = mutableMapOf<HistoryRefreshKey, HistoryRefreshRequest>()
    private val jobs = mutableMapOf<HistoryRefreshKey, Job>()

    fun request(key: HistoryRefreshKey, targetSeq: Long, force: Boolean = false) {
        synchronized(lock) {
            val previous = pendingTargets[key]
            pendingTargets[key] = HistoryRefreshRequest(
                targetSeq = maxOf(previous?.targetSeq ?: Long.MIN_VALUE, targetSeq),
                force = previous?.force == true || force,
            )
            if (!jobs.containsKey(key)) startLocked(key)
        }
    }

    private fun startLocked(key: HistoryRefreshKey) {
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) { run(key) }
        jobs[key] = job
        job.start()
    }

    fun cancel(key: HistoryRefreshKey) {
        val job = synchronized(lock) {
            pendingTargets.remove(key)
            jobs.remove(key)
        }
        job?.cancel()
    }

    fun cancelAll() {
        val jobsToCancel = synchronized(lock) {
            pendingTargets.clear()
            val jobsToCancel = jobs.values.toList()
            jobs.clear()
            jobsToCancel
        }
        jobsToCancel.forEach(Job::cancel)
    }

    private suspend fun run(key: HistoryRefreshKey) {
        try {
            while (true) {
                val request = synchronized(lock) {
                    pendingTargets.remove(key)
                }
                if (request == null) {
                    // Testable seam for the exact request-after-consume/before-finally window.
                    beforeIdleCleanup()
                    return
                }
                refresh(key, request)
            }
        } finally {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(lock) {
                if (jobs[key] === currentJob) {
                    jobs.remove(key)
                    if (pendingTargets.containsKey(key)) startLocked(key)
                }
            }
        }
    }
}


private data class CachedHistoryEntryMetadata(
    val entry: com.dsh.t.remote.model.DshHistoryEntry,
    val sequence: Long?,
    val identity: String,
    val isUserRound: Boolean,
    val inputOrder: Int,
)

private data class CachedHistoryPageMetadata(
    val entries: List<CachedHistoryEntryMetadata>,
) {
    val minSequence: Long? = entries.mapNotNull { it.sequence }.minOrNull()
}

private class CachedHistoryWindowAccumulator(
    latestPage: CachedHistoryPageMetadata,
    private val maxEntries: Int,
) {
    private var retained = emptyList<CachedHistoryEntryMetadata>()

    init {
        require(maxEntries > 0)
        mergeAndBound(latestPage.entries)
    }

    val size: Int
        get() = retained.size

    val userRoundCount: Int
        get() = retained.count { it.isUserRound }

    fun addOlderPage(page: CachedHistoryPageMetadata) {
        mergeAndBound(page.entries + retained)
    }

    fun entries(): List<com.dsh.t.remote.model.DshHistoryEntry> = retained.map { it.entry }

    private fun mergeAndBound(candidates: List<CachedHistoryEntryMetadata>) {
        retained = uniqueCachedHistoryEntries(candidates).takeLast(maxEntries)
    }
}

/** Hydration keeps every lightweight event from the most recent local user rounds. */
private class HydratedHistoryWindowAccumulator(
    latestPage: CachedHistoryPageMetadata,
    private val minimumRounds: Int,
) {
    private val latestEntries = latestPage.entries
    private var retained = emptyList<CachedHistoryEntryMetadata>()

    init {
        require(minimumRounds >= 0)
        mergeAndRetain(latestPage.entries)
    }

    val userRoundCount: Int
        get() = retained.count { it.isUserRound }

    fun addOlderPage(page: CachedHistoryPageMetadata) {
        mergeAndRetain(page.entries + retained)
    }

    fun entries(): List<com.dsh.t.remote.model.DshHistoryEntry> = retained.map { it.entry }

    private fun mergeAndRetain(candidates: List<CachedHistoryEntryMetadata>) {
        val unique = uniqueCachedHistoryEntries(candidates)
        if (minimumRounds == 0) {
            retained = unique
            return
        }
        val userRoundPositions = unique.mapIndexedNotNull { index, entry ->
            index.takeIf { entry.isUserRound }
        }
        retained = if (userRoundPositions.size < minimumRounds) {
            unique
        } else {
            // The bounded latest page is already read. Retain its complete lightweight events
            // so an older compact preview cannot survive with a missing tool/body reference
            // merely because it precedes the minimum three user rounds.
            uniqueCachedHistoryEntries(latestEntries + unique.drop(userRoundPositions[userRoundPositions.size - minimumRounds]))
        }
    }
}

private val CACHED_HISTORY_ENTRY_ORDER = compareBy<CachedHistoryEntryMetadata> { it.sequence == null }
    .thenBy { it.sequence ?: Long.MAX_VALUE }
    .thenBy { it.inputOrder }

/**
 * Deduplicates and bounds a cached first-screen window without requiring all older pages to be
 * opened. [olderPages] is ordered nearest-to-farthest from [latestEntries].
 */
internal fun boundedCachedHistoryEntries(
    latestEntries: List<com.dsh.t.remote.model.DshHistoryEntry>,
    olderPages: List<List<com.dsh.t.remote.model.DshHistoryEntry>>,
    minimumRounds: Int = 3,
    maxEntries: Int = 384,
    maxOlderPages: Int = 3,
): List<com.dsh.t.remote.model.DshHistoryEntry> {
    require(minimumRounds >= 0)
    require(maxEntries > 0)
    require(maxOlderPages >= 0)
    val window = CachedHistoryWindowAccumulator(
        latestPage = latestEntries.toCachedHistoryPageMetadata(),
        maxEntries = maxEntries,
    )
    var rounds = window.userRoundCount
    var pagesRead = 0
    for (page in olderPages) {
        if (rounds >= minimumRounds || window.size >= maxEntries || pagesRead >= maxOlderPages) break
        window.addOlderPage(page.toCachedHistoryPageMetadata())
        rounds = window.userRoundCount
        pagesRead++
    }
    return window.entries()
}

/** Hydration window policy used by the first-screen cache path; its batch limit is separate. */
internal fun hydratedCachedHistoryEntries(
    latestEntries: List<com.dsh.t.remote.model.DshHistoryEntry>,
    olderPages: List<List<com.dsh.t.remote.model.DshHistoryEntry>>,
    minimumRounds: Int = 3,
): List<com.dsh.t.remote.model.DshHistoryEntry> {
    require(minimumRounds >= 0)
    val window = HydratedHistoryWindowAccumulator(
        latestPage = latestEntries.toCachedHistoryPageMetadata(),
        minimumRounds = minimumRounds,
    )
    for (page in olderPages) {
        if (window.userRoundCount >= minimumRounds) break
        window.addOlderPage(page.toCachedHistoryPageMetadata())
    }
    return window.entries()
}

/** Returns only narrative cached bodies; tool detail refs are deliberately excluded. */
internal fun cachedBodyReferencesForHistoryItems(
    items: Iterable<ConversationItem>,
): List<com.dsh.t.remote.model.DshCachedTextBody> {
    val seen = mutableSetOf<com.dsh.t.remote.model.DshDetailsRef>()
    return buildList {
        items.forEach { item ->
            val bodyParts = when (item) {
                is ConversationItem.UserMessage -> item.bodyParts
                is ConversationItem.AssistantMessage -> item.bodyParts
                is ConversationItem.Reasoning -> item.bodyParts
                else -> emptyList()
            }
            bodyParts.forEach { part ->
                val body = part.cachedBody ?: return@forEach
                if (seen.add(body.ref)) add(body)
            }
        }
    }
}

/** Body readiness requires the same selected ref/load epoch and every referenced body complete. */
internal fun shouldRecordLocalThreeRoundBodies(
    requestedRef: DshSessionRef,
    requestedLoadEpoch: Long,
    selectedRef: DshSessionRef?,
    activeLoadEpoch: Long?,
    bodyCount: Int,
    completeBodyCount: Int,
): Boolean = requestedRef == selectedRef &&
    requestedLoadEpoch == activeLoadEpoch &&
    completeBodyCount == bodyCount

internal fun deduplicateCachedHistoryEntries(
    entries: Iterable<com.dsh.t.remote.model.DshHistoryEntry>,
): List<com.dsh.t.remote.model.DshHistoryEntry> = uniqueCachedHistoryEntries(
    entries.toList().toCachedHistoryPageMetadata().entries,
).map { it.entry }

private fun uniqueCachedHistoryEntries(
    candidates: List<CachedHistoryEntryMetadata>,
): List<CachedHistoryEntryMetadata> {
    val unique = linkedMapOf<String, CachedHistoryEntryMetadata>()
    candidates.forEachIndexed { inputOrder, candidate ->
        unique.putIfAbsent(candidate.identity, candidate.copy(inputOrder = inputOrder))
    }
    return unique.values.sortedWith(CACHED_HISTORY_ENTRY_ORDER)
}

/** Returns true only when the target is present in a locally contiguous sequence run. */
internal fun hasContiguousHistoryTarget(
    entries: Iterable<com.dsh.t.remote.model.DshHistoryEntry>,
    targetSeq: Long,
): Boolean {
    val sequences = entries.mapNotNull { it.serverSeq() }.toSortedSet()
    if (sequences.isEmpty()) return false
    var expected = sequences.first()
    for (sequence in sequences) {
        if (sequence > targetSeq) break
        if (sequence != expected) return false
        if (sequence == targetSeq) return true
        if (expected == Long.MAX_VALUE) return false
        expected++
    }
    return false
}

data class ImageViewerUi(
    val mediaType: String,
    val name: String?,
    val bytes: ByteArray,
)

private data class OptimisticUserMessage(
    val item: ConversationItem.UserMessage,
    val promptText: String,
    val hasImages: Boolean,
    val baselineSeq: Long?,
)

data class DshImageLimitsUi(
    val maxImageBytes: Int,
    val maxImagesPerMessage: Int,
    val maxMessageImageBytes: Int,
    val maxImagePixels: Long,
    val maxImageDimension: Int,
    val mediaTypes: Set<String>,
)

data class DshImageIntakeUi(
    val mode: String,
    val modelAcceptsImages: Boolean,
    val acceptedMediaTypes: Set<String>,
    val sourceMaxMessageBytes: Long,
    val sourceMaxDimension: Int,
    val target: DshImageLimitsUi,
    val policyFingerprint: String,
)

enum class DshImageIntakeStatus {
    LOADING,
    SUPPORTED,
    UNSUPPORTED,
    LEGACY,
    FAILED,
}

private fun DshImageIntakePolicy.toUi(): DshImageIntakeUi = DshImageIntakeUi(
    mode = mode,
    modelAcceptsImages = modelAcceptsImages,
    acceptedMediaTypes = acceptedMediaTypes,
    sourceMaxMessageBytes = sourceMaxMessageBytes,
    sourceMaxDimension = sourceMaxDimension,
    target = DshImageLimitsUi(
        maxImageBytes = target.maxImageBytes,
        maxImagesPerMessage = target.maxImagesPerMessage,
        maxMessageImageBytes = target.maxMessageImageBytes,
        maxImagePixels = target.maxImagePixels,
        maxImageDimension = target.maxImageDimension,
        mediaTypes = acceptedMediaTypes,
    ),
    policyFingerprint = policyFingerprint,
)

private fun DshHomeUiState.currentVisualLimits(): DshImageLimitsUi? = when (imageIntakeStatus) {
    DshImageIntakeStatus.SUPPORTED -> imageIntake?.target
    DshImageIntakeStatus.LEGACY -> imageLimits
    else -> null
}

private fun DshHomeUiState.visualAvailabilityError(): String? {
    val ref = selectedSession
    if (
        ref != null &&
        imageIntakeStatus in setOf(DshImageIntakeStatus.SUPPORTED, DshImageIntakeStatus.LEGACY) &&
        imageIntakeGeneration != runtimes[ref.hostId]?.generation
    ) {
        return "正在刷新目标主机的图片策略，请稍后重试"
    }
    return when (imageIntakeStatus) {
        DshImageIntakeStatus.LOADING -> "正在读取目标主机的图片策略，请稍后重试"

        DshImageIntakeStatus.FAILED -> "无法确认目标主机的图片策略，请重试或改用文件上传"

        DshImageIntakeStatus.UNSUPPORTED -> "当前模型不支持图片，请改用文件上传"

        DshImageIntakeStatus.SUPPORTED -> if (imageIntake?.modelAcceptsImages == true) null else "当前模型不支持图片，请改用文件上传"

        DshImageIntakeStatus.LEGACY -> when {
            imageLimits == null -> "旧版目标主机未提供可信图片限制，请升级插件或改用文件上传"
            imageLimits.mediaTypes.isEmpty() -> "当前模型不支持图片，请改用文件上传"
            else -> null
        }
    }
}

private fun DshHomeUiState.validateVisualImage(
    image: PendingImageUi,
    existingImages: List<PendingImageUi> = pendingImages,
): String? {
    visualAvailabilityError()?.let { return it }
    val policy = imageIntake.takeIf { imageIntakeStatus == DshImageIntakeStatus.SUPPORTED }
    if (policy != null && image.policyFingerprint != policy.policyFingerprint) {
        return "图片策略已变化，请重新处理图片"
    }
    val limits = currentVisualLimits()
    val maxBytes = limits?.maxImageBytes ?: DEFAULT_SELECTED_IMAGE_MAX_BYTES
    val mediaTypes = when {
        policy != null -> policy.acceptedMediaTypes
        limits != null -> limits.mediaTypes
        else -> emptySet()
    }
    if (image.bytes.isEmpty() || image.bytes.size > maxBytes) return "图片超过目标主机允许的大小"
    if (image.mediaType !in mediaTypes) return "目标主机不支持这种图片格式"
    val width = image.width ?: return "图片草稿需要重新处理"
    val height = image.height ?: return "图片草稿需要重新处理"
    if (limits != null && (width > limits.maxImageDimension || height > limits.maxImageDimension || width.toLong() * height > limits.maxImagePixels)) {
        return "图片尺寸超过目标主机限制"
    }
    if (limits != null) {
        if (existingImages.size >= limits.maxImagesPerMessage) return "图片数量超过目标主机限制"
        if (existingImages.sumOf { it.bytes.size } + image.bytes.size > limits.maxMessageImageBytes) {
            return "本条消息的图片总大小超过目标主机限制"
        }
    }
    return null
}

internal fun DshHomeUiState.validatePendingVisualImagesForSend(): String? {
    if (pendingImages.isEmpty()) return null
    visualAvailabilityError()?.let { return it }
    val limits = currentVisualLimits()
    if (limits != null && pendingImages.size > limits.maxImagesPerMessage) return "图片数量超过目标主机限制"
    if (limits != null && pendingImages.sumOf { it.bytes.size } > limits.maxMessageImageBytes) {
        return "本条消息的图片总大小超过目标主机限制"
    }
    for (image in pendingImages) {
        validateVisualImage(image, existingImages = emptyList())?.let { return it }
    }
    return null
}

data class DshPlanProjectionUi(
    val available: Boolean = false,
    val active: Boolean = false,
    val pending: Boolean = false,
) {
    val effectiveActive: Boolean get() = if (pending) !active else active
}

data class DshGoalProjectionUi(
    val available: Boolean = false,
    val id: String? = null,
    val revision: Int? = null,
    val objective: String? = null,
    val phase: String? = null,
    val roundsStarted: Int = 0,
    val maxGoalRounds: Int? = null,
)

internal fun DshGoalProjectionUi.shouldShowGoalDock(): Boolean = available && id != null && !objective.isNullOrBlank() && phase != "complete"

@Immutable
data class PendingFileUi(
    val transferId: String,
    val displayName: String,
    val totalBytes: Long,
    val progressPercent: Int,
    val state: DshFileUploadState,
    val handling: AttachmentHandling?,
    val serverPath: String?,
    val genericPrompt: String?,
    val errorMessage: String?,
)

private const val GENERIC_ATTACHMENT_COPY_HINT =
    "该格式当前不能直接解析。请先将它复制到项目中合适的可见位置，\n再按用户要求处理，并在回复中说明复制后的路径。"

/** Pure composer seam: completed files become project-visible references only when the user sends. */
internal fun attachmentPromptText(userText: String, files: List<PendingFileUi>): String = buildList {
    userText.trim().takeIf { it.isNotBlank() }?.let(::add)
    files.forEach { file ->
        val path = file.serverPath ?: return@forEach
        val reference = "附件：@$path"
        if (file.handling == AttachmentHandling.GENERIC) {
            add(
                "$reference\n" + (file.genericPrompt ?: GENERIC_ATTACHMENT_COPY_HINT),
            )
        } else {
            add(reference)
        }
    }
}.joinToString(separator = "\n\n")

private fun DshFileUpload.toPendingFileUi() = PendingFileUi(
    transferId = transferId,
    displayName = displayName,
    totalBytes = totalBytes,
    progressPercent = progressPercent,
    state = state,
    handling = handling,
    serverPath = serverPath,
    genericPrompt = genericPrompt,
    errorMessage = errorMessage,
)

data class DshContextPressureUi(
    val pressureTokens: Long? = null,
    val projectedTokens: Long? = null,
    val contextWindow: Long? = null,
)

data class DshSessionStatsUi(
    val turns: Long = 0,
    val steps: Long = 0,
    val llmMs: Long = 0,
    val toolMs: Long = 0,
)

data class DshRunningTurnUi(
    val turn: Long,
    val startedAtMillis: Long?,
)

data class SessionProjectionUi(
    val plan: DshPlanProjectionUi = DshPlanProjectionUi(),
    val goal: DshGoalProjectionUi = DshGoalProjectionUi(),
    val contextPressure: DshContextPressureUi? = null,
    val sessionStats: DshSessionStatsUi? = null,
    val todos: List<ConversationTodoItem> = emptyList(),
    val permissionPreset: String? = null,
    val permissionOptions: List<String> = emptyList(),
    /** Transient turn state reconstructed from ordered server events, never a transcript row. */
    val runningTurn: DshRunningTurnUi? = null,
)

data class DirectoryBrowserUi(
    val visible: Boolean = false,
    val loading: Boolean = false,
    val path: String = "",
    val home: String = "",
    val crumbs: List<DshDirectoryEntry> = emptyList(),
    val entries: List<DshDirectoryEntry> = emptyList(),
    val truncated: Boolean = false,
    val error: String? = null,
)

data class DshSearchResultUi(
    val ref: DshSessionRef,
    val title: String,
    val snippet: String,
    val projectTitle: String?,
    val archived: Boolean,
)

data class DshHomeUiState(
    val hosts: List<Host> = emptyList(),
    val activeHostIds: Set<Long> = emptySet(),
    val terminalSummariesByHost: Map<Long, List<TerminalInstanceSummary>> = emptyMap(),
    val expandedTerminalHostIds: Set<Long> = emptySet(),
    val diagnostics: Map<Long, Map<HostDiagnosticKind, HostDiagnosticEntity>> = emptyMap(),
    val sessionSyncPlugins: Map<HostId, SessionSyncPluginStatus> = emptyMap(),
    val runningDiagnostics: Set<Pair<Long, HostDiagnosticKind>> = emptySet(),
    val selectedHostDetailId: Long? = null,
    val hostFingerprints: Map<Long, String> = emptyMap(),
    val runtimes: Map<HostId, NativeHostRuntimeSnapshot> = emptyMap(),
    val hostData: Map<HostId, HostProjectData> = emptyMap(),
    val selectedHostId: HostId? = null,
    val projectTree: SessionTreeProjection? = null,
    val expandedProjectKey: String? = null,
    val expandedSessionProjectKey: String? = null,
    val sortMode: SessionTreeSort = SessionTreeSort.RECENT,
    val includeArchived: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<DshSearchResultUi> = emptyList(),
    val isSearchLoading: Boolean = false,
    val searchFromLocalCache: Boolean = false,
    val searchError: String? = null,
    val selectedSession: DshSessionRef? = null,
    val selectedSessionTitle: String = "",
    val subagentParent: DshSessionRef? = null,
    val subagentMode: DshSubagentMode? = null,
    val conversation: List<ConversationItem> = emptyList(),
    val conversationTranslations: Map<String, ConversationTranslationUi> = emptyMap(),
    val hasMoreHistory: Boolean = false,
    val modelOptions: List<DshModelOption> = emptyList(),
    val selectedModel: DshModelSelection? = null,
    val isModelLoading: Boolean = false,
    val isModelSelecting: Boolean = false,
    val isModelSelectionWaitingLong: Boolean = false,
    val modelError: String? = null,
    val modelRetrySelection: DshModelSelection? = null,
    val creatingSessionWorkspaces: Set<DshWorkspaceRef> = emptySet(),
    val agentPresets: List<DshAgentPreset> = emptyList(),
    val selectedAgentPreset: String? = null,
    val permissionPreset: String = "workspace-write",
    val isPermissionSelecting: Boolean = false,
    val pending: List<PendingInteraction> = emptyList(),
    val respondingInteractionRefs: Set<HostRpcRef> = emptySet(),
    val queuedItems: List<DshQueuedItem> = emptyList(),
    val prompt: String = "",
    val pendingImages: List<PendingImageUi> = emptyList(),
    val pendingFiles: List<PendingFileUi> = emptyList(),
    val attachmentThumbnails: Map<String, ByteArray> = emptyMap(),
    val imageLimits: DshImageLimitsUi? = null,
    /** Optional newer Host policy; [imageIntakeStatus] controls whether legacy fallback is valid. */
    val imageIntake: DshImageIntakeUi? = null,
    val imageIntakeStatus: DshImageIntakeStatus = DshImageIntakeStatus.LOADING,
    /** Runtime generation for which [imageIntakeStatus] was resolved. */
    val imageIntakeGeneration: Long? = null,
    val sessionProjection: SessionProjectionUi = SessionProjectionUi(),
    val isPlanCommandSending: Boolean = false,
    val isGoalMutationSending: Boolean = false,
    val scrollToLatestRequest: Long = 0,
    val imageViewer: ImageViewerUi? = null,
    val promptMode: String = "queue",
    val directoryBrowser: DirectoryBrowserUi = DirectoryBrowserUi(),
    val isLoading: Boolean = true,
    val isHistoryLoading: Boolean = false,
    val error: String? = null,
)

data class HomeNavigationUiState(
    val selectedSession: DshSessionRef? = null,
    val selectedHostDetailId: Long? = null,
    val directoryBrowser: DirectoryBrowserUi = DirectoryBrowserUi(),
    val error: String? = null,
)

data class SessionTreeUiState(
    val sessionSyncPlugins: Map<HostId, SessionSyncPluginStatus> = emptyMap(),
    val hosts: List<Host> = emptyList(),
    val runtimes: Map<HostId, NativeHostRuntimeSnapshot> = emptyMap(),
    val hostData: Map<HostId, HostProjectData> = emptyMap(),
    val selectedHostId: HostId? = null,
    val projectTree: SessionTreeProjection? = null,
    val sortMode: SessionTreeSort = SessionTreeSort.RECENT,
    val includeArchived: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<DshSearchResultUi> = emptyList(),
    val isSearchLoading: Boolean = false,
    val searchFromLocalCache: Boolean = false,
    val searchError: String? = null,
    val creatingSessionWorkspaces: Set<DshWorkspaceRef> = emptySet(),
    val pendingInteractionKinds: Map<DshSessionRef, PendingInteractionKind> = emptyMap(),
)

data class ConversationUiState(
    val sessionSyncPlugins: Map<HostId, SessionSyncPluginStatus> = emptyMap(),
    val hosts: List<Host> = emptyList(),
    val runtimes: Map<HostId, NativeHostRuntimeSnapshot> = emptyMap(),
    val hostData: Map<HostId, HostProjectData> = emptyMap(),
    val selectedSession: DshSessionRef? = null,
    val selectedSessionTitle: String = "",
    val subagentParent: DshSessionRef? = null,
    val conversation: List<ConversationItem> = emptyList(),
    val conversationTranslations: Map<String, ConversationTranslationUi> = emptyMap(),
    val hasMoreHistory: Boolean = false,
    val modelOptions: List<DshModelOption> = emptyList(),
    val selectedModel: DshModelSelection? = null,
    val isModelLoading: Boolean = false,
    val isModelSelecting: Boolean = false,
    val isModelSelectionWaitingLong: Boolean = false,
    val modelError: String? = null,
    val agentPresets: List<DshAgentPreset> = emptyList(),
    val selectedAgentPreset: String? = null,
    val permissionPreset: String = "workspace-write",
    val isPermissionSelecting: Boolean = false,
    val pending: List<PendingInteraction> = emptyList(),
    val respondingInteractionRefs: Set<HostRpcRef> = emptySet(),
    val queuedItems: List<DshQueuedItem> = emptyList(),
    val prompt: String = "",
    val pendingImages: List<PendingImageUi> = emptyList(),
    val pendingFiles: List<PendingFileUi> = emptyList(),
    val attachmentThumbnails: Map<String, ByteArray> = emptyMap(),
    val imageLimits: DshImageLimitsUi? = null,
    val imageIntake: DshImageIntakeUi? = null,
    val imageIntakeStatus: DshImageIntakeStatus = DshImageIntakeStatus.LOADING,
    val sessionProjection: SessionProjectionUi = SessionProjectionUi(),
    val isPlanCommandSending: Boolean = false,
    val isGoalMutationSending: Boolean = false,
    val scrollToLatestRequest: Long = 0,
    val imageViewer: ImageViewerUi? = null,
    val promptMode: String = "queue",
    val isHistoryLoading: Boolean = false,
)

data class TerminalSummaryUiState(
    val hosts: List<Host> = emptyList(),
    val terminalSummariesByHost: Map<Long, List<TerminalInstanceSummary>> = emptyMap(),
    val expandedTerminalHostIds: Set<Long> = emptySet(),
)

internal fun DshHomeUiState.toNavigationUiState() = HomeNavigationUiState(
    selectedSession = selectedSession,
    selectedHostDetailId = selectedHostDetailId,
    directoryBrowser = directoryBrowser,
    error = error,
)

internal fun DshHomeUiState.toSessionTreeUiState() = SessionTreeUiState(
    sessionSyncPlugins = sessionSyncPlugins,
    hosts = hosts,
    runtimes = runtimes,
    hostData = hostData,
    selectedHostId = selectedHostId,
    projectTree = projectTree,
    sortMode = sortMode,
    includeArchived = includeArchived,
    searchQuery = searchQuery,
    searchResults = searchResults,
    isSearchLoading = isSearchLoading,
    searchFromLocalCache = searchFromLocalCache,
    searchError = searchError,
    creatingSessionWorkspaces = creatingSessionWorkspaces,
    pendingInteractionKinds = buildMap {
        pending.forEach { interaction -> putIfAbsent(interaction.session, interaction.kind) }
    },
)

internal fun DshHomeUiState.toConversationUiState() = ConversationUiState(
    sessionSyncPlugins = sessionSyncPlugins,
    hosts = hosts,
    runtimes = runtimes,
    hostData = hostData,
    selectedSession = selectedSession,
    selectedSessionTitle = selectedSessionTitle,
    subagentParent = subagentParent,
    conversation = conversation,
    conversationTranslations = conversationTranslations,
    hasMoreHistory = hasMoreHistory,
    modelOptions = modelOptions,
    selectedModel = selectedModel,
    isModelLoading = isModelLoading,
    isModelSelecting = isModelSelecting,
    isModelSelectionWaitingLong = isModelSelectionWaitingLong,
    modelError = modelError,
    agentPresets = agentPresets,
    selectedAgentPreset = selectedAgentPreset,
    permissionPreset = permissionPreset,
    isPermissionSelecting = isPermissionSelecting,
    pending = pending,
    respondingInteractionRefs = respondingInteractionRefs,
    queuedItems = queuedItems,
    prompt = prompt,
    pendingImages = pendingImages,
    pendingFiles = pendingFiles,
    attachmentThumbnails = attachmentThumbnails,
    imageLimits = imageLimits,
    imageIntake = imageIntake,
    imageIntakeStatus = imageIntakeStatus,
    sessionProjection = sessionProjection,
    isPlanCommandSending = isPlanCommandSending,
    isGoalMutationSending = isGoalMutationSending,
    scrollToLatestRequest = scrollToLatestRequest,
    imageViewer = imageViewer,
    promptMode = promptMode,
    isHistoryLoading = isHistoryLoading,
)

internal fun DshHomeUiState.toTerminalSummaryUiState() = TerminalSummaryUiState(
    hosts = hosts,
    terminalSummariesByHost = terminalSummariesByHost,
    expandedTerminalHostIds = expandedTerminalHostIds,
)

internal fun reconcileRespondingInteractionRefs(
    current: Set<HostRpcRef>,
    pending: Collection<PendingInteraction>,
): Set<HostRpcRef> = current.intersect(pending.mapTo(mutableSetOf()) { it.ref })

/** Mirrors the Host/Web model picker: a different route starts from the target model's default. */
internal fun selectionForModelChange(
    current: DshModelSelection?,
    target: DshModelOption,
): DshModelSelection {
    val sameRoute = current?.provider == target.provider && current.model == target.model
    val effort = if (sameRoute) {
        current.reasoningEffort ?: target.defaultReasoningEffort
    } else {
        target.defaultReasoningEffort
    }
    return DshModelSelection(target.provider, target.model, effort)
}

internal fun isConfirmedModelSelection(
    requested: DshModelSelection,
    returned: DshModelSelection,
): Boolean = returned.provider == requested.provider &&
    returned.model == requested.model &&
    (requested.reasoningEffort == null || returned.reasoningEffort == requested.reasoningEffort)

internal fun NativeHostRuntimeSnapshot.defaultModelSelection(): DshModelSelection? {
    val provider = description?.provider?.takeIf(String::isNotBlank) ?: return null
    val model = description.model?.takeIf(String::isNotBlank) ?: return null
    return DshModelSelection(provider, model, null)
}

/** Uses the session-list projection so an existing conversation never flashes the Host default. */
internal fun DshSessionSummary.projectedModelSelection(): DshModelSelection? = runCatching {
    val timeline = JSONObject(rawJson)
        .optJSONObject("projections")
        ?.optJSONObject("values")
        ?.optJSONObject("contextTimeline")
        ?: return@runCatching null
    val provider = timeline.optString("provider").takeIf(String::isNotBlank) ?: return@runCatching null
    val model = timeline.optString("model").takeIf(String::isNotBlank) ?: return@runCatching null
    DshModelSelection(provider, model, null)
}.getOrNull()

internal fun shouldLoadInitialSessionHistory(blank: Boolean, hasRetainedHistory: Boolean): Boolean = !blank || hasRetainedHistory

internal fun restoredDraftText(
    currentText: String,
    cachedText: String,
    requestedAtRevision: Long,
    currentRevision: Long,
): String = if (requestedAtRevision == currentRevision) cachedText else currentText

internal fun reconcileTerminalHostExpansion(expanded: Set<Long>, hostsWithTerminals: Set<Long>): Set<Long> = expanded.intersect(hostsWithTerminals)

internal fun toggleTerminalHostExpansion(expanded: Set<Long>, hostId: Long): Set<Long> = if (hostId in expanded) expanded - hostId else expanded + hostId

@HiltViewModel
class DshHomeViewModel @Inject constructor(
    private val hostRepository: HostRepository,
    private val runtimes: HostRuntimeRegistry,
    private val cache: DshSessionCacheRepository,
    private val fileTransfers: DshFileTransferRepository,
    private val fileBrowserCoordinator: DshFileBrowserCoordinator,
    private val fileBrowserPersistence: DshFileBrowserPersistence,
    private val localFileBrowser: AndroidSafFileBrowser,
    private val notificationRouter: DshNotificationRouter,
    private val sessionSync: SessionSyncCoordinator,
    private val hostDiagnostics: HostDiagnostics,
    private val diagnosticRepository: HostDiagnosticRepository,
    private val dispatchers: CoroutineDispatchers,
    private val diagnosticLog: SafeDiagnosticLog,
    private val terminalManagerAccess: TerminalManagerAccess,
) : ViewModel() {
    private data class RetainedSessionUi(
        val imageLimits: DshImageLimitsUi?,
        val imageIntake: DshImageIntakeUi?,
        val projection: SessionProjectionUi,
    )

    private val toolDetails = com.dsh.t.remote.dsh.DshToolDetailsController(
        runtimes::toolDetails,
        cache.toolDetailsCache(),
        dispatchers.io,
        viewModelScope,
    )
    val toolDetailsStates = toolDetails.states

    suspend fun readCachedTextBody(
        session: DshSessionRef,
        body: com.dsh.t.remote.model.DshCachedTextBody,
        index: Int,
    ): String = withContext(dispatchers.io) {
        com.dsh.t.remote.dsh.readCachedBodyChunk(cache.textBodyStore(), session, body, index, runtimes::toolDetails)
    }

    fun loadToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.load(key)
    }
    fun retryToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.retry(key)
    }

    fun nextToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.loadMore(key)
    }
    fun previousToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.loadPrevious(key)
    }
    fun cancelToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.cancel(key)
    }
    fun releaseToolDetails(key: com.dsh.t.remote.dsh.DshToolDetailsKey) {
        toolDetails.release(key)
    }

    override fun onCleared() {
        historyFirstFrameMeasurements.clear()
        activeHistoryFirstFrameKeys.clear()
        cacheWriters.values.forEach(DshHostCacheWriteScheduler::close)
        cacheWriters.clear()
        toolDetails.close()
        super.onCleared()
    }

    private val promptModes = mutableMapOf<DshSessionRef, String>()
    private val _uiState = MutableStateFlow(DshHomeUiState())
    val uiState: StateFlow<DshHomeUiState> = _uiState.asStateFlow()
    val navigationUiState: StateFlow<HomeNavigationUiState> = _uiState
        .map(DshHomeUiState::toNavigationUiState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DshHomeUiState().toNavigationUiState())
    val sessionTreeUiState: StateFlow<SessionTreeUiState> = _uiState
        .map(DshHomeUiState::toSessionTreeUiState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DshHomeUiState().toSessionTreeUiState())
    val conversationUiState: StateFlow<ConversationUiState> = _uiState
        .map(DshHomeUiState::toConversationUiState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DshHomeUiState().toConversationUiState())
    val terminalSummaryUiState: StateFlow<TerminalSummaryUiState> = _uiState
        .map(DshHomeUiState::toTerminalSummaryUiState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DshHomeUiState().toTerminalSummaryUiState())

    private val history = mutableMapOf<DshSessionRef, ConversationHistoryAccumulator>()

    /** Cursorless official assistant output, intentionally separate from durable [history]. */
    private val assistantStreamPresentation = AssistantStreamPresentationSlot()
    private val historyPreviews = mutableMapOf<DshSessionRef, ConversationHistoryAccumulator>()
    private val historyPrewarmJobs = mutableMapOf<HostId, Job>()
    private val retainedSessionUi = mutableMapOf<DshSessionRef, RetainedSessionUi>()
    private val retainedModels = mutableMapOf<DshSessionRef, Pair<List<DshModelOption>, DshModelSelection?>>()
    private val retainedAgentPresets = mutableMapOf<HostId, List<DshAgentPreset>>()
    private val imagePolicyRequests = mutableMapOf<DshSessionRef, Long>()
    private var imagePolicyRequestCounter = 0L
    private val optimisticUserMessages = mutableMapOf<DshSessionRef, MutableList<OptimisticUserMessage>>()
    private val requestedConnections = mutableSetOf<Long>()
    private var terminalObservation: Job? = null
    private var terminalStatusObservation: Job? = null
    private var historyJob: Job? = null
    private var historyLoadEpoch = 0L
    private data class HistoryFirstFrameKey(
        val ref: DshSessionRef,
        val loadEpoch: Long,
    )

    private data class HistoryFirstFrameMeasurement(
        val openedAtNanos: Long,
        val previewPublished: AtomicBoolean = AtomicBoolean(false),
        val firstReadableDrawRecorded: AtomicBoolean = AtomicBoolean(false),
        val firstReadableDrawn: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    // A draw callback must never depend on a loading flag or cache marker. This latch records
    // only the first real user/assistant message body that Compose has drawn.
    private val historyFirstFrameMeasurements = ConcurrentHashMap<HistoryFirstFrameKey, HistoryFirstFrameMeasurement>()
    private val activeHistoryFirstFrameKeys = ConcurrentHashMap<DshSessionRef, HistoryFirstFrameKey>()
    private val historyRefreshes = HistoryRefreshCoalescer(viewModelScope, ::refreshHistoryAfterAppliedUpdate)
    private var modelJob: Job? = null
    private var modelSelectionWaitJob: Job? = null
    private var searchJob: Job? = null
    private var draftJob: Job? = null
    private val draftInputRevisions = mutableMapOf<DshSessionRef, Long>()
    private var fileUploadJob: Job? = null
    private var liveHistoryCacheJob: Job? = null
    private val deltaSyncJobs = mutableMapOf<DshSessionRef, Job>()
    private val pendingLiveEvents = mutableMapOf<DshSessionRef, MutableMap<Long, NativeSessionEvent>>()
    private val historyCacheMutex = Mutex()
    private val historyDeltaMutex = Mutex()

    private val hostFingerprintMutex = Mutex()
    private var optimisticMessageCounter = 0L
    private var selectedRuntimeGeneration: Pair<DshSessionRef, Long>? = null
    private var userSelectedHost = false
    private val translationDescriptions = mutableMapOf<Pair<HostId, Long>, com.dsh.t.remote.model.DshThinkingTranslationDescription?>()
    private val runtimeDiagnosticSignatures = mutableMapOf<HostId, String>()
    private val blankCleanupJobs = mutableMapOf<DshWorkspaceRef, Job>()
    private val blanksPendingArchiveProjection = mutableSetOf<DshSessionRef>()
    private val blankCleanupGenerations = mutableMapOf<HostId, Long>()
    private val hostConnectionPermits = Semaphore(HOST_CONNECTION_CONCURRENCY)
    private val cacheWriters = mutableMapOf<HostId, DshHostCacheWriteScheduler>()
    private var observedHostIds: Set<HostId>? = null

    init {
        sessionSync.start()
        viewModelScope.launch {
            sessionSync.pluginStatuses.collect { statuses ->
                val before = _uiState.value
                val selected = before.selectedSession
                val becameLegacy = selected != null &&
                    statuses[selected.hostId]?.phase.usesLegacyVisibleSync() &&
                    !before.sessionSyncPlugins[selected.hostId]?.phase.usesLegacyVisibleSync()
                _uiState.update { it.copy(sessionSyncPlugins = statuses) }
                if (becameLegacy) loadHistory(selected, reset = false, showLoading = false)
            }
        }
        viewModelScope.launch {
            diagnosticRepository.observeAll().collect { rows ->
                val mapped = rows.groupBy { it.hostId }.mapValues { (_, hostRows) ->
                    hostRows.mapNotNull { row ->
                        runCatching { HostDiagnosticKind.valueOf(row.kind) }.getOrNull()?.let { it to row }
                    }.toMap()
                }
                _uiState.update { it.copy(diagnostics = mapped) }
            }
        }
        viewModelScope.launch {
            notificationRouter.route.collect { route ->
                if (route != null) {
                    notificationRouter.consume(route.token)
                    selectSession(route.session)
                }
            }
        }
        viewModelScope.launch {
            // Restore the persisted Host before observing Room. Otherwise a fast initial Host
            // emission can start the wrong SSH connection first and delay the selected Host.
            runCatching { cache.getUiSnapshot() }.getOrNull()?.let { saved ->
                userSelectedHost = !saved.selectedHostId.isNullOrBlank()
                _uiState.update { state ->
                    state.copy(
                        selectedHostId = saved.selectedHostId?.takeIf { it.isNotBlank() }?.let(::HostId),
                        expandedProjectKey = saved.expandedWorkspaceId?.let { workspaceId ->
                            saved.expandedHostId?.let { hostId -> "workspace:$hostId:$workspaceId" }
                        },
                        sortMode = if (saved.sortMode == DshSortMode.MANUAL) SessionTreeSort.MANUAL else SessionTreeSort.RECENT,
                    ).withProjectTree()
                }
            }
            hostRepository.observeHosts().collect { hosts ->
                val hostIds = hosts.mapTo(mutableSetOf()) { HostId(it.id.toString()) }
                observedHostIds = hostIds
                (cacheWriters.keys - hostIds).forEach { hostId ->
                    cacheWriters.remove(hostId)?.close()
                }
                val current = _uiState.value.selectedHostId
                val valid = current?.value?.toLongOrNull()?.let { id -> hosts.any { it.id == id } } == true
                val selected = if (valid) current else hosts.firstOrNull()?.let { HostId(it.id.toString()) }
                _uiState.update { it.copy(hosts = hosts, selectedHostId = selected, isLoading = false).withProjectTree() }
                selected?.let(::loadCachedHost)
                if (terminalManagerAccess.current != null) {
                    selected?.let(runtimes::markPriority)
                    connectAllHosts(hosts)
                }
            }
        }
        viewModelScope.launch {
            runtimes.sessionEvents.collect(::applySessionEvent)
        }
        viewModelScope.launch {
            runtimes.assistantStreamEvents.collect(::applyAssistantStreamEvent)
        }
        viewModelScope.launch {
            sessionSync.appliedUpdates.collect(::applyAppliedSessionUpdate)
        }
        viewModelScope.launch {
            runtimes.sessionWatermarks.collect(::applySessionWatermark)
        }
        viewModelScope.launch {
            runtimes.snapshot.collect { aggregate ->
                aggregate.hosts.forEach { (hostId, runtime) ->
                    val signature = listOf(
                        runtime.phase.name,
                        runtime.generation,
                        runtime.dshVersion.orEmpty(),
                        runtime.workspaces.size,
                        runtime.sessions.size,
                        runtime.pending.size,
                        runtime.queuedItems.values.sumOf(List<DshQueuedItem>::size),
                        runtime.error != null,
                    ).joinToString("|")
                    if (runtimeDiagnosticSignatures.put(hostId, signature) != signature) {
                        diagnosticLog.record(
                            category = "runtime",
                            operation = "host_state",
                            outcome = runtime.phase.name.lowercase(),
                            hostId = hostId.value,
                            generation = runtime.generation,
                            count = runtime.sessions.size,
                            errorClass = if (runtime.error == null) null else "RuntimeError",
                        )
                    }
                }
                val selected = _uiState.value.selectedSession
                val selectedRuntime = selected?.let { aggregate.hosts[it.hostId] }
                val liveData = aggregate.hosts.mapNotNull { (hostId, runtime) ->
                    if (runtime.workspaces.isEmpty() && runtime.sessions.isEmpty()) {
                        null
                    } else {
                        hostId to HostProjectData(runtime.workspaces, runtime.sessions, runtime.archivedSessionIds)
                    }
                }.toMap()
                val previousHostData = _uiState.value.hostData
                val changedLiveData = liveData.filter { (hostId, data) -> previousHostData[hostId] != data }
                val authoritativeBlankCleanupData = liveData.filter { (hostId, data) ->
                    val runtime = aggregate.hosts[hostId]
                    runtime?.phase == HostConnectionPhase.ONLINE &&
                        runtime.generation > 0L &&
                        shouldScheduleAuthoritativeBlankCleanup(
                            dataChanged = previousHostData[hostId] != data,
                            lastProcessedGeneration = blankCleanupGenerations[hostId],
                            currentGeneration = runtime.generation,
                        )
                }
                _uiState.update { state ->
                    val onlineFirst = aggregate.hosts.values.firstOrNull { it.phase == HostConnectionPhase.ONLINE }?.hostId
                    val activeInteractions = aggregate.hosts.values.flatMap { it.pending }
                    val chosen = if (!userSelectedHost && onlineFirst != null) {
                        onlineFirst
                    } else {
                        state.selectedHostId ?: onlineFirst ?: state.hosts.firstOrNull()?.let { HostId(it.id.toString()) }
                    }
                    val updated = state.copy(
                        runtimes = aggregate.hosts,
                        hostData = state.hostData + changedLiveData,
                        selectedHostId = chosen,
                        pending = activeInteractions,
                        respondingInteractionRefs = reconcileRespondingInteractionRefs(
                            state.respondingInteractionRefs,
                            activeInteractions,
                        ),
                        queuedItems = selected?.let { ref ->
                            aggregate.hosts[ref.hostId]?.queuedItems?.get(ref)
                        }.orEmpty(),
                    )
                    if (chosen != state.selectedHostId || changedLiveData.isNotEmpty()) {
                        updated.withProjectTree()
                    } else {
                        updated
                    }
                }
                changedLiveData.forEach { (hostId, data) ->
                    cacheHost(hostId, data)
                    prewarmHistoryPreviews(hostId, data)
                }
                authoritativeBlankCleanupData.forEach { (hostId, data) ->
                    blankCleanupGenerations[hostId] = aggregate.hosts.getValue(hostId).generation
                    scheduleRedundantBlankCleanup(hostId, data)
                }
                if (
                    selected != null &&
                    selectedRuntime?.phase == HostConnectionPhase.ONLINE &&
                    selectedRuntime.generation > 0 &&
                    selectedRuntimeGeneration != (selected to selectedRuntime.generation)
                ) {
                    selectedRuntimeGeneration = selected to selectedRuntime.generation
                    assistantStreamPresentation.clear()
                    _uiState.update { current ->
                        if (current.selectedSession == selected) {
                            current.copy(
                                conversation = conversationWithOptimistic(selected),
                                imageIntake = null,
                                imageIntakeStatus = DshImageIntakeStatus.LOADING,
                                imageIntakeGeneration = null,
                            )
                        } else {
                            current
                        }
                    }
                    // A cached conversation may open before this Host is online. Retry the
                    // read once for its online generation, not for every directory update.
                    if (!_uiState.value.isModelSelecting) {
                        modelJob?.cancel()
                        _uiState.update { it.copy(isModelLoading = true, modelError = null) }
                        modelJob = loadModels(selected)
                    }
                    loadImageIntake(selected, loadStoredDraft = false)
                    loadHistory(selected, reset = false, showLoading = false)
                }
            }
        }
        viewModelScope.launch {
            uiState.map { state ->
                val session = state.selectedSession
                ConversationTranslationBatch(
                    session = session,
                    generation = session?.let { state.runtimes[it.hostId]?.generation } ?: 0L,
                    candidates = state.conversation.mapIndexedNotNull { index, item ->
                        val source = when (item) {
                            is ConversationItem.Reasoning -> item.text.takeIf { item.bodyParts.isEmpty() }
                            is ConversationItem.ToolCall -> item.summary
                            else -> null
                        } ?: return@mapIndexedNotNull null
                        if (!ThinkingTranslationSegmenter.shouldTranslate(source)) return@mapIndexedNotNull null
                        ConversationTranslationCandidate(item.key, source, item.seq, index)
                    },
                )
            }.distinctUntilChanged().collectLatest { batch ->
                delay(350)
                translateConversationBatch(batch)
            }
        }
    }

    fun setTerminalManager(manager: TerminalManager) {
        terminalManagerAccess.attach(manager)
        sessionSync.attachTerminalManager(manager)
        _uiState.value.selectedHostId?.let(runtimes::markPriority)
        terminalObservation?.cancel()
        terminalObservation = viewModelScope.launch {
            manager.bridgesFlow.collectLatest { bridges ->
                publishTerminalState(bridges)
                coroutineScope {
                    bridges.filter(TerminalBridge::isInteractiveTerminal).forEach { bridge ->
                        launch {
                            bridge.progressState.drop(1).collect {
                                publishTerminalState(manager.bridgesFlow.value)
                            }
                        }
                    }
                }
            }
        }
        terminalStatusObservation?.cancel()
        terminalStatusObservation = viewModelScope.launch {
            manager.hostStatusChangedFlow.collect {
                publishTerminalState(manager.bridgesFlow.value)
                val selectedHostId = _uiState.value.selectedHostDetailId
                if (selectedHostId != null) refreshHostFingerprint(selectedHostId)
            }
        }
    }

    private fun publishTerminalState(bridges: List<TerminalBridge>) {
        val groupedTerminals = terminalManagerAccess.summaries(bridges)
        val activeIds = bridges.filter { bridge ->
            when (val transport = bridge.transport) {
                is SSH -> transport.isDshAuthenticated()
                else -> transport?.isConnected() == true
            }
        }.mapTo(mutableSetOf()) { it.host.id }
        _uiState.update { state ->
            state.copy(
                activeHostIds = activeIds,
                terminalSummariesByHost = groupedTerminals,
                expandedTerminalHostIds = reconcileTerminalHostExpansion(
                    state.expandedTerminalHostIds,
                    groupedTerminals.keys,
                ),
            )
        }
        activeIds.forEach { databaseId ->
            val phase = _uiState.value.runtimes[HostId(databaseId.toString())]?.phase
            if (phase == null || phase == HostConnectionPhase.DISCONNECTED || phase == HostConnectionPhase.ERROR) {
                _uiState.value.hosts.firstOrNull { it.id == databaseId }?.let(runtimes::connect)
            }
        }
    }

    fun toggleTerminalHost(hostId: Long) {
        _uiState.update { state ->
            state.copy(
                expandedTerminalHostIds = toggleTerminalHostExpansion(
                    state.expandedTerminalHostIds,
                    hostId,
                ),
            )
        }
    }

    fun expandTerminalHost(hostId: Long) {
        _uiState.update { state ->
            state.copy(expandedTerminalHostIds = state.expandedTerminalHostIds + hostId)
        }
    }

    suspend fun createTerminal(hostId: Long): TerminalInstanceId? = withContext(dispatchers.io) {
        terminalManagerAccess.current?.openAdditionalConnectionForHostId(hostId)?.terminalInstanceId
    }

    fun reconnectTerminal(id: TerminalInstanceId) {
        terminalManagerAccess.reconnect(id)
    }

    fun closeTerminal(id: TerminalInstanceId) {
        terminalManagerAccess.close(id)
    }

    fun openHostDetail(hostId: Long) {
        _uiState.update { it.copy(selectedHostDetailId = hostId) }
        viewModelScope.launch { refreshHostFingerprint(hostId) }
    }

    private suspend fun refreshHostFingerprint(hostId: Long) {
        hostFingerprintMutex.withLock {
            val fingerprint = withContext(dispatchers.io) {
                runCatching {
                    hostRepository.getKnownHostsForHost(hostId).firstOrNull()?.let { known ->
                        "${known.hostKeyAlgo} ${KeyFingerprint.createSHA256Fingerprint(known.hostKey)}"
                    }.orEmpty()
                }.getOrDefault("")
            }
            _uiState.update { state ->
                state.copy(hostFingerprints = state.hostFingerprints + (hostId to fingerprint))
            }
        }
    }

    fun closeHostDetail() {
        _uiState.update { it.copy(selectedHostDetailId = null) }
    }

    fun runDiagnostic(host: Host, kind: HostDiagnosticKind) {
        val manager = terminalManagerAccess.current ?: run {
            _uiState.update { it.copy(error = "Terminal service is not attached") }
            return
        }
        val key = host.id to kind
        if (key in _uiState.value.runningDiagnostics) return
        _uiState.update { it.copy(runningDiagnostics = it.runningDiagnostics + key) }
        viewModelScope.launch(dispatchers.io) {
            try {
                val result = hostDiagnostics.run(kind, host, manager)
                diagnosticRepository.save(
                    hostId = host.id,
                    kind = result.kind,
                    status = result.status,
                    code = result.code,
                    checkedAt = result.checkedAt,
                    durationMs = result.durationMs,
                )
                diagnosticLog.record(
                    category = "runtime",
                    operation = "host_diagnostic",
                    outcome = result.status.name.lowercase(),
                    hostId = host.id.toString(),
                    eventType = "diagnostic/${result.kind.name.lowercase()}",
                    durationMs = result.durationMs,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnosticRepository.save(
                    hostId = host.id,
                    kind = kind,
                    status = com.dsh.t.remote.data.HostDiagnosticStatus.FAILED,
                    code = "diagnostic_failed",
                    checkedAt = System.currentTimeMillis(),
                    durationMs = 0L,
                )
                diagnosticLog.record(
                    category = "runtime",
                    operation = "host_diagnostic",
                    outcome = "failed",
                    hostId = host.id.toString(),
                    eventType = "diagnostic/${kind.name.lowercase()}",
                    errorClass = error.javaClass.simpleName,
                )
            } finally {
                _uiState.update { it.copy(runningDiagnostics = it.runningDiagnostics - key) }
            }
        }
    }

    fun deleteHost(host: Host) {
        terminalManagerAccess.current?.disconnectHost(host.id)
        runtimes.disconnect(HostId(host.id.toString()))
        viewModelScope.launch(dispatchers.io) {
            hostRepository.deleteHost(host)
            _uiState.update { it.copy(selectedHostDetailId = null) }
        }
    }

    fun connectDsh(host: Host) {
        requestedConnections += host.id
        runtimes.connect(host)
    }

    fun installSessionSyncPlugin(host: Host) {
        val hostId = HostId(host.id.toString())
        viewModelScope.launch {
            val result = sessionSync.installPlugin(hostId)
            if (result.isFailure) {
                showError(result.exceptionOrNull()?.message ?: "Session sync plugin installation failed")
            }
        }
    }

    fun retrySelectedHost() {
        val id = _uiState.value.selectedHostId?.value?.toLongOrNull() ?: return
        _uiState.value.hosts.firstOrNull { it.id == id }?.let(::connectDsh)
    }

    fun selectHost(hostId: HostId) {
        userSelectedHost = true
        historyJob?.cancel()
        historyRefreshes.cancelAll()
        cancelDeltaSyncs()
        _uiState.update {
            it.copy(
                selectedHostId = hostId,
                expandedProjectKey = null,
                expandedSessionProjectKey = null,
                selectedSession = null,
                subagentParent = null,
                subagentMode = null,
                conversation = emptyList(),
                conversationTranslations = emptyMap(),
                queuedItems = emptyList(),
                searchQuery = "",
                searchResults = emptyList(),
                error = null,
            ).withProjectTree()
        }
        sessionSync.setConversation(null)
        persistTreeState()
        loadCachedHost(hostId)
        if (terminalManagerAccess.current != null) runtimes.prioritize(hostId)
    }

    fun toggleProject(projectKey: String) {
        _uiState.update { state ->
            state.copy(
                expandedProjectKey = toggleExpandedProject(state.expandedProjectKey, projectKey),
                expandedSessionProjectKey = state.expandedSessionProjectKey.takeIf { it == projectKey },
            ).withProjectTree()
        }
        persistTreeState()
    }

    fun revealAllSessions(projectKey: String) {
        _uiState.update { it.copy(expandedSessionProjectKey = projectKey).withProjectTree() }
    }

    fun setSortMode(sort: SessionTreeSort) {
        _uiState.update { it.copy(sortMode = sort).withProjectTree() }
        persistTreeState()
    }

    fun toggleArchived() {
        _uiState.update { it.copy(includeArchived = !it.includeArchived).withProjectTree() }
    }

    fun setSearchQuery(value: String) {
        _uiState.update {
            it.copy(
                searchQuery = value,
                searchResults = emptyList(),
                searchFromLocalCache = false,
                searchError = null,
            )
        }
        searchJob?.cancel()
        if (value.isBlank()) return
        val hostId = _uiState.value.selectedHostId ?: return
        searchJob = viewModelScope.launch {
            delay(250)
            _uiState.update { it.copy(isSearchLoading = true) }
            when (val result = runtimes.searchSessions(hostId, value.trim())) {
                is DshApiResult.Success -> {
                    val data = _uiState.value.hostData[hostId]
                    val byId = data?.sessions?.associateBy { it.ref.sessionId }.orEmpty()
                    val projectBySession = data?.workspaces.orEmpty().flatMap { workspace ->
                        workspace.sessionRefs.map { it.sessionId to workspace.title }
                    }.toMap()
                    val archived = data?.archivedSessionIds.orEmpty()
                    _uiState.update {
                        it.copy(
                            searchResults = result.value.items.map { item ->
                                val session = byId[item.ref.sessionId]
                                DshSearchResultUi(
                                    item.ref,
                                    session?.let(::sessionTreeTitle) ?: "未命名会话",
                                    item.snippet,
                                    projectBySession[item.ref.sessionId],
                                    item.ref.sessionId in archived,
                                )
                            },
                            isSearchLoading = false,
                            searchFromLocalCache = false,
                            searchError = null,
                        )
                    }
                }

                is DshApiResult.Failure -> {
                    val query = value.trim()
                    val data = _uiState.value.hostData[hostId]
                    val archived = data?.archivedSessionIds.orEmpty()
                    _uiState.update { state ->
                        state.copy(
                            searchResults = data?.sessions.orEmpty().filter { session ->
                                sessionTreeTitle(session).contains(query, true) || session.cwd.orEmpty().contains(query, true)
                            }.map { session ->
                                DshSearchResultUi(
                                    session.ref,
                                    sessionTreeTitle(session),
                                    session.cwd.orEmpty(),
                                    null,
                                    session.ref.sessionId in archived,
                                )
                            },
                            isSearchLoading = false,
                            searchFromLocalCache = true,
                            searchError = result.error.uiMessage(),
                        )
                    }
                }
            }
        }
    }

    fun createSession(project: SessionTreeProject) {
        val workspaceRef = project.ref ?: return showError("未分组会话不能直接新建项目会话")
        val state = _uiState.value
        if (workspaceRef in state.creatingSessionWorkspaces) return
        val data = state.hostData[workspaceRef.hostId] ?: return
        val workspace = data.workspaces.firstOrNull { it.ref == workspaceRef } ?: return
        val reusable = findReusableBlankSession(workspaceRef.hostId, workspace, data.sessions, data.archivedSessionIds)
        _uiState.update { it.copy(expandedProjectKey = project.key).withProjectTree() }
        if (reusable != null) {
            selectSession(reusable)
            return
        }
        val sessionIdsBeforeCreate = data.sessions.mapTo(mutableSetOf()) { it.ref.sessionId }
        _uiState.update { it.copy(creatingSessionWorkspaces = it.creatingSessionWorkspaces + workspaceRef) }
        viewModelScope.launch {
            val startedAt = System.nanoTime()
            val lease = sessionSync.acquireInteractiveRequest(workspaceRef.hostId)
            try {
                when (val result = runtimes.createSession(workspaceRef)) {
                    is DshApiResult.Success -> {
                        diagnosticLog.record(
                            category = "protocol",
                            operation = "session_create",
                            outcome = "success",
                            hostId = workspaceRef.hostId.value,
                            sessionId = result.value.sessionId,
                            durationMs = elapsedMillis(startedAt),
                        )
                        selectSession(result.value, knownBlank = true)
                    }

                    is DshApiResult.Failure -> {
                        diagnosticLog.record(
                            category = "protocol",
                            operation = "session_create",
                            outcome = "failed",
                            hostId = workspaceRef.hostId.value,
                            durationMs = elapsedMillis(startedAt),
                            errorClass = result.error.javaClass.simpleName,
                        )
                        if (result.error is DshApiError.Transport) {
                            runtimes.refresh(workspaceRef.hostId).join()
                            val refreshed = runtimes.snapshot.value.hosts[workspaceRef.hostId]
                            val created = refreshed?.workspaces?.firstOrNull { it.ref == workspaceRef }?.let { currentWorkspace ->
                                findReusableBlankSession(
                                    workspaceRef.hostId,
                                    currentWorkspace,
                                    refreshed.sessions,
                                    refreshed.archivedSessionIds,
                                )?.takeIf { it.sessionId !in sessionIdsBeforeCreate }
                            }
                            if (created != null) {
                                selectSession(created, knownBlank = true)
                            } else {
                                showError("创建结果未确认，请检查项目后再决定是否重试")
                            }
                        } else {
                            showError(result.error.uiMessage())
                        }
                    }
                }
            } finally {
                lease.close()
                _uiState.update {
                    it.copy(creatingSessionWorkspaces = it.creatingSessionWorkspaces - workspaceRef)
                }
            }
        }
    }

    fun selectSession(ref: DshSessionRef, knownBlank: Boolean = false) {
        historyJob?.cancel()
        assistantStreamPresentation.clear()
        val loadEpoch = ++historyLoadEpoch
        beginHistoryFirstFrameMeasurement(ref, loadEpoch)
        cancelDeltaSyncs()
        historyRefreshes.cancelAll()
        modelJob?.cancel()
        modelSelectionWaitJob?.cancel()
        val sessionSummary = _uiState.value.hostData[ref.hostId]?.sessions
            ?.firstOrNull { it.ref == ref }
        val title = sessionSummary?.let(::sessionTreeTitle) ?: "新会话"
        val existingHistory = history[ref]
        val prewarmedHistory = if (existingHistory == null) historyPreviews.remove(ref) else null
        if (prewarmedHistory != null) history[ref] = prewarmedHistory
        val retainedHistory = existingHistory ?: prewarmedHistory
        val hasRetainedHistory = retainedHistory?.isNotEmpty() == true
        val sessionUi = retainedSessionUi[ref]
        val models = retainedModels[ref]
        val initialModel = models?.second ?: sessionSummary?.projectedModelSelection() ?: fallbackModelForHost(ref.hostId)
        val shouldLoadHistory = shouldLoadInitialSessionHistory(
            blank = knownBlank || sessionSummary?.blank == true,
            hasRetainedHistory = hasRetainedHistory,
        )
        _uiState.update {
            it.copy(
                selectedHostId = ref.hostId,
                selectedSession = ref,
                selectedSessionTitle = title,
                subagentParent = null,
                subagentMode = null,
                conversation = if (hasRetainedHistory) conversationWithOptimistic(ref) else emptyList(),
                hasMoreHistory = retainedHistory?.hasMore == true,
                conversationTranslations = emptyMap(),
                modelOptions = models?.first.orEmpty(),
                selectedModel = initialModel,
                isModelLoading = models == null,
                isModelSelecting = false,
                isModelSelectionWaitingLong = false,
                modelError = null,
                modelRetrySelection = null,
                agentPresets = retainedAgentPresets[ref.hostId].orEmpty(),
                selectedAgentPreset = it.hostData[ref.hostId]?.sessions
                    ?.firstOrNull { session -> session.ref == ref }?.agentPreset,
                permissionPreset = sessionUi?.projection?.permissionPreset ?: "workspace-write",
                isPermissionSelecting = false,
                prompt = "",
                pendingImages = emptyList(),
                pendingFiles = emptyList(),
                attachmentThumbnails = emptyMap(),
                imageLimits = sessionUi?.imageLimits,
                imageIntake = sessionUi?.imageIntake,
                imageIntakeStatus = DshImageIntakeStatus.LOADING,
                imageIntakeGeneration = null,
                sessionProjection = sessionUi?.projection ?: SessionProjectionUi(),
                isPlanCommandSending = false,
                promptMode = promptModes[ref] ?: "queue",
                queuedItems = _uiState.value.runtimes[ref.hostId]?.queuedItems?.get(ref).orEmpty(),
                error = null,
            )
        }
        sessionSync.setConversation(ref)
        selectedRuntimeGeneration = _uiState.value.runtimes[ref.hostId]
            ?.takeIf { it.phase == HostConnectionPhase.ONLINE }
            ?.let { ref to it.generation }
        if (!shouldLoadHistory) {
            history.getOrPut(ref, ::ConversationHistoryAccumulator).clear()
            _uiState.update { current ->
                if (current.selectedSession == ref) {
                    current.copy(
                        conversation = emptyList(),
                        hasMoreHistory = false,
                        isHistoryLoading = false,
                    )
                } else {
                    current
                }
            }
        } else if (prewarmedHistory != null) {
            loadHistory(ref, reset = true, showLoading = false, requestedLoadEpoch = loadEpoch)
        } else if (hasRetainedHistory) {
            refreshRetainedHistory(ref)
        } else {
            loadHistory(ref, reset = true, showLoading = true, requestedLoadEpoch = loadEpoch)
        }
        // loadHistory starts undispatched and schedules the independent preview read before
        // models, drafts, attachments, and network work can contend for the first frame.
        modelJob = loadModels(ref)
        loadAgentPresets(ref)
        loadImageIntake(ref, loadStoredDraft = true)
        loadPendingFiles(ref)
        fileTransfers.resumeSession(ref)
    }

    fun closeSession() {
        _uiState.value.subagentParent?.let { parent ->
            selectSession(parent)
            return
        }
        historyJob?.cancel()
        historyFirstFrameMeasurements.clear()
        activeHistoryFirstFrameKeys.clear()
        historyRefreshes.cancelAll()
        modelSelectionWaitJob?.cancel()
        fileUploadJob?.cancel()
        cancelDeltaSyncs()
        selectedRuntimeGeneration = null
        assistantStreamPresentation.clear()
        val current = _uiState.value
        current.selectedSession?.let { ref ->
            retainedSessionUi[ref] = RetainedSessionUi(current.imageLimits, current.imageIntake, current.sessionProjection)
        }
        _uiState.update {
            it.copy(
                selectedSession = null,
                conversation = emptyList(),
                conversationTranslations = emptyMap(),
                queuedItems = emptyList(),
                pendingImages = emptyList(),
                pendingFiles = emptyList(),
                error = null,
            )
        }
        sessionSync.setConversation(null)
    }

    fun openSubagent(parent: DshSessionRef, item: ConversationItem.SubAgentCard) {
        val childId = item.sessionId?.takeIf { it.isNotBlank() } ?: item.agentId.takeIf { it.isNotBlank() }
            ?: return showError("子 Agent 引用不可用")
        val childRef = DshSessionRef(parent.hostId, childId)
        viewModelScope.launch {
            when (val catalog = runtimes.listSubagents(parent)) {
                is DshApiResult.Success -> {
                    val child = catalog.value.entries.filterIsInstance<DshSubagentListEntry.Child>()
                        .firstOrNull { it.ref == childRef }
                        ?: return@launch showError("子 Agent 已不可用")
                    historyJob?.cancel()
                    assistantStreamPresentation.clear()
                    val loadEpoch = ++historyLoadEpoch
                    beginHistoryFirstFrameMeasurement(child.ref, loadEpoch)
                    _uiState.update {
                        it.copy(
                            selectedHostId = child.ref.hostId,
                            selectedSession = child.ref,
                            selectedSessionTitle = child.label ?: item.name,
                            subagentParent = parent,
                            subagentMode = child.mode,
                            conversation = emptyList(),
                            conversationTranslations = emptyMap(),
                            hasMoreHistory = false,
                            modelOptions = emptyList(),
                            selectedModel = null,
                            agentPresets = emptyList(),
                            queuedItems = emptyList(),
                            prompt = "",
                            pendingImages = emptyList(),
                            pendingFiles = emptyList(),
                            attachmentThumbnails = emptyMap(),
                            imageLimits = null,
                            imageIntake = null,
                            imageIntakeStatus = DshImageIntakeStatus.LOADING,
                            imageIntakeGeneration = null,
                            sessionProjection = SessionProjectionUi(),
                            isPlanCommandSending = false,
                            error = null,
                        )
                    }
                    sessionSync.setConversation(child.ref)
                    history.getOrPut(child.ref, ::ConversationHistoryAccumulator).clear()
                    loadHistory(child.ref, reset = true, showLoading = true, requestedLoadEpoch = loadEpoch)
                    loadImageIntake(child.ref, loadStoredDraft = true)
                    if (child.mode == DshSubagentMode.CONTINUABLE) loadDraft(child.ref)
                    loadPendingFiles(child.ref)
                    fileTransfers.resumeSession(child.ref)
                }

                is DshApiResult.Failure -> showError(catalog.error.uiMessage())
            }
        }
    }

    fun loadOlderHistory() {
        val ref = _uiState.value.selectedSession ?: return
        loadHistory(ref, beforeSeq = history[ref]?.nextBeforeSeq(), reset = false, showLoading = true)
    }

    fun updatePrompt(value: String) {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        if (state.prompt == value) return
        draftInputRevisions[ref] = (draftInputRevisions[ref] ?: 0L) + 1L
        _uiState.update { it.copy(prompt = value) }
        scheduleDraftSave()
    }

    fun appendRecognizedSpeech(value: String) {
        val recognized = value.trim()
        if (recognized.isEmpty()) return
        val current = _uiState.value.prompt
        updatePrompt(if (current.isBlank()) recognized else "$current $recognized")
    }

    fun insertSlashCommandPrefix() {
        val current = _uiState.value.prompt
        if (current.isBlank()) updatePrompt("/")
    }

    fun reportImageSelectionFailure(message: String) {
        showError(message)
    }

    fun createGoal(objective: String) {
        val ref = _uiState.value.selectedSession ?: return
        val normalized = objective.trim()
        if (normalized.isEmpty() || _uiState.value.isGoalMutationSending) return
        _uiState.update { it.copy(isGoalMutationSending = true) }
        viewModelScope.launch {
            when (val result = runtimes.createGoal(ref, normalized)) {
                is DshApiResult.Success -> Unit
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
            _uiState.update { it.copy(isGoalMutationSending = false) }
        }
    }

    fun pauseGoal() = mutateCurrentGoal { ref, goal -> runtimes.pauseGoal(ref, goal) }

    fun resumeGoal() = mutateCurrentGoal { ref, goal -> runtimes.resumeGoal(ref, goal) }

    fun clearGoal() = mutateCurrentGoal { ref, goal -> runtimes.clearGoal(ref, goal) }

    private fun mutateCurrentGoal(block: suspend (DshSessionRef, DshGoalRef) -> DshApiResult<*>) {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        val goal = state.sessionProjection.goal
        val goalRef = DshGoalRef(goal.id ?: return, goal.revision ?: return)
        if (state.isGoalMutationSending) return
        _uiState.update { it.copy(isGoalMutationSending = true) }
        viewModelScope.launch {
            when (val result = block(ref, goalRef)) {
                is DshApiResult.Success -> Unit
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
            _uiState.update { it.copy(isGoalMutationSending = false) }
        }
    }

    /**
     * Accepts only a normalized image result from the picker. Dimensions and policy metadata are
     * supplied by the decoder, so this final gate never decodes image bytes on the UI thread.
     */
    internal fun addPendingImage(
        ref: DshSessionRef,
        generation: Long,
        image: NormalizedSelectedImage,
        name: String?,
    ) {
        val state = _uiState.value
        if (state.selectedSession != ref || state.runtimes[ref.hostId]?.generation != generation) return
        val pending = PendingImageUi(
            reference = "",
            mediaType = image.mediaType,
            name = name,
            bytes = image.bytes,
            width = image.width,
            height = image.height,
            policyFingerprint = image.policyFingerprint,
            adapted = image.adapted,
        )
        state.validateVisualImage(pending)?.let { return showError(it) }
        // Keystore encryption, the atomic blob write, and the defensive byte copy are all
        // proportional to the normalized image size. Keep the complete persistence path off the
        // UI dispatcher; this is especially important on older EMUI devices whose foreground
        // watchdog terminates an activity after a long main-thread stall.
        viewModelScope.launch(dispatchers.io) {
            val stored = runCatching { cache.saveDraftImage(ref.hostId.value, image.bytes) }
                .getOrElse { return@launch showError("无法安全保存图片草稿") }
            val current = _uiState.value
            val storedPending = pending.copy(reference = stored, bytes = image.bytes.copyOf())
            if (
                current.selectedSession != ref ||
                current.runtimes[ref.hostId]?.generation != generation ||
                current.validateVisualImage(storedPending) != null
            ) {
                cache.deleteDraftImage(ref.hostId.value, stored)
                return@launch
            }
            _uiState.update {
                it.copy(
                    pendingImages = it.pendingImages + storedPending,
                )
            }
            saveDraft(ref)
        }
    }

    /** Compatibility entry point for camera/future callers; normalization still happens off-main. */
    fun addPendingImage(bytes: ByteArray, mediaType: String, name: String?) {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        val generation = state.runtimes[ref.hostId]?.generation ?: return
        state.visualAvailabilityError()?.let { return showError(it) }
        val limits = state.currentVisualLimits()
        val acceptedMediaTypes = state.imageIntake
            ?.takeIf { state.imageIntakeStatus == DshImageIntakeStatus.SUPPORTED }
            ?.acceptedMediaTypes
            ?: limits?.mediaTypes
            ?: emptySet()
        val fingerprint = state.imageIntake
            ?.takeIf { state.imageIntakeStatus == DshImageIntakeStatus.SUPPORTED }
            ?.policyFingerprint
        viewModelScope.launch(dispatchers.io) {
            val normalized = runCatching {
                selectedImageNormalizationMutex.withLock {
                    normalizeSelectedImage(
                        bytes = bytes,
                        mediaType = mediaType,
                        maxBytes = limits?.maxImageBytes ?: DEFAULT_SELECTED_IMAGE_MAX_BYTES,
                        maxDimension = limits?.maxImageDimension ?: DEFAULT_SELECTED_IMAGE_MAX_DIMENSION,
                        maxPixels = limits?.maxImagePixels ?: DEFAULT_SELECTED_IMAGE_MAX_PIXELS,
                        policyFingerprint = fingerprint,
                        acceptedMediaTypes = acceptedMediaTypes,
                        sourceMaxDimension = state.imageIntake?.sourceMaxDimension
                            ?: DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION,
                    )
                }
            }.getOrElse {
                withContext(dispatchers.main) { showError("无法处理所选图片") }
                return@launch
            }
            withContext(dispatchers.main) { addPendingImage(ref, generation, normalized, name) }
        }
    }

    fun removePendingImage(reference: String) {
        val ref = _uiState.value.selectedSession ?: return
        _uiState.update { it.copy(pendingImages = it.pendingImages.filterNot { image -> image.reference == reference }) }
        viewModelScope.launch {
            cache.deleteDraftImage(ref.hostId.value, reference)
            saveDraft(ref)
        }
    }

    /** The URI comes only from OpenDocument; the coordinator persists its read permission off UI. */
    fun addPendingFile(uri: String) {
        val ref = _uiState.value.selectedSession ?: return
        viewModelScope.launch {
            runCatching { fileTransfers.enqueue(ref, uri) }
                .onFailure { error -> showError(error.message ?: "无法准备所选文件") }
        }
    }

    fun removePendingFile(transferId: String) {
        _uiState.value.selectedSession?.let { ref -> fileTransfers.remove(ref, transferId) }
    }

    fun retryPendingFile(transferId: String) {
        _uiState.value.selectedSession?.let { ref -> fileTransfers.retry(ref, transferId) }
    }

    internal fun observeGenericFileTransfers(ref: DshSessionRef): Flow<List<DshGenericFileTransfer>> = fileBrowserCoordinator.observe(ref)

    internal suspend fun describeRemoteFiles(ref: DshSessionRef): DshFileBrowserDescription = runtimes.fileBrowserClient(ref.hostId)?.describe(ref.sessionId)
        ?: throw IllegalStateException("Host 文件服务不可用")

    internal suspend fun listRemoteFiles(ref: DshSessionRef, path: String): DshFileBrowserListing = runtimes.fileBrowserClient(ref.hostId)?.list(ref.sessionId, path)
        ?: throw IllegalStateException("Host 文件服务不可用")

    internal suspend fun createRemoteDirectory(ref: DshSessionRef, parentPath: String, name: String): DshFileBrowserEntry = runtimes.fileBrowserClient(ref.hostId)?.createDirectory(ref.sessionId, parentPath, name)
        ?: throw IllegalStateException("Host 文件服务不可用")

    internal suspend fun renameRemoteFile(ref: DshSessionRef, path: String, name: String): DshFileBrowserEntry = runtimes.fileBrowserClient(ref.hostId)?.rename(ref.sessionId, path, name)
        ?: throw IllegalStateException("Host 文件服务不可用")

    internal suspend fun deleteRemoteFiles(ref: DshSessionRef, paths: List<String>) {
        val client = runtimes.fileBrowserClient(ref.hostId) ?: throw IllegalStateException("Host 文件服务不可用")
        val prepared = client.prepareDelete(ref.sessionId, paths)
        client.commitDelete(ref.sessionId, prepared.confirmationToken)
    }

    internal suspend fun takePhoneTreePermission(uri: Uri) = withContext(dispatchers.io) {
        localFileBrowser.takeTreePermission(uri)
    }

    internal suspend fun listPhoneFiles(uri: Uri): List<AndroidFileBrowserEntry> = withContext(dispatchers.io) {
        localFileBrowser.list(uri)
    }

    internal suspend fun phoneFileCapabilities(uri: Uri): AndroidSafFileCapabilities = withContext(dispatchers.io) {
        localFileBrowser.capabilities(uri)
    }

    internal suspend fun createPhoneDirectory(parentUri: Uri, name: String): AndroidFileBrowserEntry? = withContext(dispatchers.io) {
        localFileBrowser.createDirectory(parentUri, name)
    }

    internal suspend fun renamePhoneFile(uri: Uri, name: String): AndroidFileBrowserEntry? = withContext(dispatchers.io) {
        localFileBrowser.rename(uri, name)
    }

    internal suspend fun deletePhoneFile(uri: Uri): Boolean = withContext(dispatchers.io) {
        localFileBrowser.delete(uri)
    }

    internal suspend fun loadFileBrowserLocation(ref: DshSessionRef, workspaceId: String): DshFileBrowserLocation? = fileBrowserPersistence.loadLocation(ref.hostId.value, workspaceId)

    internal suspend fun saveFileBrowserLocation(
        ref: DshSessionRef,
        workspaceId: String,
        phoneTreeUri: String?,
        phoneDirectoryUri: String?,
        remotePath: String?,
    ) = fileBrowserPersistence.saveLocation(
        DshFileBrowserLocation(
            hostId = ref.hostId.value,
            workspaceId = workspaceId,
            phoneTreeUri = phoneTreeUri,
            phoneDirectoryUri = phoneDirectoryUri,
            remotePath = remotePath,
        ),
    )

    internal suspend fun enqueuePhoneUploads(
        ref: DshSessionRef,
        selected: List<AndroidFileBrowserEntry>,
        remoteDestination: String,
        policy: DshFileConflictPolicy,
    ) = fileBrowserCoordinator.enqueueUploads(ref, selected, remoteDestination, policy)

    internal suspend fun enqueueRemoteDownloads(
        ref: DshSessionRef,
        selected: List<DshFileBrowserEntry>,
        phoneDestination: Uri,
        policy: DshFileConflictPolicy,
    ) = fileBrowserCoordinator.enqueueDownloads(ref, selected, phoneDestination, policy)

    internal fun pauseGenericTransfer(ref: DshSessionRef, transferId: String) {
        viewModelScope.launch { fileBrowserCoordinator.pause(ref, transferId) }
    }

    internal fun resumeGenericTransfer(ref: DshSessionRef, transferId: String) {
        viewModelScope.launch { fileBrowserCoordinator.resume(ref, transferId) }
    }

    internal fun cancelGenericTransfer(ref: DshSessionRef, transferId: String) {
        viewModelScope.launch { fileBrowserCoordinator.cancel(ref, transferId) }
    }

    internal fun retryGenericTransfer(ref: DshSessionRef, transferId: String) {
        viewModelScope.launch { fileBrowserCoordinator.retry(ref, transferId) }
    }

    internal fun resolveGenericTransferConflict(
        ref: DshSessionRef,
        transferId: String,
        policy: DshFileConflictPolicy,
        applyToBatch: Boolean,
    ) {
        viewModelScope.launch { fileBrowserCoordinator.resolveConflict(ref, transferId, policy, applyToBatch) }
    }

    internal fun clearCompletedGenericTransfers(ref: DshSessionRef) {
        viewModelScope.launch { fileBrowserCoordinator.clearCompleted(ref) }
    }

    fun openConversationImage(reference: String?) {
        val ref = _uiState.value.selectedSession ?: return
        val attachmentId = reference?.takeIf { it.isNotBlank() }
            ?: return showError("图片附件引用不可用")
        viewModelScope.launch {
            when (val result = runtimes.loadAttachment(ref, attachmentId)) {
                is DshApiResult.Success -> {
                    val bytes = runCatching { Base64.getDecoder().decode(result.value.data) }.getOrNull()
                        ?: return@launch showError("图片附件格式无效")
                    _uiState.update {
                        it.copy(
                            imageViewer = ImageViewerUi(
                                result.value.attachment.mediaType,
                                result.value.attachment.name,
                                bytes,
                            ),
                        )
                    }
                }

                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun loadConversationThumbnail(reference: String?) {
        val ref = _uiState.value.selectedSession ?: return
        val attachmentId = reference?.takeIf { it.isNotBlank() } ?: return
        if (_uiState.value.attachmentThumbnails.containsKey(attachmentId)) return
        viewModelScope.launch {
            when (val result = runtimes.loadAttachment(ref, attachmentId)) {
                is DshApiResult.Success -> {
                    val bytes = runCatching { Base64.getDecoder().decode(result.value.data) }.getOrNull() ?: return@launch
                    if (_uiState.value.selectedSession == ref) {
                        _uiState.update { state ->
                            state.copy(attachmentThumbnails = state.attachmentThumbnails + (attachmentId to bytes))
                        }
                    }
                }

                is DshApiResult.Failure -> Unit
            }
        }
    }

    fun closeImageViewer() {
        _uiState.update { it.copy(imageViewer = null) }
    }

    fun setPromptMode(mode: String) {
        require(mode == "queue" || mode == "steer")
        _uiState.value.selectedSession?.let { promptModes[it] = mode }
        _uiState.update { it.copy(promptMode = mode) }
    }

    fun setPlanMode(active: Boolean) {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        if (!state.sessionProjection.plan.available || state.isPlanCommandSending) return
        _uiState.update { it.copy(isPlanCommandSending = true) }
        viewModelScope.launch {
            val command = if (active) "/plan" else "/plan off"
            when (val result = runtimes.executeCommand(ref, command)) {
                is DshApiResult.Success -> if (result.value.succeeded) {
                    loadHistory(ref, reset = true, showLoading = false)
                } else {
                    _uiState.update { it.copy(isPlanCommandSending = false) }
                    showError(result.value.text ?: "计划模式命令未被目标主机接受")
                }

                is DshApiResult.Failure -> {
                    _uiState.update { it.copy(isPlanCommandSending = false) }
                    showError(result.error.uiMessage())
                }
            }
        }
    }

    fun sendPrompt() {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        val text = state.prompt.trim()
        val images = state.pendingImages
        val files = state.pendingFiles.filter {
            it.state == DshFileUploadState.COMPLETED && !it.serverPath.isNullOrBlank()
        }
        if (text.isBlank() && images.isEmpty() && files.isEmpty()) return
        state.validatePendingVisualImagesForSend()?.let {
            showError(it)
            return
        }
        val promptText = attachmentPromptText(text, files)
        val optimistic = OptimisticUserMessage(
            item = ConversationItem.UserMessage(
                key = "local:${ref.hostId.value}:${ref.sessionId}:${++optimisticMessageCounter}",
                eventType = "user/pending",
                seq = null,
                text = promptText.ifBlank { "[Image ×${images.size}]" },
                deliveryStatus = PromptDeliveryStatus.AWAITING_RECEIPT,
            ),
            promptText = promptText,
            hasImages = images.isNotEmpty(),
            baselineSeq = history[ref]?.items()?.mapNotNull { it.seq }?.maxOrNull(),
        )
        optimisticUserMessages.getOrPut(ref, ::mutableListOf) += optimistic
        _uiState.update {
            it.copy(
                prompt = "",
                pendingImages = emptyList(),
                pendingFiles = emptyList(),
                conversation = conversationWithOptimistic(ref),
                scrollToLatestRequest = it.scrollToLatestRequest + 1,
                error = null,
            )
        }
        viewModelScope.launch {
            val startedAt = System.nanoTime()
            val lease = sessionSync.acquireInteractiveRequest(ref.hostId)
            val result = try {
                val parts = withContext(dispatchers.default) {
                    buildList {
                        if (promptText.isNotBlank()) add(DshPromptPart.Text(promptText))
                        images.forEach { image ->
                            add(
                                DshPromptPart.Image(
                                    image.mediaType,
                                    Base64.getEncoder().encodeToString(image.bytes),
                                    image.name,
                                ),
                            )
                        }
                    }
                }
                val parent = state.subagentParent
                if (parent != null) {
                    if (state.subagentMode != DshSubagentMode.CONTINUABLE) {
                        return@launch restoreRejectedDraft(
                            ref,
                            text,
                            images,
                            files,
                            "一次性子 Agent 不能继续发送消息",
                            optimistic.item.key,
                        )
                    }
                    runtimes.subagentPrompt(
                        parent,
                        ref,
                        parts.map { part ->
                            when (part) {
                                is DshPromptPart.Text -> DshContentBlock.text(part.text)
                                is DshPromptPart.Image -> DshContentBlock.image(part.mediaType, part.data, part.name)
                            }
                        },
                    ).let { response ->
                        when (response) {
                            is DshApiResult.Success -> DshApiResult.Success(true, response.rawEnvelope)
                            is DshApiResult.Failure -> response
                        }
                    }
                } else {
                    runtimes.prompt(ref, parts, state.promptMode)
                }
            } finally {
                lease.close()
            }
            diagnosticLog.record(
                category = "protocol",
                operation = "session_prompt",
                outcome = if (result is DshApiResult.Success && result.value) "success" else "failed",
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                durationMs = elapsedMillis(startedAt),
                errorClass = (result as? DshApiResult.Failure)?.error?.javaClass?.simpleName,
            )
            when (result) {
                is DshApiResult.Success -> if (result.value) {
                    updateOptimisticDelivery(ref, optimistic.item.key, PromptDeliveryStatus.ACKNOWLEDGED)
                    images.forEach { cache.deleteDraftImage(ref.hostId.value, it.reference) }
                    fileTransfers.markSent(ref, files.map { it.transferId })
                    cache.deleteDraft(ref.hostId.value, ref.sessionId)
                } else {
                    restoreRejectedDraft(ref, text, images, files, "消息未被目标主机接受", optimistic.item.key)
                }

                is DshApiResult.Failure -> if (result.error is DshApiError.Transport) {
                    updateOptimisticDelivery(ref, optimistic.item.key, PromptDeliveryStatus.UNKNOWN)
                    if (_uiState.value.selectedSession == ref) {
                        _uiState.update {
                            it.copy(error = "消息送达状态未确认，请先检查会话再决定是否重试")
                        }
                    }
                } else {
                    restoreRejectedDraft(
                        ref,
                        text,
                        images,
                        files,
                        result.error.uiMessage(),
                        optimistic.item.key,
                    )
                }
            }
        }
    }

    fun cancelSession() {
        val ref = _uiState.value.selectedSession ?: return
        val parent = _uiState.value.subagentParent
        viewModelScope.launch {
            val result = if (parent == null) runtimes.cancel(ref) else runtimes.interruptSubagent(parent, ref)
            when (result) {
                is DshApiResult.Success -> if (!result.value.acceptedOrSelf()) showError("取消请求未被接受")
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun editQueuedItem(itemId: String, text: String) {
        val ref = _uiState.value.selectedSession ?: return
        if (text.isBlank()) return showError("排队消息不能为空")
        updateQueue(ref, itemId, DshQueueAction.Edit(listOf(DshContentBlock.text(text.trim()))))
    }

    fun removeQueuedItem(itemId: String) {
        val ref = _uiState.value.selectedSession ?: return
        updateQueue(ref, itemId, DshQueueAction.Remove)
    }

    fun steerQueuedItem(itemId: String) {
        val ref = _uiState.value.selectedSession ?: return
        updateQueue(ref, itemId, DshQueueAction.Steer)
    }

    private fun updateQueue(ref: DshSessionRef, itemId: String, action: DshQueueAction) {
        viewModelScope.launch {
            when (val result = runtimes.updateQueue(ref, itemId, action)) {
                is DshApiResult.Success -> if (!result.value.accepted) showError("排队消息操作未被接受")
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun selectModel(option: DshModelOption) {
        val selection = selectionForModelChange(_uiState.value.selectedModel, option)
        selectModel(option, selection.reasoningEffort)
    }

    fun selectModel(option: DshModelOption, reasoningEffort: String?) {
        val ref = _uiState.value.selectedSession ?: return
        if (_uiState.value.isModelSelecting) return
        val requested = DshModelSelection(option.provider, option.model, reasoningEffort)
        _uiState.update {
            it.copy(
                isModelSelecting = true,
                isModelSelectionWaitingLong = false,
                modelError = null,
                modelRetrySelection = null,
            )
        }
        modelSelectionWaitJob?.cancel()
        modelSelectionWaitJob = viewModelScope.launch {
            delay(MODEL_SELECTION_LONG_WAIT_MILLIS)
            _uiState.update { current ->
                if (current.selectedSession == ref && current.isModelSelecting) {
                    current.copy(isModelSelectionWaitingLong = true)
                } else {
                    current
                }
            }
        }
        viewModelScope.launch {
            val startedAt = System.nanoTime()
            val lease = sessionSync.acquireInteractiveRequest(ref.hostId)
            try {
                when (val result = runtimes.selectModel(ref, requested)) {
                    is DshApiResult.Success -> {
                        val confirmed = isConfirmedModelSelection(requested, result.value)
                        if (!confirmed) {
                            diagnosticLog.record(
                                category = "protocol",
                                operation = "session_model_select",
                                outcome = "mismatch",
                                hostId = ref.hostId.value,
                                sessionId = ref.sessionId,
                                durationMs = elapsedMillis(startedAt),
                            )
                            _uiState.update { current ->
                                if (current.selectedSession == ref) {
                                    current.copy(
                                        modelError = "目标主机返回了不同的模型选择，请重试",
                                        modelRetrySelection = requested,
                                    )
                                } else {
                                    current
                                }
                            }
                            return@launch
                        }
                        retainedModels[ref] = (_uiState.value.modelOptions) to result.value
                        diagnosticLog.record(
                            category = "protocol",
                            operation = "session_model_select",
                            outcome = "success",
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            durationMs = elapsedMillis(startedAt),
                        )
                        _uiState.update {
                            if (it.selectedSession == ref) {
                                it.copy(
                                    selectedModel = result.value,
                                    imageIntake = null,
                                    imageIntakeStatus = DshImageIntakeStatus.LOADING,
                                    imageIntakeGeneration = null,
                                    modelError = null,
                                    modelRetrySelection = null,
                                )
                            } else {
                                it
                            }
                        }
                        // Image acceptance is model/provider scoped. Refresh it after a successful
                        // model change so a visual draft cannot be sent using the previous policy.
                        loadImageIntake(ref, loadStoredDraft = false)
                    }

                    is DshApiResult.Failure -> {
                        diagnosticLog.record(
                            category = "protocol",
                            operation = "session_model_select",
                            outcome = "failed",
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            durationMs = elapsedMillis(startedAt),
                            errorClass = result.error.javaClass.simpleName,
                        )
                        _uiState.update { current ->
                            if (current.selectedSession == ref) {
                                current.copy(
                                    modelError = result.error.uiMessage(),
                                    modelRetrySelection = requested,
                                )
                            } else {
                                current
                            }
                        }
                    }
                }
            } finally {
                lease.close()
                modelSelectionWaitJob?.cancel()
                _uiState.update { current ->
                    if (current.selectedSession == ref) {
                        current.copy(
                            isModelSelecting = false,
                            isModelSelectionWaitingLong = false,
                        )
                    } else {
                        current
                    }
                }
            }
        }
    }

    fun retryModels() {
        val ref = _uiState.value.selectedSession ?: return
        val requested = _uiState.value.modelRetrySelection
        if (requested != null) {
            val option = _uiState.value.modelOptions.firstOrNull {
                it.provider == requested.provider && it.model == requested.model
            }
            if (option != null) {
                selectModel(option, requested.reasoningEffort)
                return
            }
        }
        modelJob?.cancel()
        _uiState.update {
            it.copy(
                isModelLoading = true,
                modelError = null,
                modelRetrySelection = null,
            )
        }
        modelJob = loadModels(ref)
    }

    fun selectAgentPreset(preset: DshAgentPreset) {
        val ref = _uiState.value.selectedSession ?: return
        viewModelScope.launch {
            when (val result = runtimes.selectAgentPreset(ref, preset.id)) {
                is DshApiResult.Success -> _uiState.update { it.copy(selectedAgentPreset = result.value.agentPreset) }
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun selectPermissionPreset(preset: String) {
        val state = _uiState.value
        val ref = state.selectedSession ?: return
        val supported = state.sessionProjection.permissionOptions.ifEmpty {
            listOf("workspace-write", "danger-full-access")
        }
        require(preset in supported && preset != "custom")
        if (state.isPermissionSelecting || state.permissionPreset == preset) return
        _uiState.update { it.copy(isPermissionSelecting = true, error = null) }
        viewModelScope.launch {
            when (val result = runtimes.executeCommand(ref, "/permission $preset")) {
                is DshApiResult.Success -> if (result.value.succeeded) {
                    _uiState.update { current ->
                        if (current.selectedSession == ref) {
                            current.copy(
                                permissionPreset = preset,
                                sessionProjection = current.sessionProjection.copy(permissionPreset = preset),
                            )
                        } else {
                            current
                        }
                    }
                } else {
                    showError(result.value.text ?: "目标主机未接受权限切换")
                }

                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
            _uiState.update { current ->
                if (current.selectedSession == ref) current.copy(isPermissionSelecting = false) else current
            }
        }
    }

    fun renameSession(ref: DshSessionRef, title: String) {
        if (title.isBlank()) return
        viewModelScope.launch {
            when (val result = runtimes.renameSession(ref, title.trim())) {
                is DshApiResult.Success -> {
                    runtimes.refresh(ref.hostId)
                    if (_uiState.value.selectedSession == ref) _uiState.update { it.copy(selectedSessionTitle = result.value.title) }
                }

                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun forkSession(ref: DshSessionRef, atSeq: Int? = null) {
        viewModelScope.launch {
            when (val result = runtimes.forkSession(ref, atSeq)) {
                is DshApiResult.Success -> selectSession(result.value.ref)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun archiveSession(ref: DshSessionRef) {
        viewModelScope.launch {
            when (val result = runtimes.archiveSession(ref)) {
                is DshApiResult.Success -> {
                    if (_uiState.value.selectedSession == ref) closeSession()
                    runtimes.refresh(ref.hostId)
                }

                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun renameWorkspace(ref: DshWorkspaceRef, title: String) {
        if (title.isBlank()) return
        viewModelScope.launch {
            when (val result = runtimes.renameWorkspace(ref, title.trim())) {
                is DshApiResult.Success -> runtimes.refresh(ref.hostId)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    /** Removes only DSH registration; the remote directory and its files are never deleted. */
    fun removeWorkspace(ref: DshWorkspaceRef) {
        viewModelScope.launch {
            when (val result = runtimes.deleteWorkspace(ref)) {
                is DshApiResult.Success -> runtimes.refresh(ref.hostId)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun moveProject(ref: DshWorkspaceRef, direction: Int) {
        require(direction == -1 || direction == 1)
        val workspaces = _uiState.value.hostData[ref.hostId]?.workspaces.orEmpty()
        val index = workspaces.indexOfFirst { it.ref == ref }
        if (index < 0) return
        val destination = index + direction
        if (destination !in workspaces.indices) return
        val before = if (direction < 0) {
            workspaces[destination].ref
        } else {
            workspaces.getOrNull(destination + 1)?.ref
        }
        viewModelScope.launch {
            when (val result = runtimes.insertWorkspaceBefore(ref, before)) {
                is DshApiResult.Success -> runtimes.refresh(ref.hostId)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun moveSession(project: SessionTreeProject, ref: DshSessionRef, direction: Int) {
        require(direction == -1 || direction == 1)
        val workspace = project.ref ?: return
        val sessions = project.sessions
        val index = sessions.indexOfFirst { it.ref == ref }
        if (index < 0) return
        val destination = index + direction
        if (destination !in sessions.indices) return
        val before = if (direction < 0) {
            sessions[destination].ref
        } else {
            sessions.getOrNull(destination + 1)?.ref
        }
        viewModelScope.launch {
            when (val result = runtimes.insertSessionBefore(workspace, ref, before)) {
                is DshApiResult.Success -> runtimes.refresh(ref.hostId)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun openAddProject() {
        val hostId = _uiState.value.selectedHostId ?: return
        if (_uiState.value.runtimes[hostId]?.phase != HostConnectionPhase.ONLINE) return showError("主机离线，无法添加项目")
        _uiState.update { it.copy(directoryBrowser = DirectoryBrowserUi(visible = true, loading = true)) }
        browseDirectory(null)
    }

    fun closeAddProject() {
        _uiState.update { it.copy(directoryBrowser = DirectoryBrowserUi()) }
    }

    fun browseDirectory(path: String?) {
        val hostId = _uiState.value.selectedHostId ?: return
        _uiState.update { it.copy(directoryBrowser = it.directoryBrowser.copy(loading = true, error = null)) }
        viewModelScope.launch {
            when (val result = runtimes.listDirectory(hostId, path)) {
                is DshApiResult.Success -> if (_uiState.value.selectedHostId == hostId) {
                    _uiState.update { state -> state.copy(directoryBrowser = result.value.toUi()) }
                }

                is DshApiResult.Failure -> _uiState.update {
                    it.copy(directoryBrowser = it.directoryBrowser.copy(loading = false, error = result.error.uiMessage()))
                }
            }
        }
    }

    fun createDirectory(name: String) {
        val state = _uiState.value
        val hostId = state.selectedHostId ?: return
        viewModelScope.launch {
            when (val result = runtimes.createDirectory(hostId, state.directoryBrowser.path, name)) {
                is DshApiResult.Success -> browseDirectory(result.value.path)
                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun confirmAddProject() {
        val state = _uiState.value
        val hostId = state.selectedHostId ?: return
        val path = state.directoryBrowser.path
        if (path.isBlank()) return
        viewModelScope.launch {
            when (val result = runtimes.createWorkspace(hostId, path)) {
                is DshApiResult.Success -> {
                    closeAddProject()
                    runtimes.refresh(hostId)
                    val workspace = result.value.workspace
                    val key = "workspace:${hostId.value}:${workspace.ref.workspaceId}"
                    _uiState.update { it.copy(expandedProjectKey = key).withProjectTree() }
                    when (val session = runtimes.createSession(workspace.ref)) {
                        is DshApiResult.Success -> selectSession(session.value, knownBlank = true)
                        is DshApiResult.Failure -> showError(session.error.uiMessage())
                    }
                }

                is DshApiResult.Failure -> showError(result.error.uiMessage())
            }
        }
    }

    fun approve(ref: HostRpcRef, allow: Boolean) {
        val pending = _uiState.value.pending.firstOrNull { it.ref == ref } ?: return
        val approvalId = runCatching { JSONObject(pending.payloadJson).getString("approvalId") }.getOrNull()
            ?: return showError("审批数据无效")
        respond(
            ref,
            DshResponseResult.Success(
                mapOf(
                    "sessionId" to pending.session.sessionId,
                    "approvalId" to approvalId,
                    "outcome" to if (allow) "allowed-once" else "rejected",
                ),
            ),
        )
    }

    fun answer(ref: HostRpcRef, answers: List<NativeQuestionAnswer>) {
        if (answers.isEmpty()) return
        val pending = _uiState.value.pending.firstOrNull { it.ref == ref } ?: return
        val questions = runCatching { JSONObject(pending.payloadJson).getJSONArray("questions") }.getOrNull()
            ?: return showError("提问数据无效")
        val expectedIds = buildSet {
            for (index in 0 until questions.length()) {
                questions.optJSONObject(index)?.optString("id")?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        if (answers.map { it.id }.toSet() != expectedIds) return showError("请回答全部问题")
        respond(
            ref,
            DshResponseResult.Success(
                mapOf(
                    "sessionId" to pending.session.sessionId,
                    "answer" to mapOf(
                        "answers" to answers.map { answer ->
                            buildMap<String, Any> {
                                put("id", answer.id)
                                put("selected", answer.selected)
                                answer.custom?.trim()?.takeIf { it.isNotBlank() }?.let { put("custom", it) }
                            }
                        },
                    ),
                ),
            ),
        )
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    private fun connectAllHosts(hosts: List<Host>) {
        val selected = _uiState.value.selectedHostId?.value
        val pending = hosts
            .sortedBy { host -> if (host.id.toString() == selected) 0 else 1 }
            .filter { host -> requestedConnections.add(host.id) }
        pending.forEachIndexed { index, host ->
            viewModelScope.launch(start = if (index == 0) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
                hostConnectionPermits.withPermit {
                    val hostId = HostId(host.id.toString())
                    val phase = _uiState.value.runtimes[hostId]?.phase
                    if (phase != HostConnectionPhase.CONNECTING && phase != HostConnectionPhase.ONLINE) {
                        runtimes.connect(host).join()
                    }
                }
            }
        }
    }

    private fun hostDisplayName(hostId: HostId): String = _uiState.value.hosts
        .firstOrNull { it.id.toString() == hostId.value }
        ?.let { it.nickname.ifBlank { it.hostname } }
        ?: hostId.value

    private fun respond(ref: HostRpcRef, result: DshResponseResult) {
        val state = _uiState.value
        if (ref in state.respondingInteractionRefs) return
        val hostName = hostDisplayName(ref.hostId)
        interactionResponseUnavailableMessage(hostName, state.runtimes[ref.hostId]?.phase)?.let {
            return showError(it)
        }
        _uiState.update { it.copy(respondingInteractionRefs = it.respondingInteractionRefs + ref) }
        viewModelScope.launch {
            var awaitAuthoritativeResolution = false
            try {
                when (val response = runtimes.respond(ref, result)) {
                    is DshApiResult.Success -> if (response.value) {
                        awaitAuthoritativeResolution = true
                    } else {
                        showError("该请求已经处理")
                    }

                    is DshApiResult.Failure -> {
                        val phase = _uiState.value.runtimes[ref.hostId]?.phase
                        val message = interactionResponseUnavailableMessage(hostName, phase)
                            ?: if (response.error is DshApiError.Transport) {
                                "$hostName 连接中断，操作是否送达尚未确认，请检查状态后重试"
                            } else {
                                response.error.uiMessage()
                            }
                        showError(message)
                    }
                }
            } finally {
                if (!awaitAuthoritativeResolution) {
                    _uiState.update { it.copy(respondingInteractionRefs = it.respondingInteractionRefs - ref) }
                }
            }
        }
    }

    private suspend fun refreshHistoryAfterAppliedUpdate(key: HistoryRefreshKey, request: HistoryRefreshRequest) {
        fun isCurrent(): Boolean {
            val state = _uiState.value
            return state.selectedSession == key.ref && state.runtimes[key.ref.hostId]?.generation == key.generation
        }

        if (!isCurrent()) return
        historyJob?.let { current ->
            if (current !== currentCoroutineContext()[Job]) current.join()
        }
        if (!isCurrent()) return
        if (!request.force && hasContiguousHistoryTarget(history[key.ref]?.historyEntries().orEmpty(), request.targetSeq)) {
            return
        }
        loadHistory(
            ref = key.ref,
            reset = true,
            showLoading = false,
            preserveVisible = true,
            expectedGeneration = key.generation,
        )
        // A user-requested older page can replace historyJob while this exact repair is
        // suspended. Await the captured child, and retain its durable target if preempted.
        val repairJob = historyJob ?: return
        repairJob.join()
        if (repairJob.isCancelled && currentCoroutineContext().isActive && isCurrent()) {
            historyRefreshes.request(key, request.targetSeq, request.force)
        }
    }

    private fun loadHistory(
        ref: DshSessionRef,
        beforeSeq: Long? = null,
        reset: Boolean,
        showLoading: Boolean,
        preserveVisible: Boolean = false,
        expectedGeneration: Long? = null,
        requestedLoadEpoch: Long? = null,
    ) {
        historyJob?.cancel()
        val loadEpoch = requestedLoadEpoch ?: ++historyLoadEpoch
        historyJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fun isCurrentLoad(): Boolean {
                val current = _uiState.value
                return current.selectedSession == ref &&
                    historyLoadEpoch == loadEpoch &&
                    (expectedGeneration == null || current.runtimes[ref.hostId]?.generation == expectedGeneration)
            }

            suspend fun installCachedWindow(
                sourceEntries: List<com.dsh.t.remote.model.DshHistoryEntry>,
                hasMore: Boolean,
                projectionsJson: String?,
                preferVisible: Boolean,
                requestLatestScroll: Boolean,
            ): ConversationHistoryAccumulator? {
                val visibleEntries = history[ref]?.historyEntries().orEmpty()
                val entries = when {
                    preferVisible && visibleEntries.isNotEmpty() ->
                        deduplicateCachedHistoryEntries(visibleEntries + sourceEntries)

                    else -> sourceEntries
                }
                if (entries.isEmpty()) return history[ref]
                val replacement = withContext(dispatchers.default) {
                    ConversationHistoryAccumulator().apply {
                        appendPage(
                            DshSessionHistory(
                                entries = entries,
                                hasMore = hasMore,
                                projectionsJson = projectionsJson,
                            ),
                        )
                    }
                }
                if (!isCurrentLoad()) return null
                // A live update can arrive while the replacement is projected off-main. Append it
                // after the full cache candidate so compact preview bodies cannot win over a
                // durable body with the same stable sequence key.
                replacement.append(history[ref]?.historyEntries().orEmpty())
                history[ref] = replacement
                val display = withContext(dispatchers.default) {
                    val projection = projectionsJson?.let(::parseSessionProjection)
                    val runningTurn = SessionProjectionUi()
                        .withRunningTurnFrom(replacement.historyEntries())
                        .runningTurn
                    CachedHistoryDisplay(
                        imageLimits = parseImageLimits(projectionsJson),
                        projection = projection,
                        runningTurn = runningTurn,
                    )
                }
                if (!isCurrentLoad()) return null
                _uiState.update { current ->
                    if (current.selectedSession != ref) {
                        current
                    } else {
                        current.copy(
                            conversation = conversationWithOptimistic(ref),
                            hasMoreHistory = replacement.hasMore,
                            imageLimits = display.imageLimits ?: current.imageLimits,
                            sessionProjection = (display.projection ?: current.sessionProjection)
                                .copy(runningTurn = display.runningTurn),
                            permissionPreset = display.projection?.permissionPreset ?: current.permissionPreset,
                            // Cached content is immediately usable. Delta synchronization remains
                            // background work instead of covering this first rendered timeline.
                            isHistoryLoading = false,
                            scrollToLatestRequest = if (requestLatestScroll) {
                                current.scrollToLatestRequest + 1
                            } else {
                                current.scrollToLatestRequest
                            },
                            error = null,
                        )
                    }
                }
                return replacement
            }

            if (showLoading) _uiState.update { it.copy(isHistoryLoading = true) }
            if (!isCurrentLoad()) return@launch
            val state = _uiState.value
            val isSubagent = state.subagentParent != null && state.subagentMode != null
            var accumulator = history.getOrPut(ref, ::ConversationHistoryAccumulator)
            var showedCachedHistory = false
            var trustedCachedTail = false
            var cachedSyncState: DshSessionSyncState? = null
            if (reset) {
                if (!preserveVisible) accumulator.clear()
                // The independently encrypted preview is the only first-frame dependency. It is
                // intentionally read before Room headers, old page bodies, models, drafts,
                // attachments, or any network request.
                val previewStartedAt = System.nanoTime()
                val preview = if (isSubagent) null else readCachedHistoryPreview(ref)
                if (preview?.entries?.isNotEmpty() == true && isCurrentLoad()) {
                    // The preview contains readable snippets, but no authoritative cursor or
                    // notification state. Full metadata is deliberately deferred below.
                    accumulator = installCachedWindow(
                        sourceEntries = preview.entries,
                        hasMore = false,
                        projectionsJson = null,
                        preferVisible = preserveVisible,
                        requestLatestScroll = true,
                    ) ?: return@launch
                    showedCachedHistory = true
                    recordPreviewPublished(ref, loadEpoch, previewStartedAt, preview.entries.size)
                    // Hydration must follow a real visible body draw, not merely a StateFlow
                    // publication. A bounded fallback keeps tool-only/empty legacy previews from
                    // stalling the offline history path forever.
                    awaitFirstReadableHistoryDraw(ref, loadEpoch)
                    if (!isCurrentLoad()) return@launch
                } else {
                    diagnosticLog.record(
                        category = "cache",
                        operation = "history_preview",
                        outcome = "unavailable",
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        generation = loadEpoch,
                        phase = "preview_published",
                        durationMs = elapsedMillis(
                            activeHistoryFirstFrameKeys[ref]
                                ?.let(historyFirstFrameMeasurements::get)
                                ?.openedAtNanos ?: previewStartedAt,
                        ),
                        count = 0,
                    )
                }

                // Hydration is local-only and runs after the first composition. It first replaces
                // preview bodies with the bounded latest body, then reads up to three encrypted
                // older pages per batch, yielding between batches until three user rounds or cache
                // exhaustion. Every replacement is guarded by the current load epoch/ref.
                val cachedTail = if (isSubagent) null else readCachedHistoryTail(ref)
                if (cachedTail != null && isCurrentLoad()) {
                    val hydrationResult = readCachedHistoryWindow(
                        ref = ref,
                        tail = cachedTail,
                        minimumRounds = INITIAL_CONVERSATION_ROUNDS,
                        onWindow = hydration@{ cachedWindow ->
                            if (cachedWindow.entries.isEmpty()) return@hydration isCurrentLoad()
                            accumulator = installCachedWindow(
                                sourceEntries = cachedWindow.entries,
                                hasMore = cachedWindow.hasMore,
                                projectionsJson = cachedTail.projectionsJson,
                                preferVisible = false,
                                requestLatestScroll = false,
                            ) ?: return@hydration false
                            showedCachedHistory = true
                            isCurrentLoad()
                        },
                    )
                    if (!isCurrentLoad()) return@launch
                    recordCachedHistoryWindowCompletion(
                        ref = ref,
                        loadEpoch = loadEpoch,
                        result = hydrationResult,
                    )
                    if (hydrationResult.completion == CachedHistoryWindowCompletion.THREE_ROUND_EVENTS_READY) {
                        verifyLocalCachedHistoryBodies(
                            ref = ref,
                            loadEpoch = loadEpoch,
                            entries = hydrationResult.window.entries,
                            isCurrentLoad = { isCurrentLoad() },
                        )
                        if (!isCurrentLoad()) return@launch
                    }
                    cachedSyncState = withContext(dispatchers.io) {
                        cache.getSyncState(ref.hostId.value, ref.sessionId)
                    }
                    trustedCachedTail = cachedSyncState?.let { syncState ->
                        isCanonicalHistoryCacheLayout(
                            state = syncState,
                            headers = cachedTail.headers,
                            latestEntries = cachedTail.latestEntries,
                            segmentSize = HISTORY_CACHE_SEGMENT_SIZE,
                        )
                    } == true
                } else if (!isSubagent) {
                    cachedSyncState = withContext(dispatchers.io) {
                        cache.getSyncState(ref.hostId.value, ref.sessionId)
                    }
                }

                // This background metadata/ref comparison never advances a cursor or emits a
                // notification. A stale preview remains a harmless first-frame hint and the full
                // local body above wins its stable keys when available.
                preview?.let { cachedPreview ->
                    val isCurrentPreview = withContext(dispatchers.io) {
                        cache.isHistoryPreviewCurrent(cachedPreview.preview)
                    }
                    diagnosticLog.record(
                        category = "cache",
                        operation = "history_preview",
                        outcome = if (isCurrentPreview) "success" else "mismatch",
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        phase = "preview_verify",
                    )
                }
            }

            if (beforeSeq != null && !isSubagent) {
                val cachedPage = readCachedHistorySegmentBefore(ref, beforeSeq)
                if (cachedPage != null && isCurrentLoad()) {
                    accumulator.appendPage(cachedPage)
                    reconcileOptimisticMessages(ref, accumulator.items(), directEvent = false)
                    _uiState.update {
                        it.copy(
                            conversation = conversationWithOptimistic(ref),
                            hasMoreHistory = accumulator.hasMore,
                            sessionProjection = it.sessionProjection.withRunningTurnFrom(accumulator.historyEntries()),
                            isHistoryLoading = false,
                            error = null,
                        )
                    }
                    return@launch
                }
            }

            if (
                beforeSeq == null &&
                !isSubagent &&
                showedCachedHistory &&
                trustedCachedTail
            ) {
                val generation = state.runtimes[ref.hostId]?.generation ?: 0L
                val error = synchronizeHistoryDelta(ref, generation)
                if (isCurrentLoad()) {
                    _uiState.update {
                        it.copy(
                            isHistoryLoading = false,
                            error = error?.uiMessage(),
                        )
                    }
                }
                return@launch
            }
            if (
                beforeSeq == null &&
                !isSubagent &&
                accumulator.lastSeq() != null &&
                cachedSyncState?.isHistoryCacheTrusted(accumulator.firstSeq(), accumulator.lastSeq()) == true &&
                isContiguous(accumulator.historyEntries(), afterSeq = -1L)
            ) {
                val generation = state.runtimes[ref.hostId]?.generation ?: 0L
                val error = synchronizeHistoryDelta(ref, generation)
                if (isCurrentLoad()) {
                    _uiState.update {
                        it.copy(
                            isHistoryLoading = false,
                            error = if (reset && showedCachedHistory) null else error?.uiMessage(),
                        )
                    }
                }
                return@launch
            }
            if (beforeSeq == null && !isSubagent) {
                val generation = state.runtimes[ref.hostId]?.generation ?: 0L
                if (generation > 0L && sessionSync.refreshLatestHistory(ref, generation)) {
                    // The coordinator refreshes only the latest server page. Merge that page into
                    // the bounded window already displayed; never decrypt every legacy page here.
                    val latestPage = withContext(dispatchers.io) {
                        cache.getHistoryPage(ref.hostId.value, ref.sessionId, "latest")
                    }
                    val latestEntries = latestPage?.let { page ->
                        withContext(dispatchers.default) {
                            decodeCachedHistoryEntries(page, tailLimit = HISTORY_CACHE_LATEST_EVENT_LIMIT)
                        }
                    }.orEmpty()
                    if (!isCurrentLoad()) return@launch
                    if (latestEntries.isNotEmpty()) {
                        val retainedEntries = accumulator.historyEntries()
                        val retainedHasMore = accumulator.hasMore
                        accumulator = withContext(dispatchers.default) {
                            ConversationHistoryAccumulator().apply {
                                appendPage(
                                    DshSessionHistory(
                                        entries = deduplicateCachedHistoryEntries(retainedEntries + latestEntries),
                                        hasMore = retainedHasMore || latestPage?.hasMore == true,
                                        projectionsJson = latestPage?.projectionsJson,
                                    ),
                                )
                            }
                        }
                        if (!isCurrentLoad()) return@launch
                        accumulator.append(history[ref]?.historyEntries().orEmpty())
                        history[ref] = accumulator
                    }
                    reconcileOptimisticMessages(ref, accumulator.items(), directEvent = false)
                    val projectionsJson = latestPage?.projectionsJson
                    val deltaError = synchronizeHistoryDelta(ref, generation)
                    val projection = projectionsJson?.let(::parseSessionProjection)
                    if (isCurrentLoad()) {
                        _uiState.update {
                            it.copy(
                                conversation = conversationWithOptimistic(ref),
                                hasMoreHistory = accumulator.hasMore,
                                imageLimits = parseImageLimits(projectionsJson) ?: it.imageLimits,
                                sessionProjection = (projection ?: it.sessionProjection)
                                    .withRunningTurnFrom(accumulator.historyEntries()),
                                permissionPreset = projection?.permissionPreset ?: it.permissionPreset,
                                isPlanCommandSending = false,
                                isHistoryLoading = false,
                                scrollToLatestRequest = if (reset && !showedCachedHistory) {
                                    it.scrollToLatestRequest + 1
                                } else {
                                    it.scrollToLatestRequest
                                },
                                error = deltaError?.uiMessage(),
                            )
                        }
                    }
                    return@launch
                }
            }
            val cursor = beforeSeq?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
            // Bind the cache namespace before the network request. A history epoch replacement
            // that finishes while this request is in flight must reject this late result rather
            // than letting it write into the new namespace.
            val historyRequestEpoch = captureHistoryEpochLease(ref)
            val historyRequestGeneration = _uiState.value.runtimes[ref.hostId]?.generation
            val result = if (isSubagent) {
                runtimes.subagentHistory(state.subagentParent, ref, state.subagentMode, cursor)
                    .let { response ->
                        when (response) {
                            is DshApiResult.Success -> DshApiResult.Success(response.value.history, response.rawEnvelope)
                            is DshApiResult.Failure -> response
                        }
                    }
            } else {
                runtimes.history(ref, cursor)
            }
            when (result) {
                is DshApiResult.Success -> if (isCurrentLoad()) {
                    accumulator.appendPage(result.value)
                    val currentGeneration = _uiState.value.runtimes[ref.hostId]?.generation
                    if (
                        !isSubagent &&
                        historyRequestGeneration != null &&
                        historyRequestGeneration == currentGeneration
                    ) {
                        currentGeneration?.let { generation ->
                            adoptAssistantStreamBaseline(
                                ref = ref,
                                generation = generation,
                                historyEpoch = result.value.historyEpoch,
                                historyBaseline = result.value.assistantStream,
                            )
                        }
                    }
                    reconcileOptimisticMessages(ref, accumulator.items(), directEvent = false)
                    val (imageLimits, sessionProjection) = withContext(dispatchers.default) {
                        parseImageLimits(result.value.projectionsJson) to
                            parseSessionProjection(result.value.projectionsJson)
                                .withRunningTurnFrom(accumulator.historyEntries())
                    }
                    if (!isCurrentLoad()) return@launch
                    _uiState.update {
                        it.copy(
                            conversation = conversationWithOptimistic(ref),
                            hasMoreHistory = accumulator.hasMore,
                            imageLimits = imageLimits ?: it.imageLimits,
                            sessionProjection = sessionProjection,
                            permissionPreset = sessionProjection.permissionPreset ?: it.permissionPreset,
                            isPlanCommandSending = false,
                            isHistoryLoading = false,
                            scrollToLatestRequest = if (reset && !showedCachedHistory) {
                                it.scrollToLatestRequest + 1
                            } else {
                                it.scrollToLatestRequest
                            },
                            error = null,
                        )
                    }
                    cacheHistory(ref, cursor, result.value, historyRequestEpoch)
                }

                is DshApiResult.Failure -> if (isCurrentLoad()) {
                    _uiState.update {
                        it.copy(
                            isHistoryLoading = false,
                            error = if (reset && showedCachedHistory) null else result.error.uiMessage(),
                        )
                    }
                }
            }
        }
    }

    private fun refreshRetainedHistory(ref: DshSessionRef) {
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            val generation = _uiState.value.runtimes[ref.hostId]?.generation ?: return@launch
            val error = synchronizeHistoryDelta(ref, generation)
            if (error != null && _uiState.value.selectedSession == ref) {
                _uiState.update { it.copy(isHistoryLoading = false, error = error.uiMessage()) }
            }
        }
    }

    /** Installs only an epoch-bound history baseline for the currently visible runtime generation. */
    private fun adoptAssistantStreamBaseline(
        ref: DshSessionRef,
        generation: Long,
        historyEpoch: String?,
        historyBaseline: DshAssistantStreamBaseline?,
    ) {
        if (historyEpoch.isNullOrBlank()) return
        val state = _uiState.value
        if (
            state.selectedSession != ref ||
            state.runtimes[ref.hostId]?.generation != generation
        ) {
            return
        }
        val key = AssistantStreamPresentationKey(ref, generation, historyEpoch)
        val overlay = assistantStreamPresentation.install(key)
        historyBaseline?.let(overlay::replaceBaseline)
        // The registry receives mux frames independently. Its latest same-generation snapshot
        // wins over a history response that completed after those frames.
        runtimes.assistantStreamBaseline(ref, generation, historyEpoch)?.let(overlay::replaceBaseline)
        overlay.acceptDurables(history[ref]?.historyEntries().orEmpty())
    }

    private fun applyAssistantStreamEvent(event: NativeAssistantStreamEvent) {
        val state = _uiState.value
        if (state.selectedSession != event.ref) return
        if (state.runtimes[event.ref.hostId]?.generation != event.generation) return
        val key = AssistantStreamPresentationKey(event.ref, event.generation, event.historyEpoch)
        val overlay = assistantStreamPresentation.current(key)
        if (overlay == null) {
            // A different epoch from the same runtime invalidates the old transient presentation;
            // a current history read will install the matching replacement baseline.
            val installed = assistantStreamPresentation.installedKey()
            if (installed?.ref == event.ref && installed.generation == event.generation) {
                assistantStreamPresentation.clear()
                _uiState.update { current ->
                    if (current.selectedSession == event.ref) {
                        current.copy(conversation = conversationWithOptimistic(event.ref))
                    } else {
                        current
                    }
                }
            }
            return
        }
        if (!overlay.acceptFrame(event.frame)) return
        _uiState.update { current ->
            if (
                current.selectedSession == event.ref &&
                current.runtimes[event.ref.hostId]?.generation == event.generation &&
                assistantStreamPresentation.current(key) === overlay
            ) {
                current.copy(conversation = conversationWithOptimistic(event.ref))
            } else {
                current
            }
        }
    }

    /** Durable rows remain owned by the normal accumulator; this only folds their visual handoff. */
    private fun observeAssistantStreamDurables(
        ref: DshSessionRef,
        entries: Iterable<com.dsh.t.remote.model.DshHistoryEntry>,
    ) {
        val state = _uiState.value
        if (state.selectedSession != ref) return
        val generation = state.runtimes[ref.hostId]?.generation ?: return
        val key = assistantStreamPresentation.installedKey()
            ?.takeIf { it.ref == ref && it.generation == generation }
            ?: return
        assistantStreamPresentation.current(key)?.acceptDurables(entries)
    }

    private fun applySessionEvent(event: NativeSessionEvent) {
        val state = _uiState.value
        if (!state.sessionSyncPlugins[event.ref.hostId]?.phase.usesLegacyVisibleSync()) return
        if (state.selectedSession != event.ref) return
        if (state.runtimes[event.ref.hostId]?.generation != event.generation) return
        val accumulator = history.getOrPut(event.ref, ::ConversationHistoryAccumulator)
        when (val result = accumulator.appendLive(event.entry)) {
            is LiveAppendResult.Applied -> publishAppliedEntries(
                event.ref,
                listOf(event.entry),
                directEvent = true,
                expectedHistoryEpoch = event.historyEpoch,
            )

            is LiveAppendResult.Duplicate -> Unit

            is LiveAppendResult.Gap -> {
                pendingLiveEvents.getOrPut(event.ref, ::mutableMapOf)[result.receivedSeq] = event
                scheduleDeltaSync(event.ref, event.generation)
            }

            LiveAppendResult.MissingSequence -> showError("目标主机发送了缺少 seq 的会话事件，已停止本地重排")
        }
    }

    private fun applySessionWatermark(watermark: NativeSessionWatermark) {
        val state = _uiState.value
        if (!state.sessionSyncPlugins[watermark.ref.hostId]?.phase.usesLegacyVisibleSync()) return
        if (state.selectedSession != watermark.ref) return
        if (state.runtimes[watermark.ref.hostId]?.generation != watermark.generation) return
        val lastApplied = history[watermark.ref]?.lastSeq() ?: return
        if (watermark.lastSeq > lastApplied) scheduleDeltaSync(watermark.ref, watermark.generation)
    }

    private fun scheduleDeltaSync(ref: DshSessionRef, generation: Long) {
        if (deltaSyncJobs[ref]?.isActive == true || history[ref]?.lastSeq() == null) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                synchronizeHistoryDelta(ref, generation)?.let { error ->
                    if (_uiState.value.selectedSession == ref) showError(error.uiMessage())
                }
            } finally {
                deltaSyncJobs.remove(ref)
            }
        }
        deltaSyncJobs[ref] = job
        job.start()
    }

    /**
     * Advances from the exact sequence stored on the phone. The Host must echo that cursor and
     * return a contiguous prefix; event type and timestamp never participate in ordering.
     */
    private suspend fun synchronizeHistoryDelta(ref: DshSessionRef, generation: Long): DshApiError? = historyDeltaMutex.withLock { synchronizeHistoryDeltaLocked(ref, generation) }

    private suspend fun synchronizeHistoryDeltaLocked(ref: DshSessionRef, generation: Long): DshApiError? {
        if (!_uiState.value.sessionSyncPlugins[ref.hostId]?.phase.usesLegacyVisibleSync()) return null
        val accumulator = history.getOrPut(ref, ::ConversationHistoryAccumulator)
        return synchronizeHistoryFromCoreLocked(ref, generation, accumulator)
    }

    /**
     * Core-only recovery for Hosts without `mobile-session-sync-v2`. Pages are fetched newest
     * first until the phone's acknowledged sequence is reached, then applied strictly by server
     * sequence. This keeps ordinary conversations usable without weakening ordering guarantees.
     */
    private suspend fun synchronizeHistoryFromCoreLocked(
        ref: DshSessionRef,
        generation: Long,
        accumulator: ConversationHistoryAccumulator,
    ): DshApiError? {
        val acknowledged = accumulator.lastSeq()
            ?: return DshApiError.Protocol("本地会话尚未建立 seq 水位，不能恢复历史")
        // This recovery may span several pages. Bind its durable cache lease before the first
        // request so a replacement cannot make a late recovered suffix appear current.
        val historyRequestEpoch = captureHistoryEpochLease(ref)
        val pages = mutableListOf<com.dsh.t.remote.model.DshSessionHistory>()
        var beforeSeq: Long? = null
        var reachedBoundary = false

        val seenCursors = mutableSetOf<Long>()
        while (!reachedBoundary) {
            if (_uiState.value.selectedSession != ref) return null
            if (_uiState.value.runtimes[ref.hostId]?.generation != generation) return null
            val page = when (
                val result = runtimes.history(
                    ref,
                    beforeSeq?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt(),
                )
            ) {
                is DshApiResult.Success -> result.value
                is DshApiResult.Failure -> return result.error
            }
            pages += page
            val sequences = page.entries.mapNotNull { it.serverSeq() }
            val oldest = sequences.minOrNull()
            reachedBoundary = !page.hasMore || oldest == null || oldest <= acknowledged + 1L
            if (reachedBoundary) break
            val nextCursor = oldest
                ?: return DshApiError.Protocol("核心会话历史缺少恢复游标")
            if (!seenCursors.add(nextCursor) || (beforeSeq != null && nextCursor >= beforeSeq)) {
                return DshApiError.Protocol("核心会话历史游标未向前推进")
            }
            beforeSeq = nextCursor
        }
        Timber.tag(SESSION_SYNC_LOG_TAG).i(
            "Core history recovery host=%s generation=%d pages=%d afterSeq=%d",
            ref.hostId.value,
            generation,
            pages.size,
            acknowledged,
        )

        val recovered = contiguousHistoryEntriesAfter(acknowledged, pages.flatMap { it.entries })
            ?: return DshApiError.Protocol("核心会话历史无法补齐连续 seq")
        var finalReply = false
        for (entry in recovered) {
            when (val applied = accumulator.appendLive(entry)) {
                is LiveAppendResult.Applied -> {
                    reconcileOptimisticMessages(
                        ref,
                        ConversationHistoryParser.parse(listOf(entry)),
                        directEvent = true,
                    )
                    finalReply = finalReply || ConversationHistoryParser.isFinalAssistantMessage(entry)
                }

                is LiveAppendResult.Duplicate -> Unit

                is LiveAppendResult.Gap -> return DshApiError.Protocol(
                    "核心会话历史缺少 seq ${applied.expectedSeq}",
                )

                LiveAppendResult.MissingSequence -> return DshApiError.Protocol("核心会话历史包含无 seq 事件")
            }
        }
        observeAssistantStreamDurables(ref, recovered)
        finalReply = drainPendingLiveEvents(ref, generation) || finalReply
        val projectionsJson = pages.firstOrNull()?.projectionsJson
        val projection = projectionsJson?.let(::parseSessionProjection)
        if (_uiState.value.selectedSession == ref) {
            _uiState.update { current ->
                current.copy(
                    conversation = conversationWithOptimistic(ref),
                    imageLimits = parseImageLimits(projectionsJson) ?: current.imageLimits,
                    sessionProjection = (projection ?: current.sessionProjection)
                        .withRunningTurnFrom(accumulator.historyEntries()),
                    permissionPreset = projection?.permissionPreset ?: current.permissionPreset,
                    isPlanCommandSending = false,
                    isHistoryLoading = false,
                    scrollToLatestRequest = if (finalReply) {
                        current.scrollToLatestRequest + 1
                    } else {
                        current.scrollToLatestRequest
                    },
                    error = null,
                )
            }
        }
        cacheLiveHistory(ref, historyRequestEpoch, projectionsJson)
        return null
    }

    private fun drainPendingLiveEvents(ref: DshSessionRef, generation: Long): Boolean {
        val accumulator = history[ref] ?: return false
        val pending = pendingLiveEvents[ref] ?: return false
        pending.keys.filter { it <= (accumulator.lastSeq() ?: Long.MIN_VALUE) }.forEach(pending::remove)
        var finalReply = false
        while (true) {
            val expected = (accumulator.lastSeq() ?: break) + 1L
            val event = pending.remove(expected) ?: break
            if (event.generation != generation) continue
            if (accumulator.appendLive(event.entry) !is LiveAppendResult.Applied) break
            observeAssistantStreamDurables(ref, listOf(event.entry))
            reconcileOptimisticMessages(
                ref,
                ConversationHistoryParser.parse(listOf(event.entry)),
                directEvent = true,
            )
            finalReply = finalReply || ConversationHistoryParser.isFinalAssistantMessage(event.entry)
        }
        if (pending.isEmpty()) pendingLiveEvents.remove(ref)
        return finalReply
    }

    private fun publishAppliedEntries(
        ref: DshSessionRef,
        entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
        directEvent: Boolean,
        persist: Boolean = true,
        expectedHistoryEpoch: String? = null,
    ) {
        observeAssistantStreamDurables(ref, entries)
        entries.forEach { entry ->
            reconcileOptimisticMessages(ref, ConversationHistoryParser.parse(listOf(entry)), directEvent)
        }
        val finalReply = entries.any(ConversationHistoryParser::isFinalAssistantMessage)
        _uiState.update { current ->
            if (current.selectedSession != ref) {
                current
            } else {
                val projection = entries.fold(current.sessionProjection, ::reduceSessionProjection)
                if (projection.todos != current.sessionProjection.todos) {
                    Timber.tag(SESSION_PROJECTION_LOG_TAG).i(
                        "Ordered todo projection applied eventCount=%d todoCount=%d",
                        entries.size,
                        projection.todos.size,
                    )
                }
                current.copy(
                    conversation = conversationWithOptimistic(ref),
                    sessionProjection = projection,
                    permissionPreset = projection.permissionPreset ?: current.permissionPreset,
                    isHistoryLoading = false,
                    scrollToLatestRequest = if (finalReply) {
                        current.scrollToLatestRequest + 1
                    } else {
                        current.scrollToLatestRequest
                    },
                    error = null,
                )
            }
        }
        if (persist) cacheLiveHistory(ref, expectedHistoryEpoch)
    }

    private fun cancelDeltaSyncs() {
        deltaSyncJobs.values.forEach(Job::cancel)
        deltaSyncJobs.clear()
        pendingLiveEvents.clear()
    }

    private fun reconcileOptimisticMessages(
        ref: DshSessionRef,
        serverItems: List<ConversationItem>,
        directEvent: Boolean,
    ) {
        val pending = optimisticUserMessages[ref] ?: return
        serverItems.filterIsInstance<ConversationItem.UserMessage>().forEach { server ->
            val index = pending.indexOfFirst { optimistic ->
                val isNewer = directEvent || server.seq == null ||
                    optimistic.baselineSeq == null || server.seq > optimistic.baselineSeq
                val sameText = optimistic.promptText == server.text
                val sameImages = !optimistic.hasImages || server.images.isNotEmpty()
                isNewer && sameText && sameImages
            }
            if (index >= 0) pending.removeAt(index)
        }
        if (pending.isEmpty()) optimisticUserMessages.remove(ref)
    }

    private fun conversationWithOptimistic(ref: DshSessionRef): List<ConversationItem> {
        val durable = history[ref]?.items().orEmpty()
        val state = _uiState.value
        val projected = assistantStreamPresentation.installedKey()
            ?.takeIf { key ->
                state.selectedSession == ref &&
                    key.ref == ref &&
                    key.generation == state.runtimes[ref.hostId]?.generation
            }
            ?.let(assistantStreamPresentation::current)
            ?.mergeInto(durable)
            ?: durable
        val optimisticMessages = optimisticUserMessages[ref].orEmpty()
        if (optimisticMessages.isEmpty()) return projected

        val merged = projected.toMutableList()
        optimisticMessages.forEach { optimistic ->
            val insertion = merged.indexOfFirst { item ->
                val seq = item.seq
                seq != null && optimistic.baselineSeq != null && seq > optimistic.baselineSeq
            }.takeIf { it >= 0 } ?: merged.size
            merged.add(insertion, optimistic.item)
        }
        return merged
    }

    private suspend fun translateConversationBatch(batch: ConversationTranslationBatch) {
        val session = batch.session ?: return
        if (batch.generation <= 0L || batch.candidates.isEmpty()) return
        val capabilityKey = session.hostId to batch.generation
        val description = if (translationDescriptions.containsKey(capabilityKey)) {
            translationDescriptions[capabilityKey]
        } else {
            val discovered = when (val result = runtimes.thinkingTranslationDescribe(session.hostId)) {
                is DshApiResult.Success -> result.value.takeIf {
                    it.enabled && it.protocolVersion == 1 && it.targetLanguage == "zh-CN"
                }.also {
                    diagnosticLog.record(
                        "translation",
                        "describe",
                        if (it == null) "incompatible" else "success",
                        hostId = session.hostId.value,
                        generation = batch.generation,
                    )
                }

                is DshApiResult.Failure -> null.also {
                    diagnosticLog.record(
                        "translation",
                        "describe",
                        "unavailable",
                        hostId = session.hostId.value,
                        generation = batch.generation,
                        errorClass = result.error.javaClass.simpleName,
                    )
                }
            }
            translationDescriptions[capabilityKey] = discovered
            discovered
        } ?: return

        batch.candidates.forEach { candidate ->
            if (_uiState.value.selectedSession != session) return
            val sourceHash = sha256(candidate.source)
            if (_uiState.value.conversationTranslations[candidate.key]?.sourceHash == sourceHash) {
                return@forEach
            }
            val segmented = ThinkingTranslationSegmenter.segment(candidate.source, description.maxSegmentChars)
            if (segmented.segments.isEmpty() || segmented.segments.size > description.maxSegments) {
                return@forEach
            }
            val seq = candidate.seq?.coerceAtLeast(0L) ?: candidate.blockIndex.toLong()
            val request = DshThinkingTranslationRequest(
                reference = DshThinkingTranslationRef(
                    sessionId = session.sessionId,
                    turn = 0,
                    step = 0,
                    blockIndex = candidate.blockIndex,
                    anchorSeq = seq,
                    throughSeq = seq,
                    sourceRevision = 1,
                    sourceHash = sourceHash,
                ),
                targetLanguage = description.targetLanguage,
                segments = segmented.segments,
            )
            val result = runtimes.translateThinking(session.hostId, request)
            val projection = (result as? DshApiResult.Success)?.value
            diagnosticLog.record(
                "translation",
                "translate",
                if (projection == null) {
                    "failed"
                } else if (projection.cacheHit) {
                    "cache_hit"
                } else {
                    "success"
                },
                hostId = session.hostId.value,
                sessionId = session.sessionId,
                eventType = "assistant/reasoning",
                seq = candidate.seq,
                errorClass = (result as? DshApiResult.Failure)?.error?.javaClass?.simpleName,
            )
            projection ?: return@forEach
            if (projection.reference.sourceHash != sourceHash) return@forEach
            val translated = runCatching {
                ThinkingTranslationSegmenter.rebuild(candidate.source, projection.translations)
            }.getOrNull()?.takeIf(String::isNotBlank) ?: return@forEach
            _uiState.update { current ->
                if (current.selectedSession != session) return@update current
                val currentSource = current.conversation.firstOrNull { it.key == candidate.key }
                    ?.let(::conversationTranslationSource)
                if (currentSource == null || sha256(currentSource) != sourceHash) return@update current
                current.copy(
                    conversationTranslations = current.conversationTranslations + (
                        candidate.key to ConversationTranslationUi(sourceHash, translated)
                        ),
                )
            }
        }
    }

    private fun conversationTranslationSource(item: ConversationItem): String? = when (item) {
        is ConversationItem.Reasoning -> item.text.takeIf { item.bodyParts.isEmpty() }
        is ConversationItem.ToolCall -> item.summary
        else -> null
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun removeOptimisticMessage(ref: DshSessionRef, key: String) {
        val pending = optimisticUserMessages[ref] ?: return
        pending.removeAll { it.item.key == key }
        if (pending.isEmpty()) optimisticUserMessages.remove(ref)
    }

    private fun updateOptimisticDelivery(
        ref: DshSessionRef,
        key: String,
        status: PromptDeliveryStatus,
    ) {
        val pending = optimisticUserMessages[ref] ?: return
        val index = pending.indexOfFirst { it.item.key == key }
        if (index < 0) return
        pending[index] = pending[index].copy(item = pending[index].item.copy(deliveryStatus = status))
        if (_uiState.value.selectedSession == ref) {
            _uiState.update { it.copy(conversation = conversationWithOptimistic(ref)) }
        }
    }

    private fun applyAppliedSessionUpdate(update: AppliedSessionUpdate) {
        val state = _uiState.value
        if (state.selectedSession != update.ref) return
        if (state.runtimes[update.ref.hostId]?.generation != update.generation) return
        val accumulator = history.getOrPut(update.ref, ::ConversationHistoryAccumulator)
        val appliedEntries = mutableListOf<com.dsh.t.remote.model.DshHistoryEntry>()
        for (entry in update.entries) {
            when (val appendResult = accumulator.appendLive(entry)) {
                is LiveAppendResult.Applied -> appliedEntries += entry

                is LiveAppendResult.Duplicate -> Unit

                is LiveAppendResult.Gap, LiveAppendResult.MissingSequence -> {
                    val targetSeq = update.entries.mapNotNull { it.serverSeq() }.maxOrNull()
                        ?: accumulator.lastSeq()
                        ?: -1L
                    val generation = update.generation
                    historyRefreshes.request(
                        key = HistoryRefreshKey(update.ref, generation),
                        targetSeq = targetSeq,
                        force = appendResult is LiveAppendResult.MissingSequence,
                    )
                    return
                }
            }
        }
        if (appliedEntries.isNotEmpty()) {
            publishAppliedEntries(update.ref, appliedEntries, directEvent = true, persist = false)
        }
    }

    private fun loadModels(ref: DshSessionRef): Job = viewModelScope.launch {
        val startedAt = System.nanoTime()
        val lease = sessionSync.acquireInteractiveRequest(ref.hostId)
        try {
            when (val result = runtimes.models(ref)) {
                is DshApiResult.Success -> {
                    retainedModels[ref] = result.value.options to result.value.current
                    diagnosticLog.record(
                        category = "protocol",
                        operation = "session_models",
                        outcome = "success",
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        durationMs = elapsedMillis(startedAt),
                        count = result.value.options.size,
                    )
                    if (_uiState.value.selectedSession == ref) {
                        _uiState.update {
                            if (
                                it.modelOptions == result.value.options &&
                                it.selectedModel == result.value.current &&
                                !it.isModelLoading
                            ) {
                                it
                            } else {
                                it.copy(
                                    modelOptions = result.value.options,
                                    selectedModel = result.value.current,
                                    isModelLoading = false,
                                    modelError = null,
                                    modelRetrySelection = null,
                                )
                            }
                        }
                    }
                }

                is DshApiResult.Failure -> {
                    diagnosticLog.record(
                        category = "protocol",
                        operation = "session_models",
                        outcome = "failed",
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        durationMs = elapsedMillis(startedAt),
                        errorClass = result.error.javaClass.simpleName,
                    )
                    if (_uiState.value.selectedSession == ref) {
                        _uiState.update {
                            it.copy(
                                isModelLoading = false,
                                modelError = result.error.uiMessage(),
                                modelRetrySelection = null,
                            )
                        }
                    }
                }
            }
        } finally {
            lease.close()
        }
    }

    private fun loadImageIntake(ref: DshSessionRef, loadStoredDraft: Boolean) {
        val requestId = ++imagePolicyRequestCounter
        imagePolicyRequests[ref] = requestId
        val requestedGeneration = _uiState.value.runtimes[ref.hostId]?.generation
        viewModelScope.launch {
            val result = runtimes.describeFileTransfer(ref.hostId, ref.sessionId)
            val current = _uiState.value
            if (current.selectedSession != ref || imagePolicyRequests[ref] != requestId) return@launch
            if (current.runtimes[ref.hostId]?.generation != requestedGeneration) {
                loadImageIntake(ref, loadStoredDraft)
                return@launch
            }
            val description = result.getOrNull()
            val policy = description?.imageIntake?.toUi()
            val status = when {
                result.isFailure -> DshImageIntakeStatus.FAILED
                policy == null -> DshImageIntakeStatus.LEGACY
                policy.modelAcceptsImages -> DshImageIntakeStatus.SUPPORTED
                else -> DshImageIntakeStatus.UNSUPPORTED
            }
            _uiState.update { state ->
                if (state.selectedSession != ref) {
                    state
                } else {
                    state.copy(
                        imageIntake = policy,
                        imageIntakeStatus = status,
                        imageIntakeGeneration = if (result.isSuccess) requestedGeneration else null,
                    )
                }
            }
            if (loadStoredDraft) {
                loadDraft(ref)
            } else {
                revalidatePendingImages(ref)
            }
        }
    }

    private fun loadAgentPresets(ref: DshSessionRef) {
        viewModelScope.launch {
            when (val result = runtimes.listAgentPresets(ref.hostId)) {
                is DshApiResult.Success -> {
                    retainedAgentPresets[ref.hostId] = result.value.presets
                    if (_uiState.value.selectedSession == ref) {
                        _uiState.update { state ->
                            val selected = state.hostData[ref.hostId]?.sessions
                                ?.firstOrNull { it.ref == ref }?.agentPreset
                            if (state.agentPresets == result.value.presets && state.selectedAgentPreset == selected) {
                                state
                            } else {
                                state.copy(
                                    agentPresets = result.value.presets,
                                    selectedAgentPreset = selected,
                                )
                            }
                        }
                    }
                }

                is DshApiResult.Failure -> Unit
            }
        }
    }

    private fun loadDraft(ref: DshSessionRef) {
        val inputRevision = draftInputRevisions[ref] ?: 0L
        viewModelScope.launch {
            val draft = cache.getDraft(ref.hostId.value, ref.sessionId) ?: return@launch
            if (_uiState.value.selectedSession != ref) return@launch
            val images = draft.imageRefs.mapNotNull { image ->
                cache.readDraftImage(ref.hostId.value, image.reference)?.let { bytes ->
                    PendingImageUi(
                        reference = image.reference,
                        mediaType = image.mediaType,
                        name = image.name,
                        bytes = bytes,
                        width = image.width,
                        height = image.height,
                        policyFingerprint = image.policyFingerprint,
                        adapted = image.adapted,
                    )
                }
            }
            _uiState.update { current ->
                if (current.selectedSession != ref) {
                    current
                } else {
                    current.copy(
                        prompt = restoredDraftText(
                            currentText = current.prompt,
                            cachedText = draft.text,
                            requestedAtRevision = inputRevision,
                            currentRevision = draftInputRevisions[ref] ?: 0L,
                        ),
                        pendingImages = if (current.pendingImages.isEmpty()) images else current.pendingImages,
                    )
                }
            }
            revalidatePendingImages(ref)
        }
    }

    private fun revalidatePendingImages(ref: DshSessionRef) {
        val snapshot = _uiState.value
        if (snapshot.selectedSession != ref || snapshot.pendingImages.isEmpty()) return
        if (snapshot.imageIntakeStatus !in setOf(DshImageIntakeStatus.SUPPORTED, DshImageIntakeStatus.LEGACY)) return
        val generation = snapshot.runtimes[ref.hostId]?.generation ?: return
        if (snapshot.imageIntakeGeneration != generation) return
        val limits = snapshot.currentVisualLimits()
        val policy = snapshot.imageIntake.takeIf { snapshot.imageIntakeStatus == DshImageIntakeStatus.SUPPORTED }
        val acceptedMediaTypes = policy?.acceptedMediaTypes
            ?: limits?.mediaTypes
            ?: emptySet()
        val fingerprint = policy?.policyFingerprint
        val perImageMaxBytes = limits?.let {
            minOf(it.maxImageBytes, (it.maxMessageImageBytes / snapshot.pendingImages.size).coerceAtLeast(1))
        } ?: DEFAULT_SELECTED_IMAGE_MAX_BYTES
        val original = snapshot.pendingImages
        viewModelScope.launch(dispatchers.io) {
            val replacementRefs = mutableListOf<Pair<String, String>>()
            val normalized = runCatching {
                selectedImageNormalizationMutex.withLock {
                    original.map { image ->
                        val result = normalizeSelectedImage(
                            bytes = image.bytes,
                            mediaType = image.mediaType,
                            maxBytes = perImageMaxBytes,
                            maxDimension = limits?.maxImageDimension ?: DEFAULT_SELECTED_IMAGE_MAX_DIMENSION,
                            maxPixels = limits?.maxImagePixels ?: DEFAULT_SELECTED_IMAGE_MAX_PIXELS,
                            policyFingerprint = fingerprint,
                            acceptedMediaTypes = acceptedMediaTypes,
                            sourceMaxDimension = policy?.sourceMaxDimension
                                ?: DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION,
                        )
                        val normalizedImage = image.copy(
                            mediaType = result.mediaType,
                            bytes = result.bytes,
                            width = result.width,
                            height = result.height,
                            policyFingerprint = result.policyFingerprint,
                            adapted = image.adapted || result.adapted,
                        )
                        if (result.bytes.contentEquals(image.bytes)) {
                            normalizedImage
                        } else {
                            val newReference = cache.saveDraftImage(ref.hostId.value, result.bytes)
                            replacementRefs += image.reference to newReference
                            normalizedImage.copy(reference = newReference)
                        }
                    }
                }
            }.getOrElse {
                replacementRefs.forEach { (_, replacement) ->
                    cache.deleteDraftImage(ref.hostId.value, replacement)
                }
                return@launch
            }
            val committed = withContext(dispatchers.main) {
                val current = _uiState.value
                val currentFingerprint = current.imageIntake
                    ?.takeIf { current.imageIntakeStatus == DshImageIntakeStatus.SUPPORTED }
                    ?.policyFingerprint
                if (
                    current.selectedSession != ref ||
                    current.runtimes[ref.hostId]?.generation != generation ||
                    current.imageIntakeGeneration != generation ||
                    current.imageIntakeStatus != snapshot.imageIntakeStatus ||
                    currentFingerprint != fingerprint ||
                    current.pendingImages.map { it.reference } != original.map { it.reference }
                ) {
                    return@withContext false
                }
                _uiState.update { it.copy(pendingImages = normalized) }
                val saved = runCatching { saveDraft(ref) }.isSuccess
                if (!saved) {
                    _uiState.update { state ->
                        if (state.selectedSession == ref && state.pendingImages.map { it.reference } == normalized.map { it.reference }) {
                            state.copy(pendingImages = original)
                        } else {
                            state
                        }
                    }
                    showError("无法安全更新图片草稿")
                }
                saved
            }
            if (committed) {
                replacementRefs.forEach { (oldReference, _) ->
                    cache.deleteDraftImage(ref.hostId.value, oldReference)
                }
            } else {
                replacementRefs.forEach { (_, replacement) ->
                    cache.deleteDraftImage(ref.hostId.value, replacement)
                }
            }
        }
    }

    private fun loadPendingFiles(ref: DshSessionRef) {
        fileUploadJob?.cancel()
        fileUploadJob = viewModelScope.launch {
            cache.observeFileUploads(ref.hostId.value, ref.sessionId)
                .flowOn(dispatchers.io)
                .collectLatest { uploads ->
                    if (_uiState.value.selectedSession != ref) return@collectLatest
                    _uiState.update {
                        it.copy(
                            pendingFiles = uploads
                                .filterNot { upload -> upload.state == DshFileUploadState.SENT }
                                .map(DshFileUpload::toPendingFileUi),
                        )
                    }
                }
        }
    }

    private fun scheduleDraftSave() {
        val ref = _uiState.value.selectedSession ?: return
        draftJob?.cancel()
        draftJob = viewModelScope.launch {
            delay(300)
            saveDraft(ref)
        }
    }

    private suspend fun saveDraft(ref: DshSessionRef) {
        val state = _uiState.value
        if (state.selectedSession != ref) return
        if (state.prompt.isBlank() && state.pendingImages.isEmpty()) {
            cache.deleteDraft(ref.hostId.value, ref.sessionId)
        } else {
            cache.saveDraft(
                DshSessionDraft(
                    ref.hostId.value,
                    ref.sessionId,
                    state.prompt,
                    state.pendingImages.map {
                        DshPendingImageRef(
                            reference = it.reference,
                            mediaType = it.mediaType,
                            name = it.name,
                            width = it.width,
                            height = it.height,
                            policyFingerprint = it.policyFingerprint,
                            adapted = it.adapted,
                        )
                    },
                ),
            )
        }
    }

    private suspend fun restoreRejectedDraft(
        ref: DshSessionRef,
        text: String,
        images: List<PendingImageUi>,
        files: List<PendingFileUi>,
        message: String,
        optimisticKey: String? = null,
    ) {
        if (_uiState.value.selectedSession == ref) {
            if (optimisticKey != null) removeOptimisticMessage(ref, optimisticKey)
            _uiState.update {
                it.copy(
                    prompt = text,
                    pendingImages = images,
                    pendingFiles = files,
                    conversation = conversationWithOptimistic(ref),
                    error = message,
                )
            }
            saveDraft(ref)
        }
    }

    private fun scheduleRedundantBlankCleanup(hostId: HostId, data: HostProjectData) {
        if (_uiState.value.runtimes[hostId]?.phase != HostConnectionPhase.ONLINE) return
        blanksPendingArchiveProjection.removeAll { ref ->
            ref.hostId == hostId && (
                ref.sessionId in data.archivedSessionIds ||
                    data.sessions.none { session -> session.ref == ref && session.blank }
                )
        }
        val pendingIds = blanksPendingArchiveProjection
            .asSequence()
            .filter { it.hostId == hostId }
            .map { it.sessionId }
            .toSet()
        data.workspaces.forEach { workspace ->
            if (blankCleanupJobs[workspace.ref]?.isActive == true) return@forEach
            val redundant = redundantBlankSessions(
                hostId = hostId,
                workspace = workspace,
                sessions = data.sessions,
                archivedSessionIds = data.archivedSessionIds + pendingIds,
                preferred = _uiState.value.selectedSession,
            )
            if (redundant.isEmpty()) return@forEach

            lateinit var job: Job
            job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                redundant.forEach { ref ->
                    val startedAt = System.nanoTime()
                    when (val result = runtimes.archiveSession(ref)) {
                        is DshApiResult.Success -> {
                            blanksPendingArchiveProjection += ref
                            diagnosticLog.record(
                                category = "protocol",
                                operation = "blank_session_cleanup",
                                outcome = "success",
                                hostId = ref.hostId.value,
                                sessionId = ref.sessionId,
                                durationMs = elapsedMillis(startedAt),
                            )
                        }

                        is DshApiResult.Failure -> diagnosticLog.record(
                            category = "protocol",
                            operation = "blank_session_cleanup",
                            outcome = "failed",
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            durationMs = elapsedMillis(startedAt),
                            errorClass = result.error.javaClass.simpleName,
                        )
                    }
                }
            }
            blankCleanupJobs[workspace.ref] = job
            job.invokeOnCompletion { blankCleanupJobs.remove(workspace.ref, job) }
            job.start()
        }
    }

    private fun cacheHost(hostId: HostId, data: HostProjectData) {
        if (observedHostIds?.contains(hostId) == false) return
        val workspaceForSession = data.workspaces.flatMap { workspace ->
            workspace.sessionRefs.map { it.sessionId to workspace.ref.workspaceId }
        }.toMap()
        val snapshot = DshCachedHostSnapshot(
            workspaces = data.workspaces.map { workspace ->
                CachedWorkspaceSummary(
                    hostId.value,
                    workspace.ref.workspaceId,
                    workspace.title,
                    workspace.path,
                    workspace.sessionRefs.map { it.sessionId },
                    workspace.createdAt,
                    parseTimestamp(workspace.updatedAt),
                    workspace.rawJson,
                )
            },
            sessions = data.sessions.map { session ->
                CachedSessionSummary(
                    hostId.value,
                    session.ref.sessionId,
                    workspaceForSession[session.ref.sessionId],
                    sessionTreeTitle(session),
                    session.updatedAt,
                    session.running,
                    session.blank,
                    session.ref.sessionId in data.archivedSessionIds,
                    session.parentSessionId,
                    session.cwd,
                    session.agentPreset,
                    session.rawJson,
                )
            },
        )
        cacheWriters.getOrPut(hostId) {
            DshHostCacheWriteScheduler(
                scope = viewModelScope,
                dispatcher = dispatchers.io,
                persist = { delta ->
                    // Summary persistence includes synchronous encryption and fsync after suspended DAO calls.
                    if (delta.workspaces.isNotEmpty()) cache.saveWorkspaceSummaries(delta.workspaces)
                    if (delta.sessions.isNotEmpty()) cache.saveSessionSummaries(delta.sessions)
                },
                onFailure = { error ->
                    diagnosticLog.record(
                        category = "cache",
                        operation = "summary_write",
                        outcome = "failed",
                        hostId = hostId.value,
                        errorClass = error.javaClass.simpleName,
                    )
                },
            )
        }.submit(snapshot)
    }

    private fun prewarmHistoryPreviews(hostId: HostId, data: HostProjectData) {
        historyPrewarmJobs.remove(hostId)?.cancel()
        val archived = data.archivedSessionIds
        val refs = data.sessions.asSequence()
            .filterNot { it.blank || it.ref.sessionId in archived }
            .sortedByDescending { it.updatedAt }
            .map { it.ref }
            .take(HISTORY_PREWARM_SESSION_LIMIT)
            .toList()
        if (refs.isEmpty()) return
        val job = viewModelScope.launch {
            for (ref in refs) {
                if (history.containsKey(ref) || historyPreviews.containsKey(ref)) continue
                val entries = readCachedHistoryPreviewEntries(ref)
                if (entries.isEmpty()) continue
                val preview = withContext(dispatchers.default) {
                    ConversationHistoryAccumulator().apply { append(entries) }
                }
                if (history[ref] == null) historyPreviews[ref] = preview
            }
        }
        historyPrewarmJobs[hostId] = job
        job.invokeOnCompletion { historyPrewarmJobs.remove(hostId, job) }
    }

    private fun loadCachedHost(hostId: HostId) {
        val live = _uiState.value.runtimes[hostId]
        if (live?.phase == HostConnectionPhase.ONLINE && (live.workspaces.isNotEmpty() || live.sessions.isNotEmpty())) return
        viewModelScope.launch {
            val (workspaces, sessions) = withContext(dispatchers.io) {
                cache.listWorkspaceSummaries(hostId.value) to
                    cache.listSessionSummaries(hostId.value, includeArchived = true)
            }
            if (workspaces.isEmpty() && sessions.isEmpty()) return@launch
            val cachedSessions = sessions.map { summary ->
                DshSessionSummary(
                    DshSessionRef(hostId, summary.sessionId),
                    summary.updatedAt,
                    running = false,
                    blank = summary.blank,
                    parentSessionId = summary.parentSessionId,
                    origin = null,
                    cwd = summary.cwd,
                    agentPreset = summary.agentPreset,
                    rawJson = summary.rawJson ?: JSONObject().put("title", summary.title).toString(),
                )
            }
            val byWorkspace = sessions.groupBy { it.workspaceId }
            val cachedWorkspaces = workspaces.map { workspace ->
                DshWorkspace(
                    DshWorkspaceRef(hostId, workspace.workspaceId),
                    workspace.path,
                    workspace.title,
                    (workspace.sessionIds + byWorkspace[workspace.workspaceId].orEmpty().map { it.sessionId })
                        .distinct().map { DshSessionRef(hostId, it) },
                    workspace.createdAt.orEmpty(),
                    workspace.updatedAt.toString(),
                    workspace.rawJson ?: "{}",
                )
            }
            val cachedData = HostProjectData(
                cachedWorkspaces,
                cachedSessions,
                sessions.filter { it.archived }.mapTo(mutableSetOf()) { it.sessionId },
                true,
            )
            _uiState.update { state ->
                val current = state.hostData[hostId]
                if (current != null && !current.fromEncryptedCache) {
                    state
                } else {
                    state.copy(
                        hostData = state.hostData + (hostId to cachedData),
                    ).withProjectTree()
                }
            }
            prewarmHistoryPreviews(hostId, cachedData)
        }
    }

    private fun cacheHistory(
        ref: DshSessionRef,
        beforeSeq: Int?,
        page: com.dsh.t.remote.model.DshSessionHistory,
        expectedHistoryEpoch: String?,
    ) {
        viewModelScope.launch {
            historyCacheMutex.withLock {
                if (beforeSeq == null) {
                    // The foreground latest writer owns just the authoritative response page;
                    // repository layout code seals 128-event segments and caps latest at 256.
                    val persisted = withContext(dispatchers.io) {
                        cache.savePagedHistory(
                            DshHistoryCacheWrite(
                                hostId = ref.hostId.value,
                                sessionId = ref.sessionId,
                                entries = page.entries,
                                hasMore = page.hasMore,
                                projectionsJson = page.projectionsJson,
                                mergeWithLatest = history[ref]?.hasServerBaseline() != true,
                            ),
                            expectedHistoryEpoch = expectedHistoryEpoch,
                        )
                    }
                    if (!persisted) {
                        // Recovery owns this write. Keep the in-memory history visible and leave
                        // authority/cursor advancement to the next local preparation or sync retry.
                        diagnosticLog.record(
                            category = "cache",
                            operation = "history_preview",
                            outcome = "unavailable",
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            phase = "latest_page_persist_deferred",
                            count = page.entries.size,
                        )
                    }
                } else {
                    // Preserve the current older-page request semantics while committing through
                    // the shared segment/latest layout before this background write completes.
                    val entriesJson = withContext(dispatchers.default) {
                        JSONArray().apply {
                            page.entries.forEach { entry ->
                                put(JSONObject().put("event", entry.eventJson).put("view", entry.viewJson))
                            }
                        }.toString()
                    }
                    val persisted = withContext(dispatchers.io) {
                        cache.saveCanonicalHistoryPage(
                            DshHistoryPage(
                                ref.hostId.value,
                                ref.sessionId,
                                beforeSeq.toString(),
                                beforeSeq.toLong(),
                                page.hasMore,
                                entriesJson,
                                page.projectionsJson,
                            ),
                            expectedHistoryEpoch = expectedHistoryEpoch,
                        )
                    }
                    if (!persisted) {
                        // Recovery owns this page. Keep the in-memory view, but do not treat the
                        // older cursor as durably persisted; the recovery worker will retry it.
                        diagnosticLog.record(
                            category = "cache",
                            operation = "history_preview",
                            outcome = "unavailable",
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            phase = "older_page_persist_deferred",
                            count = page.entries.size,
                        )
                    }
                }
            }
        }
    }

    private fun cacheLiveHistory(
        ref: DshSessionRef,
        expectedHistoryEpoch: String?,
        projectionsJson: String? = null,
    ) {
        if (_uiState.value.sessionSyncPlugins[ref.hostId]?.phase == SessionSyncPluginPhase.AVAILABLE) return
        liveHistoryCacheJob?.cancel()
        liveHistoryCacheJob = viewModelScope.launch {
            // This lease comes from the source event or the request that recovered it. Never
            // replace it by rereading the active epoch after the debounce: that would admit an
            // old suffix into a newly replaced namespace.
            delay(LIVE_HISTORY_CACHE_DEBOUNCE_MILLIS)
            val accumulator = history[ref] ?: return@launch
            val liveTail = withContext(dispatchers.default) {
                accumulator.historyEntries().takeLast(HISTORY_CACHE_SEGMENT_SIZE)
            }
            if (liveTail.isEmpty()) return@launch
            historyCacheMutex.withLock {
                val persisted = withContext(dispatchers.io) {
                    // Live events are only a suffix hint. The shared writer merges them with the
                    // encrypted latest page, then performs any necessary 128-event sealing.
                    cache.savePagedHistory(
                        DshHistoryCacheWrite(
                            hostId = ref.hostId.value,
                            sessionId = ref.sessionId,
                            entries = liveTail,
                            hasMore = accumulator.hasMore,
                            projectionsJson = projectionsJson,
                            mergeWithLatest = true,
                        ),
                        expectedHistoryEpoch = expectedHistoryEpoch,
                    )
                }
                if (!persisted) {
                    // A failed suffix hint must not be reported as durable history; the next live
                    // debounce or authoritative sync may retry it.
                    diagnosticLog.record(
                        category = "cache",
                        operation = "history_preview",
                        outcome = "unavailable",
                        hostId = ref.hostId.value,
                        sessionId = ref.sessionId,
                        phase = "live_tail_persist_deferred",
                        count = liveTail.size,
                    )
                }
            }
        }
    }

    /** A missing lease is safe only for a legacy namespace; non-legacy writes then fail closed. */
    private suspend fun captureHistoryEpochLease(ref: DshSessionRef): String? = try {
        withContext(dispatchers.io) { cache.activeHistoryEpoch(ref.hostId.value) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * The first-screen path reads just the independently encrypted preview file. It intentionally
     * does not inspect Room, old body blobs, headers, models, drafts, attachments, or the network.
     */
    private suspend fun readCachedHistoryPreview(
        ref: DshSessionRef,
        tracePreview: Boolean = true,
    ): CachedHistoryPreview? {
        val readStartedAt = System.nanoTime()
        val preview = withContext(dispatchers.io) {
            if (tracePreview) recordPreviewStage(ref, "preview_io_dispatch", readStartedAt)
            cache.readHistoryPreview(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                onStage = if (tracePreview) { stage -> recordPreviewReadStage(ref, stage) } else null,
            )
        }
        if (tracePreview) recordPreviewStage(ref, "preview_read", readStartedAt, preview?.let { 1 } ?: 0)
        preview ?: return null
        val decodeStartedAt = System.nanoTime()
        val entries = withContext(dispatchers.default) {
            decodeHistoryEntriesJson(preview.entriesJson).takeLast(HISTORY_PREVIEW_EVENT_LIMIT)
        }
        if (tracePreview) {
            recordPreviewStage(ref, "preview_decode", decodeStartedAt, entries.size)
            recordToolReferenceCounts(ref, entries, preview = true)
        }
        return CachedHistoryPreview(preview, entries)
    }

    /** Opens the legacy/full cache only after preview content has already been published. */
    private suspend fun readCachedHistoryTail(ref: DshSessionRef): CachedHistoryTail? {
        val snapshot = withContext(dispatchers.io) {
            cache.getHistoryPageSnapshot(ref.hostId.value, ref.sessionId, "latest")
        } ?: return null
        return withContext(dispatchers.default) {
            // Legacy writers could leave a large complete history under `latest`. Keep the
            // hydration window bounded even when that page is not in the segment layout.
            val latestPage = decodeCachedHistoryPage(
                snapshot.page,
                tailLimit = HISTORY_CACHE_LATEST_EVENT_LIMIT,
            )
            val entries = latestPage.entries.map { it.entry }
            recordToolReferenceCounts(ref, entries, preview = false)
            CachedHistoryTail(
                latestEntries = entries,
                latestPage = latestPage,
                headers = snapshot.headers,
                projectionsJson = snapshot.page.projectionsJson,
            )
        }
    }

    /** First-screen diagnostics only; background prewarming must not flood the log. */
    private suspend fun recordToolReferenceCounts(ref: DshSessionRef, entries: List<DshHistoryEntry>, preview: Boolean) {
        val startedAt = System.nanoTime()
        val counts = withContext(dispatchers.default) { historyToolReferenceCounts(entries) }
        recordPreviewStage(ref, if (preview) "preview_tool_nodes" else "tail_tool_nodes", startedAt, counts.tools)
        recordPreviewStage(ref, if (preview) "preview_tool_refs" else "tail_tool_refs", startedAt, counts.references)
        if (counts.incomplete) recordPreviewStage(ref, "tool_ref_probe_incomplete", startedAt, 1)
    }

    /** First-screen diagnostics only; background prewarming must not flood the log. */
    private fun recordPreviewStage(ref: DshSessionRef, phase: String, startedAt: Long, count: Int? = null) {
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            phase = phase,
            durationMs = elapsedMillis(startedAt),
            count = count,
        )
    }

    /** Repository stages are bounded timing categories and contain no history-derived content. */
    private fun recordPreviewReadStage(ref: DshSessionRef, stage: HistoryPreviewReadMetric) {
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            phase = stage.phase.diagnosticPhase,
            durationMs = stage.durationMs,
            reasonCode = stage.reasonCode,
        )
    }

    private fun beginHistoryFirstFrameMeasurement(ref: DshSessionRef, loadEpoch: Long) {
        val key = HistoryFirstFrameKey(ref, loadEpoch)
        val measurement = HistoryFirstFrameMeasurement(System.nanoTime())
        historyFirstFrameMeasurements.clear()
        activeHistoryFirstFrameKeys.clear()
        historyFirstFrameMeasurements[key] = measurement
        activeHistoryFirstFrameKeys[ref] = key
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "received",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            generation = loadEpoch,
            phase = "open_start",
            durationMs = 0L,
        )
    }

    /** Records view-model publication separately from the renderer-owned draw completion. */
    private fun recordPreviewPublished(
        ref: DshSessionRef,
        loadEpoch: Long,
        previewStartedAt: Long,
        count: Int,
    ) {
        val measurement = historyFirstFrameMeasurements[HistoryFirstFrameKey(ref, loadEpoch)]
        measurement?.previewPublished?.set(true)
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            generation = loadEpoch,
            phase = "preview_published",
            durationMs = elapsedMillis(
                measurement?.openedAtNanos ?: previewStartedAt,
            ),
            count = count,
        )
    }

    /**
     * Called only from a drawWithContent modifier attached to a visible user/assistant body.
     * drawContent has already completed, so loading, tool, and cache-status UI cannot trigger it.
     * The atomic latch keeps recomposition and repeated draw passes to one row.
     */
    internal fun historyFirstFrameLoadEpoch(ref: DshSessionRef): Long? = activeHistoryFirstFrameKeys[ref]?.loadEpoch

    internal fun recordFirstReadableHistoryDraw(ref: DshSessionRef, loadEpoch: Long) {
        val key = HistoryFirstFrameKey(ref, loadEpoch)
        if (activeHistoryFirstFrameKeys[ref] != key || _uiState.value.selectedSession != ref) return
        val measurement = historyFirstFrameMeasurements[key] ?: return
        if (!measurement.previewPublished.get()) return
        if (!measurement.firstReadableDrawRecorded.compareAndSet(false, true)) return
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            generation = loadEpoch,
            phase = "first_readable_draw",
            durationMs = elapsedMillis(measurement.openedAtNanos),
            count = 1,
        )
        measurement.firstReadableDrawn.complete(Unit)
    }

    private suspend fun awaitFirstReadableHistoryDraw(ref: DshSessionRef, loadEpoch: Long) {
        val key = HistoryFirstFrameKey(ref, loadEpoch)
        if (activeHistoryFirstFrameKeys[ref] != key) return
        val measurement = historyFirstFrameMeasurements[key] ?: return
        withTimeoutOrNull(FIRST_READABLE_DRAW_WAIT_MILLIS) {
            measurement.firstReadableDrawn.await()
        }
    }

    private suspend fun readCachedHistorySegmentBefore(
        ref: DshSessionRef,
        beforeSeq: Long,
    ): DshSessionHistory? {
        val page = withContext(dispatchers.io) {
            val headers = cache.listHistoryPageHeaders(ref.hostId.value, ref.sessionId)
            val selected = previousCachedHistorySegment(headers, beforeSeq) ?: return@withContext null
            val snapshot = cache.getHistoryPageSnapshot(ref.hostId.value, ref.sessionId, selected.pageKey)
                ?: return@withContext null
            snapshot.page to selected.hasMore
        } ?: return null
        return withContext(dispatchers.default) {
            val entries = decodeCachedHistoryEntries(page.first)
            entries.takeIf { it.isNotEmpty() }?.let {
                DshSessionHistory(
                    entries = it,
                    hasMore = page.second,
                    projectionsJson = null,
                )
            }
        }
    }

    private suspend fun readCachedHistoryWindow(
        ref: DshSessionRef,
        tail: CachedHistoryTail,
        minimumRounds: Int,
        onWindow: suspend (CachedHistoryWindow) -> Boolean,
    ): CachedHistoryWindowResult {
        val window = HydratedHistoryWindowAccumulator(
            latestPage = tail.latestPage,
            minimumRounds = minimumRounds,
        )
        var roundCount = window.userRoundCount
        var beforeSeq = tail.latestPage.minSequence
        var previous = beforeSeq?.let { previousCachedHistorySegment(tail.headers, it) }
        var cachedPageHasMore = false
        val visitedPageKeys = mutableSetOf<String>()
        val latestHeaderHasMore = tail.headers.singleOrNull { it.pageKey == "latest" }?.hasMore == true
        fun currentWindow(): CachedHistoryWindow = CachedHistoryWindow(
            window.entries(),
            hasMore = previous != null || cachedPageHasMore || latestHeaderHasMore,
        )

        // The full latest body replaces the compact preview before an older encrypted page is
        // opened. Every later callback represents one bounded three-page local batch.
        var result = CachedHistoryWindowResult(
            window = currentWindow(),
            userRoundCount = roundCount,
            completion = if (roundCount >= minimumRounds) {
                CachedHistoryWindowCompletion.THREE_ROUND_EVENTS_READY
            } else {
                CachedHistoryWindowCompletion.CACHE_EXHAUSTED
            },
        )
        if (!onWindow(result.window)) return result
        while (previous != null && roundCount < minimumRounds) {
            var pagesRead = 0
            var batchEntryCount = 0
            while (
                previous != null &&
                roundCount < minimumRounds &&
                pagesRead < INITIAL_CONVERSATION_MAX_OLDER_PAGES &&
                batchEntryCount < INITIAL_CONVERSATION_MAX_EVENTS
            ) {
                val selected = previous
                if (!visitedPageKeys.add(selected.pageKey)) {
                    previous = null
                    break
                }
                // Canonical segment selection computes `hasMore` from neighboring cached keys;
                // a legacy cursor page additionally carries the server continuation bit.
                cachedPageHasMore = cachedPageHasMore ||
                    (selected.hasMore && !selected.pageKey.startsWith("segment:"))
                val page = withContext(dispatchers.io) {
                    cache.getHistoryPage(ref.hostId.value, ref.sessionId, selected.pageKey)
                }
                if (page == null) {
                    previous = null
                    break
                }
                val olderPage = withContext(dispatchers.default) {
                    decodeCachedHistoryPage(
                        page,
                        tailLimit = (INITIAL_CONVERSATION_MAX_EVENTS - batchEntryCount).coerceAtLeast(1),
                    )
                }
                if (olderPage.entries.isEmpty()) {
                    previous = null
                    break
                }
                window.addOlderPage(olderPage)
                roundCount = window.userRoundCount
                pagesRead++
                batchEntryCount += olderPage.entries.size
                beforeSeq = olderPage.minSequence
                previous = beforeSeq?.let { previousCachedHistorySegment(tail.headers, it) }
            }
            result = CachedHistoryWindowResult(
                window = currentWindow(),
                userRoundCount = roundCount,
                completion = if (roundCount >= minimumRounds) {
                    CachedHistoryWindowCompletion.THREE_ROUND_EVENTS_READY
                } else {
                    CachedHistoryWindowCompletion.CACHE_EXHAUSTED
                },
            )
            if (!onWindow(result.window)) return result
            if (roundCount >= minimumRounds || previous == null) break
            // A dense tool page can consume one batch without completing a user round. Yield so
            // the next bounded batch can continue walking the local cache chain.
            yield()
        }
        return result
    }

    /** Reports only local event-window completion; body references may still need separate hydration. */
    private fun recordCachedHistoryWindowCompletion(
        ref: DshSessionRef,
        loadEpoch: Long,
        result: CachedHistoryWindowResult,
    ) {
        val measurement = historyFirstFrameMeasurements[HistoryFirstFrameKey(ref, loadEpoch)]
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            generation = loadEpoch,
            phase = when (result.completion) {
                CachedHistoryWindowCompletion.THREE_ROUND_EVENTS_READY -> "local_three_round_events_ready"
                CachedHistoryWindowCompletion.CACHE_EXHAUSTED -> "local_cache_exhausted"
            },
            durationMs = measurement?.let { elapsedMillis(it.openedAtNanos) },
            count = result.window.entries.size,
        )
    }

    private suspend fun verifyLocalCachedHistoryBodies(
        ref: DshSessionRef,
        loadEpoch: Long,
        entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
        isCurrentLoad: () -> Boolean,
    ) {
        val projectedItems = withContext(dispatchers.default) {
            ConversationHistoryParser.parse(entries)
        }
        val bodies = cachedBodyReferencesForHistoryItems(projectedItems)
        if (!isCurrentLoad()) return

        // This store method only reads the manifest and encrypted chunks. It has no remote loader,
        // so an unavailable body remains a snippet/UI fallback and is never repaired here.
        val verifications = withContext(dispatchers.io) {
            bodies.map { body ->
                cache.textBodyStore().verifyLocalBody(ref, body)
            }
        }
        if (!isCurrentLoad()) return
        val completeBodyCount = verifications.count { it is DshLocalBodyVerificationResult.Complete }
        val ready = shouldRecordLocalThreeRoundBodies(
            requestedRef = ref,
            requestedLoadEpoch = loadEpoch,
            selectedRef = _uiState.value.selectedSession,
            activeLoadEpoch = historyFirstFrameLoadEpoch(ref),
            bodyCount = bodies.size,
            completeBodyCount = completeBodyCount,
        )
        val measurement = historyFirstFrameMeasurements[HistoryFirstFrameKey(ref, loadEpoch)]
        diagnosticLog.record(
            category = "cache",
            operation = "history_preview",
            outcome = if (ready) "success" else "unavailable",
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            generation = loadEpoch,
            phase = if (ready) "local_three_round_bodies_ready" else "local_three_round_bodies_unavailable",
            durationMs = measurement?.let { elapsedMillis(it.openedAtNanos) },
            count = verifications.sumOf { it.verifiedChunkCount },
            reasonCode = if (ready) {
                null
            } else if (bodies.isEmpty()) {
                "no_body_refs"
            } else {
                "incomplete_body"
            },
        )
    }

    private suspend fun readCachedHistoryPreviewEntries(
        ref: DshSessionRef,
    ): List<com.dsh.t.remote.model.DshHistoryEntry> = readCachedHistoryPreview(ref, tracePreview = false)?.entries.orEmpty()

    private fun persistTreeState() {
        val state = _uiState.value
        val selectedHost = state.selectedHostId
        val workspaceId = state.projectTree?.projects?.firstOrNull { it.key == state.expandedProjectKey }?.ref?.workspaceId
        viewModelScope.launch {
            cache.saveUiSnapshot(
                DshUiSnapshot(
                    selectedHost?.value,
                    selectedHost?.value,
                    workspaceId,
                    if (state.sortMode == SessionTreeSort.MANUAL) DshSortMode.MANUAL else DshSortMode.RECENT,
                ),
            )
        }
    }

    private fun showError(message: String) {
        _uiState.update { it.copy(error = message) }
    }

    private fun fallbackModelForHost(hostId: HostId): DshModelSelection? = _uiState.value.runtimes[hostId]?.defaultModelSelection()

    private fun elapsedMillis(startedAtNanos: Long): Long = ((System.nanoTime() - startedAtNanos) / 1_000_000L).coerceAtLeast(0L)

    private fun DshHomeUiState.withProjectTree(): DshHomeUiState {
        val hostId = selectedHostId ?: return copy(projectTree = null)
        val data = hostData[hostId] ?: HostProjectData()
        return copy(
            projectTree = projectSessionTree(
                hostId,
                data.workspaces,
                data.sessions,
                data.archivedSessionIds,
                SessionTreeOptions(
                    includeArchived = includeArchived,
                    expandedProjectKey = expandedProjectKey,
                    expandedSessionProjectKey = expandedSessionProjectKey,
                    sort = sortMode,
                    manualProjectOrder = data.workspaces.map { it.ref.workspaceId },
                    manualSessionOrder = data.workspaces.associate { workspace ->
                        workspace.ref.workspaceId to workspace.sessionRefs.map { it.sessionId }
                    },
                ),
            ),
        )
    }

    private fun DshDirectoryListing.toUi() = DirectoryBrowserUi(
        visible = true,
        loading = false,
        path = path,
        home = home,
        crumbs = crumbs,
        entries = entries,
        truncated = truncated,
    )

    private companion object {
        const val LIVE_HISTORY_CACHE_DEBOUNCE_MILLIS = 250L
        const val HOST_CONNECTION_CONCURRENCY = 2
        const val MODEL_SELECTION_LONG_WAIT_MILLIS = 3_000L
        const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        val SUPPORTED_IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    }
}

private fun DshApiError.uiMessage(): String = when (this) {
    is DshApiError.Transport -> when {
        statusCode == 404 && operation == "mobile.sessionDelta" -> "会话增量同步接口不可用（HTTP 404）"
        statusCode == 404 && operation?.startsWith("subagent.") == true -> "子代理接口不可用：$operation（HTTP 404）"
        statusCode != null && operation != null -> "$operation 请求失败（HTTP $statusCode）"
        else -> message
    }

    is DshApiError.Protocol -> message

    is DshApiError.Rpc -> message

    is DshApiError.HostMismatch -> "请求被路由到了错误主机"
}.replace(Regex("[\\r\\n]+"), " ").take(240)

internal fun interactionResponseUnavailableMessage(
    hostDisplayName: String,
    phase: HostConnectionPhase?,
): String? = when (phase) {
    HostConnectionPhase.ONLINE -> null

    HostConnectionPhase.CONNECTING, HostConnectionPhase.RECONNECTING ->
        "$hostDisplayName 正在重连，操作尚未发送，请稍后重试"

    else -> "$hostDisplayName 当前离线，操作尚未发送，请先重连"
}

private fun DshApiError.isMissingSessionDeltaRoute(): Boolean = this is DshApiError.Transport && statusCode == 404 && operation == "mobile.sessionDelta"

private fun parseTimestamp(value: String): Long = value.toLongOrNull()
    ?: runCatching { java.time.Instant.parse(value).toEpochMilli() }.getOrDefault(0L)

private fun parseImageLimits(projectionsJson: String?): DshImageLimitsUi? = runCatching {
    val root = projectionsJson?.let(::JSONObject) ?: return@runCatching null
    val limits = root.optJSONObject("values")?.optJSONObject("imageLimits") ?: return@runCatching null
    val mediaTypes = limits.optJSONArray("mediaTypes") ?: JSONArray()
    DshImageLimitsUi(
        maxImageBytes = limits.getInt("maxImageBytes"),
        maxImagesPerMessage = limits.getInt("maxImagesPerMessage"),
        maxMessageImageBytes = limits.getInt("maxMessageImageBytes"),
        maxImagePixels = limits.getLong("maxImagePixels"),
        maxImageDimension = limits.getInt("maxImageDimension"),
        mediaTypes = buildSet {
            for (index in 0 until mediaTypes.length()) {
                mediaTypes.optString(index).takeIf { it.isNotBlank() }?.let(::add)
            }
        },
    )
}.getOrNull()

internal fun parseSessionProjection(projectionsJson: String?): SessionProjectionUi = runCatching {
    val root = projectionsJson?.let(::JSONObject) ?: return@runCatching SessionProjectionUi()
    val values = root.optJSONObject("values") ?: root
    val planJson = values.optJSONObject("plan")
    val goalAvailable = values.has("goal")
    val goalJson = values.optJSONObject("goal")
    val pressureJson = values.optJSONObject("contextPressure")
    val statsJson = values.optJSONObject("sessionStats")
    val todosJson = values.optJSONArray("todos")
    val permissionsJson = values.optJSONObject("permissions")
    val permissionOptionsJson = permissionsJson?.optJSONArray("options")
    SessionProjectionUi(
        plan = if (planJson == null) {
            DshPlanProjectionUi()
        } else {
            DshPlanProjectionUi(
                available = true,
                active = planJson.optBoolean("active", false),
                pending = planJson.optBoolean("pending", false),
            )
        },
        goal = parseGoalProjection(goalAvailable, goalJson),
        contextPressure = pressureJson?.let {
            DshContextPressureUi(
                pressureTokens = it.optionalLong("pressureTokens"),
                projectedTokens = it.optionalLong("projectedTokens"),
                contextWindow = it.optionalLong("contextWindow"),
            )
        },
        sessionStats = statsJson?.let {
            DshSessionStatsUi(
                turns = it.optLong("turns", 0),
                steps = it.optLong("steps", 0),
                llmMs = it.optLong("llmMs", 0),
                toolMs = it.optLong("toolMs", 0),
            )
        },
        todos = parseProjectedTodos(todosJson),
        permissionPreset = permissionsJson?.optString("currentValue")?.takeIf { it.isNotBlank() },
        permissionOptions = buildList {
            if (permissionOptionsJson != null) {
                for (index in 0 until permissionOptionsJson.length()) {
                    permissionOptionsJson.optJSONObject(index)?.optString("value")
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::add)
                }
            }
        },
    )
}.getOrDefault(SessionProjectionUi())

internal fun parseGoalProjection(available: Boolean, projection: JSONObject?): DshGoalProjectionUi {
    if (!available) return DshGoalProjectionUi()
    val goal = projection?.optJSONObject("goal")
    val phase = goal?.optString("phase")?.takeIf {
        it == "active" || it == "paused" || it == "blocked" || it == "complete"
    }
    return DshGoalProjectionUi(
        available = true,
        id = goal?.optString("id")?.takeIf { it.isNotBlank() },
        revision = goal?.optInt("revision")?.takeIf { it > 0 },
        objective = goal?.optString("objective")?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_GOAL_OBJECTIVE_CHARS),
        phase = phase,
        roundsStarted = projection?.optInt("roundsStarted", 0)?.coerceAtLeast(0) ?: 0,
        maxGoalRounds = goal?.optInt("maxGoalRounds")?.takeIf { it > 0 },
    )
}

internal fun reduceSessionProjection(
    current: SessionProjectionUi,
    entry: com.dsh.t.remote.model.DshHistoryEntry,
): SessionProjectionUi = runCatching {
    val event = JSONObject(entry.eventJson)
    when (event.optString("type")) {
        "goal/change" -> {
            val data = event.optJSONObject("data")
            if (data?.optString("kind") == "goal/change" && data.has("goal")) {
                current.copy(goal = parseGoalProjection(available = true, projection = data))
            } else {
                current
            }
        }

        "todo/write" -> current.copy(
            todos = parseProjectedTodos(event.optJSONObject("data")?.optJSONArray("todos")),
        )

        "permission/preset" -> current.copy(
            permissionPreset = event.optJSONObject("data")?.optString("preset")
                ?.takeIf { it.isNotBlank() }
                ?: current.permissionPreset,
        )

        "turn/start" -> current.copy(
            todos = emptyList(),
            runningTurn = event.runningTurnOrNull(),
        )

        "turn/end" -> {
            val endedTurn = event.turnNumberOrNull()
            if (endedTurn == null || current.runningTurn?.turn == endedTurn) {
                current.copy(runningTurn = null)
            } else {
                current
            }
        }

        else -> current
    }
}.getOrDefault(current)

/** Reconstruct only the transient running-turn boundary without replaying durable projections. */
internal fun SessionProjectionUi.withRunningTurnFrom(
    entries: Iterable<com.dsh.t.remote.model.DshHistoryEntry>,
): SessionProjectionUi {
    var runningTurn: DshRunningTurnUi? = null
    entries.forEach { entry ->
        runCatching { JSONObject(entry.eventJson) }.getOrNull()?.let { event ->
            when (event.optString("type")) {
                "turn/start" -> runningTurn = event.runningTurnOrNull()

                "turn/end" -> {
                    val endedTurn = event.turnNumberOrNull()
                    if (endedTurn == null || runningTurn?.turn == endedTurn) runningTurn = null
                }
            }
        }
    }
    return copy(runningTurn = runningTurn)
}

private fun JSONObject.turnNumberOrNull(): Long? = optJSONObject("data")?.let { data ->
    if (data.has("turn")) data.optLong("turn") else null
}

private fun JSONObject.runningTurnOrNull(): DshRunningTurnUi? = turnNumberOrNull()?.let { turn ->
    DshRunningTurnUi(
        turn = turn,
        startedAtMillis = optLong("time").takeIf { has("time") && it > 0L },
    )
}

private fun parseProjectedTodos(values: JSONArray?): List<ConversationTodoItem> {
    if (values == null) return emptyList()
    return buildList {
        for (index in 0 until minOf(values.length(), MAX_PROJECTED_TODOS)) {
            val item = values.optJSONObject(index) ?: continue
            val content = item.optString("content").trim().take(MAX_PROJECTED_TODO_CHARS)
            if (content.isBlank()) continue
            val status = when (item.optString("status")) {
                "pending" -> ConversationTodoStatus.PENDING
                "in_progress" -> ConversationTodoStatus.IN_PROGRESS
                "completed" -> ConversationTodoStatus.COMPLETED
                else -> continue
            }
            add(ConversationTodoItem(content = content, status = status))
        }
    }
}

internal fun decodeCachedHistoryEntries(
    page: DshHistoryPage,
    tailLimit: Int? = null,
): List<com.dsh.t.remote.model.DshHistoryEntry> = runCatching {
    require(tailLimit == null || tailLimit > 0)
    val array = JSONArray(page.entriesJson)
    val firstIndex = tailLimit?.let { (array.length() - it).coerceAtLeast(0) } ?: 0
    buildList {
        for (index in firstIndex until array.length()) {
            val item = array.getJSONObject(index)
            add(
                com.dsh.t.remote.model.DshHistoryEntry(
                    item.getString("event"),
                    item.optString("view").takeIf { it.isNotBlank() && it != "null" },
                ),
            )
        }
    }
}.getOrDefault(emptyList())

private fun decodeCachedHistoryPage(
    page: DshHistoryPage,
    tailLimit: Int? = null,
): CachedHistoryPageMetadata = decodeCachedHistoryEntries(page, tailLimit)
    .toCachedHistoryPageMetadata()

private fun List<com.dsh.t.remote.model.DshHistoryEntry>.toCachedHistoryPageMetadata(): CachedHistoryPageMetadata = CachedHistoryPageMetadata(
    mapIndexed { inputOrder, entry ->
        val event = runCatching { JSONObject(entry.eventJson) }.getOrNull()
        val sequence = event?.optLong("seq", Long.MIN_VALUE)?.takeUnless { it == Long.MIN_VALUE }
        val normalizedType = event?.cachedHistoryType()?.lowercase()
        val cachedSource = event?.cachedHistorySource()
        CachedHistoryEntryMetadata(
            entry = entry,
            sequence = sequence,
            identity = sequence?.let { "seq:$it" }
                ?: "raw:${entry.eventJson}\u0000${entry.viewJson.orEmpty()}",
            isUserRound = (
                normalizedType == "user/message" ||
                    normalizedType == "message/user" ||
                    normalizedType?.endsWith("/user-message") == true
                ) &&
                (cachedSource == null || cachedSource.kind.equals("user", ignoreCase = true)),
            inputOrder = inputOrder,
        )
    },
)

private fun JSONObject.cachedHistoryType(): String? = (opt("type") as? String)?.takeIf { it.isNotBlank() }
    ?: (opt("eventType") as? String)?.takeIf { it.isNotBlank() }
    ?: (opt("kind") as? String)?.takeIf { it.isNotBlank() }

private data class CachedHistorySource(val kind: String?)

private fun JSONObject.cachedHistorySource(): CachedHistorySource? {
    val envelopes = listOfNotNull(
        optJSONObject("body"),
        optJSONObject("data"),
        optJSONObject("message"),
        this,
    )
    for (envelope in envelopes) {
        val message = envelope.optJSONObject("message")
        if (message?.has("source") == true) {
            return CachedHistorySource(message.optJSONObject("source")?.optString("kind"))
        }
        if (envelope.has("source")) {
            return CachedHistorySource(envelope.optJSONObject("source")?.optString("kind"))
        }
    }
    return null
}

internal fun shouldScheduleAuthoritativeBlankCleanup(
    dataChanged: Boolean,
    lastProcessedGeneration: Long?,
    currentGeneration: Long,
): Boolean = dataChanged || lastProcessedGeneration != currentGeneration

private const val MAX_PROJECTED_TODOS = 100
private const val MAX_PROJECTED_TODO_CHARS = 480
private const val MAX_GOAL_OBJECTIVE_CHARS = 1_024
private const val INITIAL_CONVERSATION_ROUNDS = 3
private const val INITIAL_CONVERSATION_MAX_EVENTS = HISTORY_CACHE_SEGMENT_SIZE * 5
private const val INITIAL_CONVERSATION_MAX_OLDER_PAGES = 3
private const val FIRST_READABLE_DRAW_WAIT_MILLIS = 250L
private const val HISTORY_PREWARM_SESSION_LIMIT = 8
private const val SESSION_PROJECTION_LOG_TAG = "DshSessionProjection"
private const val SESSION_SYNC_LOG_TAG = "DshSessionSync"

private fun JSONObject.optionalLong(name: String): Long? = if (!has(name) || isNull(name)) null else optLong(name)

private fun com.dsh.t.remote.model.DshHistoryEntry.serverSeq(): Long? = runCatching {
    JSONObject(eventJson).optLong("seq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
}.getOrNull()

private fun com.dsh.t.remote.model.DshSessionHistory.endedWithFailure(): Boolean = entries.asReversed()
    .firstNotNullOfOrNull { entry ->
        runCatching {
            val event = JSONObject(entry.eventJson)
            if (event.optString("type") != "turn/end") return@runCatching null
            event.optJSONObject("data")?.optJSONObject("reason")?.optString("kind") == "error"
        }.getOrNull()
    } ?: false

private fun Any.acceptedOrSelf(): Boolean = when (this) {
    is Boolean -> this
    is com.dsh.t.remote.model.DshAcceptedResult -> accepted
    else -> false
}
