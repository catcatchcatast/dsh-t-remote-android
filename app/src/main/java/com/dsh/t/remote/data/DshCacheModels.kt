package com.dsh.t.remote.data

import com.dsh.t.remote.filetransfer.AttachmentHandling
import com.dsh.t.remote.model.DshHistoryEntry
import org.json.JSONArray
import org.json.JSONObject


enum class DshSortMode {
    RECENT,
    MANUAL,
}

data class DshUiSnapshot(
    val selectedHostId: String? = null,
    val expandedHostId: String? = null,
    val expandedWorkspaceId: String? = null,
    val sortMode: DshSortMode = DshSortMode.RECENT,
    val scrollAnchor: String? = null,
)

data class DshWorkspaceSummary(
    val hostId: String,
    val workspaceId: String,
    val title: String,
    val path: String,
    val sessionIds: List<String> = emptyList(),
    val createdAt: String? = null,
    val updatedAt: Long = 0L,
    val rawJson: String? = null,
    val lastSeenAt: Long = System.currentTimeMillis(),
)

data class DshSessionSummary(
    val hostId: String,
    val sessionId: String,
    val workspaceId: String? = null,
    val title: String? = null,
    val updatedAt: Long = 0L,
    val running: Boolean = false,
    val blank: Boolean = false,
    val archived: Boolean = false,
    val parentSessionId: String? = null,
    val cwd: String? = null,
    val agentPreset: String? = null,
    val rawJson: String? = null,
    val lastSeenAt: Long = System.currentTimeMillis(),
)

data class DshHistoryPage(
    val hostId: String,
    val sessionId: String,
    val pageKey: String,
    val beforeSeq: Long? = null,
    val hasMore: Boolean = false,
    val entriesJson: String,
    val projectionsJson: String? = null,
    val fetchedAt: Long = System.currentTimeMillis(),
)

/** One bounded write shared by live, foreground, and coordinator history writers. */
data class DshHistoryCacheWrite(
    val hostId: String,
    val sessionId: String,
    val entries: List<DshHistoryEntry>,
    val hasMore: Boolean,
    val projectionsJson: String? = null,
    /** Foreground legacy writers retain the encrypted suffix they have not authoritatively replaced. */
    val mergeWithLatest: Boolean = false,
    val fetchedAt: Long = System.currentTimeMillis(),
)

/** One fresh, cursor-free baseline that can be published with its matching sync state. */
data class DshHistoryEpochBaseline(
    val cacheWrite: DshHistoryCacheWrite,
    val syncState: DshSessionSyncState,
)

/** Opaque handle for an encrypted, restart-resumable history-epoch replacement. */
data class DshHistoryEpochPreparation(
    val hostId: String,
    val historyEpoch: String,
    val token: String,
)

/** Small independently encrypted first-screen payload; its source is verified in the background. */
data class DshHistoryPreview(
    val hostId: String,
    val sessionId: String,
    val entriesJson: String,
    val projectionsJson: String?,
    val sourceVersion: String,
    /** `1` proves that every indexed page follows the shared segment/latest layout. */
    val layoutVersion: Int,
    val createdAt: Long,
)

/** Result of one restart-safe, local-only legacy cache preparation pass. */
data class DshHistoryPreviewPreparation(
    val total: Int,
    val completed: Int,
    val failed: Int,
    val skipped: Int,
    val elapsedMillis: Long,
    /** Owners retained unchanged because one legacy encrypted page exceeded the preparation cap. */
    val oversized: Int = 0,
)

data class DshHistoryOwner(
    val hostId: String,
    val sessionId: String,
)

/** A same-owner recovery read together with the opaque revision that must still match at commit. */
data class DshRecoveryHistorySlice(
    val recoveryPage: DshHistoryPage,
    val latestPage: DshHistoryPage?,
    val syncState: DshSessionSyncState?,
    val revision: String,
)

/** A recovery CAS mismatch is normal concurrent work, never a corrupt-history signal. */
sealed interface DshRecoveredHistoryCommit {
    object Committed : DshRecoveredHistoryCommit

    object Stale : DshRecoveredHistoryCommit
}

/** One bounded remote page used by the independent authoritative cache repair path. */
data class DshHistoryRepairPage(
    val requestedBeforeSeq: Long?,
    val hasMore: Boolean,
    val entries: List<DshHistoryEntry>,
    val projectionsJson: String? = null,
)

enum class DshHistoryRepairProbeStatus {
    NO_CACHED_OWNER,
    HEALTHY,
    NEEDS_REPAIR,
    REPAIR_IN_PROGRESS,
}

/** Cheap metadata probe result; the body is opened only by an explicit repair attempt. */
data class DshHistoryRepairProbe(
    val owner: DshHistoryOwner,
    val status: DshHistoryRepairProbeStatus,
    val revision: String? = null,
    val canonicalPageCount: Int = 0,
    val reasonCode: String? = null,
)

data class DshHistoryRepairStagedPage(
    val requestedBeforeSeq: Long?,
    val hasMore: Boolean,
    val entriesRef: String,
    val projectionsRef: String?,
    val firstSequence: Long,
    val lastSequence: Long,
    val entryCount: Int,
)

/** Encrypted manifest metadata for restart-safe, non-Room repair staging. */
data class DshHistoryRepairStaging(
    val owner: DshHistoryOwner,
    val expectedRevision: String,
    val attemptId: String,
    val pages: List<DshHistoryRepairStagedPage> = emptyList(),
    /** Active history namespace captured before the first remote repair page is requested. */
    val historyEpoch: String = "legacy",
)

sealed interface DshHistoryRepairCommit {
    data object Committed : DshHistoryRepairCommit

    data object Stale : DshHistoryRepairCommit
}

sealed interface DshHistoryRepairResult {
    data object NoCachedOwner : DshHistoryRepairResult

    data object Healthy : DshHistoryRepairResult

    data object RepairInProgress : DshHistoryRepairResult

    data class Repaired(
        val pageCount: Int,
        val eventCount: Int,
    ) : DshHistoryRepairResult

    data class NetworkFailure(val cause: Throwable) : DshHistoryRepairResult

    data class Stale(val staging: DshHistoryRepairStaging) : DshHistoryRepairResult

    data class Failed(
        val reasonCode: String,
        val cause: Throwable,
        val staging: DshHistoryRepairStaging? = null,
    ) : DshHistoryRepairResult
}

/** Repository seam keeps the network-facing repair state machine independent from Coordinator. */
interface DshHistoryRepairStore {
    suspend fun inspectHistoryRepairOwner(
        owner: DshHistoryOwner,
        forceIntegrityCheck: Boolean = false,
    ): DshHistoryRepairProbe

    suspend fun beginHistoryRepair(
        owner: DshHistoryOwner,
        expectedRevision: String,
    ): DshHistoryRepairStaging

    suspend fun appendHistoryRepairPage(
        staging: DshHistoryRepairStaging,
        page: DshHistoryRepairPage,
    ): DshHistoryRepairStaging

    suspend fun commitAuthoritativeHistoryRepair(
        staging: DshHistoryRepairStaging,
    ): DshHistoryRepairCommit
}

internal const val HISTORY_CACHE_SEGMENT_SIZE = 128
internal const val HISTORY_CACHE_LATEST_EVENT_LIMIT = HISTORY_CACHE_SEGMENT_SIZE * 2
internal const val HISTORY_REPAIR_PAGE_SIZE = HISTORY_CACHE_SEGMENT_SIZE
internal const val HISTORY_REPAIR_MAX_PAGES = 8192
internal const val HISTORY_CACHE_LAYOUT_VERSION = 1
internal const val HISTORY_PREVIEW_EVENT_LIMIT = 64
internal const val HISTORY_PREVIEW_MAX_BYTES = 64 * 1024
internal const val HISTORY_PREVIEW_EVENT_MAX_BYTES = 8 * 1024

/**
 * Produces the single cache layout used by all writers: sealed 128-event segments followed by a
 * latest page that is never larger than 256 events. Non-sequenced legacy rows remain durable in a
 * local segment but never widen `latest`.
 */
internal fun buildPagedHistoryPages(write: DshHistoryCacheWrite): List<DshHistoryPage> {
    require(write.hostId.isNotBlank()) { "hostId must not be blank" }
    require(write.sessionId.isNotBlank()) { "sessionId must not be blank" }
    val entries = deduplicateHistoryEntries(write.entries)
    val pages = mutableListOf<DshHistoryPage>()
    var offset = 0
    while (entries.size - offset > HISTORY_CACHE_LATEST_EVENT_LIMIT) {
        val segment = entries.subList(offset, offset + HISTORY_CACHE_SEGMENT_SIZE)
        val sequences = segment.mapNotNull(::historyEntrySequence)
        val isContiguous = sequences.size == segment.size && sequences.zipWithNext().all { (left, right) -> right == left + 1L }
        val first = sequences.firstOrNull()
        val last = sequences.lastOrNull()
        val pageKey = if (isContiguous && first != null && last != null) {
            "segment:$first:$last"
        } else {
            "segment-local:$offset"
        }
        pages += DshHistoryPage(
            hostId = write.hostId,
            sessionId = write.sessionId,
            pageKey = pageKey,
            beforeSeq = first,
            hasMore = true,
            entriesJson = segment.toHistoryEntriesJson(),
            projectionsJson = null,
            fetchedAt = write.fetchedAt,
        )
        offset += HISTORY_CACHE_SEGMENT_SIZE
    }
    pages += DshHistoryPage(
        hostId = write.hostId,
        sessionId = write.sessionId,
        pageKey = "latest",
        beforeSeq = null,
        hasMore = write.hasMore,
        entriesJson = entries.drop(offset).toHistoryEntriesJson(),
        projectionsJson = write.projectionsJson,
        fetchedAt = write.fetchedAt,
    )
    return pages
}

internal fun mergeHistoryEntries(
    preferred: Iterable<DshHistoryEntry>,
    fallback: Iterable<DshHistoryEntry> = emptyList(),
): List<DshHistoryEntry> = deduplicateHistoryEntries(
    (preferred.asSequence() + fallback.asSequence()).asIterable(),
)

internal fun deduplicateHistoryEntries(entries: Iterable<DshHistoryEntry>): List<DshHistoryEntry> {
    data class Stored(
        val entry: DshHistoryEntry,
        val sequence: Long?,
        val order: Int,
    )

    val unique = linkedMapOf<String, Stored>()
    entries.forEachIndexed { order, entry ->
        val sequence = historyEntrySequence(entry)
        val identity = sequence?.let { "seq:$it" }
            ?: "raw:${entry.eventJson}\u0000${entry.viewJson.orEmpty()}"
        val existing = unique[identity]
        if (existing == null) {
            unique[identity] = Stored(entry, sequence, order)
        } else if (
            sequence != null &&
            (existing.entry.eventJson != entry.eventJson || existing.entry.viewJson != entry.viewJson)
        ) {
            throw IllegalStateException("history sequence $sequence has conflicting cached content")
        }
    }
    return unique.values
        .sortedWith(compareBy<Stored> { it.sequence == null }.thenBy { it.sequence ?: Long.MAX_VALUE }.thenBy { it.order })
        .map(Stored::entry)
}

internal fun historyEntrySequence(entry: DshHistoryEntry): Long? = runCatching {
    JSONObject(entry.eventJson).optLong("seq", Long.MIN_VALUE)
        .takeUnless { it == Long.MIN_VALUE }
}.getOrNull()

internal fun List<DshHistoryEntry>.toHistoryEntriesJson(): String = JSONArray().apply {
    forEach { entry ->
        put(
            JSONObject()
                .put("event", entry.eventJson)
                .put("view", entry.viewJson ?: JSONObject.NULL),
        )
    }
}.toString()

/**
 * Strict decoder for cache transformations. A malformed wrapper must abort the write so a
 * preparation pass cannot replace a readable legacy index with a partial reconstruction.
 */
internal fun decodeHistoryEntriesJsonStrict(json: String, tailLimit: Int? = null): List<DshHistoryEntry> {
    require(tailLimit == null || tailLimit > 0)
    val array = JSONArray(json)
    val first = tailLimit?.let { (array.length() - it).coerceAtLeast(0) } ?: 0
    return buildList {
        for (index in first until array.length()) {
            val item = array.get(index) as? JSONObject
                ?: throw IllegalArgumentException("history entry $index is not an object")
            require(item.has("event") && !item.isNull("event")) {
                "history entry $index has no event"
            }
            add(
                DshHistoryEntry(
                    eventJson = item.get("event").toString(),
                    viewJson = item.opt("view")?.takeUnless { it == JSONObject.NULL }?.toString(),
                ),
            )
        }
    }
}

/** Lenient reader for presentation paths; cache transformations must use [decodeHistoryEntriesJsonStrict]. */
internal fun decodeHistoryEntriesJson(json: String, tailLimit: Int? = null): List<DshHistoryEntry> = runCatching {
    decodeHistoryEntriesJsonStrict(json, tailLimit)
}.getOrDefault(emptyList())

/** Lightweight Room projection used to inspect cache layout without decrypting message bodies. */
data class DshHistoryPageHeader(
    val hostId: String,
    val sessionId: String,
    val pageKey: String,
    val beforeSeq: Long? = null,
    val hasMore: Boolean = false,
    val fetchedAt: Long = 0L,
)

data class DshPendingImageRef(
    val reference: String,
    val mediaType: String,
    val name: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val policyFingerprint: String? = null,
    val adapted: Boolean = false,
)

data class DshSessionDraft(
    val hostId: String,
    val sessionId: String,
    val text: String = "",
    val imageRefs: List<DshPendingImageRef> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Durable, Host- and session-scoped state for one selected document upload. */
enum class DshFileUploadState {
    QUEUED,
    UPLOADING,
    VERIFYING,
    COMPLETED,
    PAUSED,
    DELETING,
    FAILED,
    SENT,
}

data class DshFileUpload(
    val hostId: String,
    val sessionId: String,
    /** Client-stable identity used before a remote service upload id has been allocated. */
    val transferId: String,
    val serverUploadId: String? = null,
    val uri: String,
    val displayName: String,
    val mediaType: String? = null,
    val totalBytes: Long,
    val confirmedOffset: Long = 0L,
    val state: DshFileUploadState = DshFileUploadState.QUEUED,
    val handling: AttachmentHandling? = null,
    val serverPath: String? = null,
    val genericPrompt: String? = null,
    val sha256: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val progressPercent: Int
        get() = if (totalBytes == 0L) 100 else ((confirmedOffset * 100) / totalBytes).toInt().coerceIn(0, 100)
}

data class DshSessionSyncState(
    val hostId: String,
    val sessionId: String,
    val lastAppliedSeq: Long = -1L,
    val lastKnownServerSeq: Long = -1L,
    val oldestCachedSeq: Long? = null,
    val historyComplete: Boolean = false,
    val generation: Long = 0L,
    val snapshotId: String? = null,
    val baselineSeq: Long = -1L,
    val baselineEstablished: Boolean = false,
    val lastNotifiedSeq: Long = -1L,
    val lastNotifiedKind: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)
