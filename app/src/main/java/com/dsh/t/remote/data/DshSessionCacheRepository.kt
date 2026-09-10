package com.dsh.t.remote.data

import android.content.Context
import androidx.room.withTransaction
import com.dsh.t.remote.filetransfer.AttachmentHandling
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.connectbot.data.ConnectBotDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal const val RECOVERY_HISTORY_PAGE_PREFIX = "recovery:"
private val RECOVERY_PAGE_KEY = Regex("recovery:(latest|-?\\d+):next:(-?\\d+)")


/** A page payload and its Room-only index captured under the history write lock. */
data class DshHistoryPageSnapshot(
    val page: DshHistoryPage,
    val headers: List<DshHistoryPageHeader>,
)

internal data class DshHistoryRecoveryPageKey(
    val pageKey: String,
    val requestedBefore: Long?,
    val nextBefore: Long,
)

internal fun recoveryHistoryPageKey(requestedBefore: Long?, nextBefore: Long): String = "recovery:${requestedBefore?.toString() ?: "latest"}:next:$nextBefore"

internal fun parseRecoveryHistoryPageKey(pageKey: String): DshHistoryRecoveryPageKey? {
    val match = RECOVERY_PAGE_KEY.matchEntire(pageKey) ?: return null
    val requestedBefore = when (val raw = match.groupValues[1]) {
        "latest" -> null
        else -> raw.toLongOrNull() ?: return null
    }
    val nextBefore = match.groupValues[2].toLongOrNull() ?: return null
    return DshHistoryRecoveryPageKey(pageKey, requestedBefore, nextBefore)
}

/**
 * Persistence boundary for the native DSH project tree and conversation cache.
 *
 * The Room tables contain only metadata and encrypted blob references. Prompt text, history,
 * raw DSH responses and image URI lists are encrypted below noBackupFilesDir by [DshEncryptedBlobStore].
 */
@Singleton
class DshSessionCacheRepository private constructor(
    private val database: ConnectBotDatabase,
    private val blobStore: DshEncryptedBlobStore,
    @Suppress("UNUSED_PARAMETER") private val constructorMarker: Boolean,
) : DshHistoryRepairStore {
    // A fixed stripe set serializes one history owner without retaining an unbounded mutex map.
    // Every row/ref read and mutation for the same (host, session) uses this boundary, so an old
    // encrypted blob cannot be reclaimed while a reader is still decrypting it.
    private val historyPageLocks = Array(HISTORY_PAGE_LOCK_STRIPES) { Mutex() }

    // Named previews use the same encrypted namespace but an independent store monitor. Their
    // names cannot collide with immutable UUID history references.
    private val previewBlobStore = blobStore.independentHandle()

    private data class SourceHistoryPage(
        val row: DshHistoryPageEntity,
        val minSequence: Long?,
        val maxSequence: Long?,
        val stableOrder: Int,
    )

    private data class StagedHistorySegment(
        val entity: DshHistoryPageEntity,
        val firstSequence: Long,
        val lastSequence: Long,
    )

    private data class StagedHistoryConversion(
        val rows: List<DshHistoryPageEntity>,
        val createdReferences: MutableList<String>,
        val previewPayload: ByteArray,
        val previewSourceVersion: String,
    )

    private data class BoundedPreviewSourcePage(
        val row: DshHistoryPageEntity,
        val tailEntries: List<com.dsh.t.remote.model.DshHistoryEntry>,
        val totalEntryCount: Int,
    )

    private class HistoryPreparationOversizedException(
        val encryptedBytes: Long,
    ) : IllegalStateException("history cache page exceeds preparation limit: $encryptedBytes bytes")

    /** Production constructor: use the application no-backup directory and Android Keystore. */
    @Inject
    constructor(
        @ApplicationContext context: Context,
        database: ConnectBotDatabase,
    ) : this(
        database = database,
        blobStore = DshEncryptedBlobStore(
            rootDirectory = File(context.noBackupFilesDir, CACHE_DIRECTORY),
            codec = AndroidDshSensitiveBlobCodec(context),
        ),
        constructorMarker = true,
    )

    /** JVM/test seam with an injected encrypted store. */
    constructor(database: ConnectBotDatabase, blobStore: DshEncryptedBlobStore) : this(database, blobStore, true)

    private suspend fun <T> withHistoryPageLock(
        hostId: String,
        sessionId: String,
        block: suspend () -> T,
    ): T = historyPageLocks[historyPageLockIndex(hostId, sessionId)].withLock { block() }

    private fun historyPageLockIndex(hostId: String, sessionId: String): Int = ((hostId.hashCode() * 31) xor sessionId.hashCode()).and(Int.MAX_VALUE) % HISTORY_PAGE_LOCK_STRIPES

    private suspend fun <T> withAllHistoryPageLocks(block: suspend () -> T): T = withHistoryPageLocksFrom(0, block)

    private suspend fun <T> withHistoryPageLocksFrom(index: Int, block: suspend () -> T): T = if (index == historyPageLocks.size) {
        block()
    } else {
        historyPageLocks[index].withLock { withHistoryPageLocksFrom(index + 1, block) }
    }

    fun toolDetailsCache(): com.dsh.t.remote.dsh.DshToolDetailsCache = com.dsh.t.remote.dsh.DshToolDetailsCache(blobStore)

    private val sharedTextBodyStore: DshTextBodyStore by lazy { DshTextBodyStore(blobStore) }

    fun textBodyStore(): DshTextBodyStore = sharedTextBodyStore

    fun observeUiSnapshot(): Flow<DshUiSnapshot> = database.dshUiSnapshotDao().observe().map {
        it?.toModel() ?: DshUiSnapshot()
    }

    suspend fun getUiSnapshot(): DshUiSnapshot = database.dshUiSnapshotDao().get()?.toModel() ?: DshUiSnapshot()

    suspend fun saveUiSnapshot(snapshot: DshUiSnapshot) {
        database.dshUiSnapshotDao().upsert(snapshot.toEntity())
    }

    fun observeWorkspaceSummaries(hostId: String): Flow<List<DshWorkspaceSummaryEntity>> = database.dshWorkspaceSummaryDao().observeForHost(hostId)

    suspend fun listWorkspaceSummaries(hostId: String): List<DshWorkspaceSummary> = database.dshWorkspaceSummaryDao().getForHost(hostId).map { row ->
        row.toModel(row.rawJsonRef?.let { reference -> blobStore.read(hostId, reference) })
    }

    suspend fun saveWorkspaceSummary(summary: DshWorkspaceSummary) {
        require(summary.hostId.isNotBlank()) { "hostId must not be blank" }
        require(summary.workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        val dao = database.dshWorkspaceSummaryDao()
        val previous = dao.get(summary.hostId, summary.workspaceId)
        val rawRef = summary.rawJson?.toByteArray(Charsets.UTF_8)?.let {
            blobStore.write(summary.hostId, "workspace", it)
        }
        try {
            dao.upsert(summary.toEntity(rawRef))
        } catch (error: Throwable) {
            rawRef?.let { blobStore.delete(summary.hostId, it) }
            throw error
        }
        previous?.rawJsonRef?.takeIf { it != rawRef }?.let { blobStore.delete(summary.hostId, it) }
    }

    suspend fun saveWorkspaceSummaries(summaries: List<DshWorkspaceSummary>) {
        summaries.forEach { saveWorkspaceSummary(it) }
    }

    suspend fun deleteWorkspace(hostId: String, workspaceId: String) {
        database.dshWorkspaceSummaryDao().delete(hostId, workspaceId)
    }

    fun observeSessionSummaries(hostId: String): Flow<List<DshSessionSummaryEntity>> = database.dshSessionSummaryDao().observeForHost(hostId)

    suspend fun listSessionSummaries(hostId: String, includeArchived: Boolean = false): List<DshSessionSummary> {
        val rows = if (includeArchived) {
            database.dshSessionSummaryDao().getForHostIncludingArchived(hostId)
        } else {
            database.dshSessionSummaryDao().getActiveForHost(hostId)
        }
        return rows.map { row -> row.toModel(row.rawJsonRef?.let { reference -> blobStore.read(hostId, reference) }) }
    }

    suspend fun searchSessions(hostId: String, query: String): List<DshSessionSummary> = database.dshSessionSummaryDao().search(hostId, query.trim())
        .map { row -> row.toModel(row.rawJsonRef?.let { reference -> blobStore.read(hostId, reference) }) }

    suspend fun getSessionSummary(hostId: String, sessionId: String): DshSessionSummary? = database.dshSessionSummaryDao().get(hostId, sessionId)?.let { row ->
        row.toModel(row.rawJsonRef?.let { reference -> blobStore.read(hostId, reference) })
    }

    suspend fun saveSessionSummary(summary: DshSessionSummary) {
        require(summary.hostId.isNotBlank()) { "hostId must not be blank" }
        require(summary.sessionId.isNotBlank()) { "sessionId must not be blank" }
        val dao = database.dshSessionSummaryDao()
        val previous = dao.get(summary.hostId, summary.sessionId)
        val rawRef = summary.rawJson?.toByteArray(Charsets.UTF_8)?.let {
            blobStore.write(summary.hostId, "session", it)
        }
        try {
            dao.upsert(summary.toEntity(rawRef))
        } catch (error: Throwable) {
            rawRef?.let { blobStore.delete(summary.hostId, it) }
            throw error
        }
        previous?.rawJsonRef?.takeIf { it != rawRef }?.let { blobStore.delete(summary.hostId, it) }
    }

    suspend fun saveSessionSummaries(summaries: List<DshSessionSummary>) {
        summaries.forEach { saveSessionSummary(it) }
    }

    suspend fun saveHistoryPage(page: DshHistoryPage) = withHistoryPageLock(page.hostId, page.sessionId) {
        saveHistoryPageLocked(page)
        if (!page.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX)) {
            writeHistoryPreviewLocked(page.hostId, page.sessionId)
        }
    }

    /**
     * Folds a fetched cursor page into the shared layout before returning to a production caller.
     * Its temporary input blobs are never published: only a source-version-matched canonical
     * index is committed. False means a recovery spool still owns this session and no authority
     * was changed; true means a canonical page was saved or a valid empty terminal marker arrived.
     */
    suspend fun saveCanonicalHistoryPage(page: DshHistoryPage): Boolean = withHistoryPageLock(page.hostId, page.sessionId) {
        require(page.hostId.isNotBlank()) { "hostId must not be blank" }
        require(page.sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(page.pageKey.isNotBlank()) { "pageKey must not be blank" }
        require(!page.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX)) {
            "recovery pages must use saveRecoveryHistoryPage"
        }
        val owner = DshHistoryOwner(page.hostId, page.sessionId)
        val dao = database.dshHistoryPageDao()
        val currentRows = dao.getForSession(owner.hostId, owner.sessionId)
        // Recovery owns a resumable spool and must be allowed to publish its own CAS slice.
        if (currentRows.any { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }) {
            return@withHistoryPageLock false
        }
        val incomingEntries = decodeHistoryEntriesJsonStrict(page.entriesJson)
        if (incomingEntries.isEmpty()) {
            require(!page.hasMore) { "empty history cursor page must be terminal" }
            // A terminal empty page is a protocol marker, not an empty replacement for the
            // already cached log. Its caller persists historyComplete after this returns.
            return@withHistoryPageLock true
        }
        currentRows.firstOrNull { it.pageKey == page.pageKey }?.let { existing ->
            // A repeated cursor response may replace this page as an authoritative whole, but it
            // may never silently replace a sequence whose cached content differs.
            deduplicateHistoryEntries(readBoundedHistoryEntries(existing) + incomingEntries)
        }
        val expectedCurrentVersion = historyRowsSourceVersion(currentRows)
        val rawReferences = mutableListOf<String>()
        val rawRows = try {
            stageHistoryPageEntities(listOf(page), rawReferences)
        } catch (error: Throwable) {
            rawReferences.forEach { blobStore.delete(owner.hostId, it) }
            throw error
        }
        val candidateRows = currentRows.filterNot { it.pageKey == page.pageKey } + rawRows
        val staged = try {
            stageLegacyHistoryConversionLocked(owner, candidateRows)
        } catch (error: Throwable) {
            rawReferences.forEach { blobStore.delete(owner.hostId, it) }
            throw error
        }
        // Capture the existing payload before the replacement attempt. If the write or its
        // verification fails, the caller must restore this exact preview instead of treating an
        // incomplete assignment as "no previous preview" and deleting it.
        var previousPreview: ByteArray? = readHistoryPreviewPayloadLocked(owner.hostId, owner.sessionId)
        var published = false
        try {
            replaceHistoryPreviewLocked(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                payload = staged.previewPayload,
                expectedSourceVersion = staged.previewSourceVersion,
            )
            if (!publishStagedHistoryConversionLocked(owner, expectedCurrentVersion, staged)) {
                staged.deleteCreatedReferences(owner.hostId)
                rawReferences.forEach { blobStore.delete(owner.hostId, it) }
                restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
                return@withHistoryPageLock false
            }
            published = true
            // A final latest row can retain the temporary projection reference; reclaim only raw
            // input blobs that the published canonical index does not reference.
            deleteUnreferencedHistoryReferences(owner.hostId, rawRows, staged.rows)
            rawReferences.clear()
            previousPreview?.fill(0)
            previousPreview = null
            true
        } catch (cancelled: CancellationException) {
            staged.deleteCreatedReferences(owner.hostId)
            if (published) {
                deleteUnreferencedHistoryReferences(owner.hostId, rawRows, staged.rows)
            } else {
                rawReferences.forEach { blobStore.delete(owner.hostId, it) }
            }
            runCatching { restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview) }
            throw cancelled
        } catch (error: Throwable) {
            staged.deleteCreatedReferences(owner.hostId)
            if (published) {
                deleteUnreferencedHistoryReferences(owner.hostId, rawRows, staged.rows)
            } else {
                rawReferences.forEach { blobStore.delete(owner.hostId, it) }
            }
            runCatching { restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview) }
            throw error
        } finally {
            previousPreview?.fill(0)
            staged.previewPayload.fill(0)
        }
    }

    /**
     * Atomically extends one cached page instead of allowing a live suffix writer to
     * replace a complete history written by the background synchronizer.
     */
    suspend fun mergeHistoryPage(page: DshHistoryPage) = withHistoryPageLock(page.hostId, page.sessionId) {
        val previous = getHistoryPageLocked(page.hostId, page.sessionId, page.pageKey)
        val merged = if (previous == null) {
            page
        } else {
            page.copy(
                hasMore = previous.hasMore || page.hasMore,
                entriesJson = mergeHistoryEntriesJson(previous.entriesJson, page.entriesJson),
                projectionsJson = page.projectionsJson ?: previous.projectionsJson,
            )
        }
        saveHistoryPageLocked(merged)
        if (!merged.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX)) {
            writeHistoryPreviewLocked(merged.hostId, merged.sessionId)
        }
    }

    /**
     * Writes the shared 128-event segment / 256-event latest layout. Callers that only own a
     * legacy live suffix may retain the currently cached latest page without reopening old pages.
     */
    suspend fun savePagedHistory(write: DshHistoryCacheWrite): Boolean = withHistoryPageLock(write.hostId, write.sessionId) {
        require(write.hostId.isNotBlank()) { "hostId must not be blank" }
        require(write.sessionId.isNotBlank()) { "sessionId must not be blank" }
        val current = database.dshHistoryPageDao().get(write.hostId, write.sessionId, LATEST_PAGE)
        val currentSource = if (write.mergeWithLatest && current != null) {
            try {
                readBoundedPreviewSourcePage(current, HISTORY_CACHE_LATEST_EVENT_LIMIT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unreadable or oversized legacy latest remains authoritative until the
                // resumable preparation path can handle it. Never replace it with a tail-only
                // live suffix, which would discard its earlier readable body.
                return@withHistoryPageLock false
            }
        } else {
            null
        }
        if (currentSource != null && currentSource.totalEntryCount > HISTORY_CACHE_LATEST_EVENT_LIMIT) {
            // This is a bounded legacy-layout detection, not a tail truncation. Defer the live
            // suffix and retain the complete old latest row for local preparation/retry.
            return@withHistoryPageLock false
        }
        val currentProjectionRef = current?.projectionsRef
        val retainedProjections = if (write.projectionsJson != null || currentProjectionRef == null) {
            write.projectionsJson
        } else {
            try {
                readBoundedBlobText(write.hostId, currentProjectionRef)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withHistoryPageLock false
            }
        }
        val entries = if (write.mergeWithLatest) {
            val currentTail = currentSource?.tailEntries.orEmpty()
            mergeHistoryEntries(write.entries, currentTail)
        } else {
            deduplicateHistoryEntries(write.entries)
        }
        saveHistoryPagesLocked(
            buildPagedHistoryPages(
                write.copy(
                    entries = entries,
                    hasMore = if (write.mergeWithLatest) write.hasMore || current?.hasMore == true else write.hasMore,
                    projectionsJson = retainedProjections,
                    mergeWithLatest = false,
                ),
            ),
        )
        writeHistoryPreviewLocked(write.hostId, write.sessionId)
        true
    }

    /**
     * Reads only the independently encrypted preview blob. It deliberately does not open Room
     * page headers or any full history body, so the caller can publish a useful first frame first.
     */
    suspend fun readHistoryPreview(hostId: String, sessionId: String): DshHistoryPreview? {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val bytes = readHistoryPreviewPayloadLocked(hostId, sessionId) ?: return null
        return try {
            decodeHistoryPreview(hostId, sessionId, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun readHistoryPreviewPayloadLocked(hostId: String, sessionId: String): ByteArray? {
        val reference = previewBlobStore.namedReference(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId))
        val bytes = when (val result = previewBlobStore.readBounded(hostId, reference, HISTORY_PREVIEW_MAX_ENCRYPTED_BYTES)) {
            is DshBoundedBlobRead.Value -> result.bytes

            is DshBoundedBlobRead.TooLarge -> {
                previewBlobStore.delete(hostId, reference)
                return null
            }

            DshBoundedBlobRead.MissingOrUnreadable -> return null
        }
        if (decodeHistoryPreview(hostId, sessionId, bytes) != null) return bytes
        bytes.fill(0)
        previewBlobStore.delete(hostId, reference)
        return null
    }

    /** Metadata/ref validation is intentionally separate from [readHistoryPreview]'s first-frame path. */
    suspend fun isHistoryPreviewCurrent(preview: DshHistoryPreview): Boolean = withHistoryPageLock(preview.hostId, preview.sessionId) {
        val rows = canonicalHistoryRows(preview.hostId, preview.sessionId)
        preview.sourceVersion == historyPreviewSourceVersion(previewSourceRows(rows))
    }

    /**
     * Locally upgrades every persisted history owner. It never calls the network and can be run
     * again after interruption: a source-matched preview is skipped, while a failed owner retains
     * its prior encrypted page index for the next pass.
     */
    suspend fun prepareHistoryPreviews(
        onFailure: (DshHistoryOwner, Throwable) -> Unit = { _, _ -> },
    ): DshHistoryPreviewPreparation {
        val startedAt = System.nanoTime()
        val owners = database.dshHistoryPageDao().getOwners()
        var completed = 0
        var failed = 0
        var skipped = 0
        var oversized = 0
        owners.forEach { owner ->
            try {
                withHistoryPageLock(owner.hostId, owner.sessionId) { prepareHistoryPreviewLocked(owner) }
                    .let { converted ->
                        if (converted) completed++ else skipped++
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: HistoryPreparationOversizedException) {
                failed++
                oversized++
                reportPreparationFailure(onFailure, owner, error)
            } catch (error: Throwable) {
                failed++
                reportPreparationFailure(onFailure, owner, error)
            }
        }
        return DshHistoryPreviewPreparation(
            total = owners.size,
            completed = completed,
            failed = failed,
            skipped = skipped,
            oversized = oversized,
            elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000,
        )
    }

    /** Diagnostic observers must not prevent another owner's preparation or swallow cancellation. */
    private fun reportPreparationFailure(
        onFailure: (DshHistoryOwner, Throwable) -> Unit,
        owner: DshHistoryOwner,
        error: Throwable,
    ) {
        try {
            onFailure(owner, error)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Logging is optional; the authoritative encrypted history remains untouched.
        }
    }

    /**
     * Cheap owner probe for the authoritative repair path. Normal synchronization only checks
     * references; the optional integrity pass is intentionally explicit because it decrypts every
     * canonical page once for a repair attempt.
     */
    override suspend fun inspectHistoryRepairOwner(
        owner: DshHistoryOwner,
        forceIntegrityCheck: Boolean,
    ): DshHistoryRepairProbe = withHistoryPageLock(owner.hostId, owner.sessionId) {
        val rows = database.dshHistoryPageDao().getForSession(owner.hostId, owner.sessionId)
        if (rows.isEmpty()) {
            return@withHistoryPageLock DshHistoryRepairProbe(owner, DshHistoryRepairProbeStatus.NO_CACHED_OWNER)
        }
        val recoveryRows = rows.filter { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
        val revision = historyRecoveryRevision(rows, database.dshSessionSyncStateDao().get(owner.hostId, owner.sessionId))
        val references = rows.asSequence()
            .flatMap { row -> sequenceOf(row.entriesRef, row.projectionsRef).filterNotNull() }
            .toList()
        if (references.any { reference -> !blobStore.contains(owner.hostId, reference) }) {
            return@withHistoryPageLock DshHistoryRepairProbe(
                owner = owner,
                status = DshHistoryRepairProbeStatus.NEEDS_REPAIR,
                revision = revision,
                canonicalPageCount = rows.count { !it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) },
                reasonCode = if (recoveryRows.isEmpty()) "missing_reference" else "damaged_recovery_reference",
            )
        }
        if (forceIntegrityCheck) {
            val unreadable = references.any { reference ->
                blobStore.read(owner.hostId, reference)?.also { bytes -> bytes.fill(0) } == null
            }
            if (unreadable) {
                return@withHistoryPageLock DshHistoryRepairProbe(
                    owner = owner,
                    status = DshHistoryRepairProbeStatus.NEEDS_REPAIR,
                    revision = revision,
                    canonicalPageCount = rows.count { !it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) },
                    reasonCode = if (recoveryRows.isEmpty()) "unreadable_reference" else "damaged_recovery_reference",
                )
            }
        }
        if (recoveryRows.isNotEmpty()) {
            return@withHistoryPageLock DshHistoryRepairProbe(
                owner = owner,
                status = DshHistoryRepairProbeStatus.REPAIR_IN_PROGRESS,
                revision = revision,
                canonicalPageCount = rows.count { !it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) },
                reasonCode = "legacy_recovery_in_progress",
            )
        }
        DshHistoryRepairProbe(
            owner = owner,
            status = DshHistoryRepairProbeStatus.HEALTHY,
            revision = revision,
            canonicalPageCount = rows.size,
        )
    }

    /** Creates or resumes one encrypted, owner-scoped staging manifest. */
    override suspend fun beginHistoryRepair(
        owner: DshHistoryOwner,
        expectedRevision: String,
    ): DshHistoryRepairStaging = withHistoryPageLock(owner.hostId, owner.sessionId) {
        require(expectedRevision.isNotBlank()) { "repair revision must not be blank" }
        val previous = readHistoryRepairStagingLocked(owner)
        if (previous != null && previous.expectedRevision == expectedRevision) return@withHistoryPageLock previous
        previous?.let { deleteHistoryRepairStagingLocked(it) }
        val staging = DshHistoryRepairStaging(
            owner = owner,
            expectedRevision = expectedRevision,
            attemptId = UUID.randomUUID().toString(),
        )
        writeHistoryRepairStagingLocked(staging)
        staging
    }

    /** Writes one bounded encrypted page and atomically advances the hidden manifest. */
    override suspend fun appendHistoryRepairPage(
        staging: DshHistoryRepairStaging,
        page: DshHistoryRepairPage,
    ): DshHistoryRepairStaging = withHistoryPageLock(staging.owner.hostId, staging.owner.sessionId) {
        val current = readHistoryRepairStagingLocked(staging.owner)
        require(current == staging) { "history repair staging changed concurrently" }
        require(page.entries.isNotEmpty() && page.entries.size <= HISTORY_REPAIR_PAGE_SIZE) {
            "history repair page entry count is invalid"
        }
        val sequences = page.entries.map { historyEntrySequence(it) ?: throw IllegalArgumentException("history repair entry has no seq") }
        require(sequences.all { it >= 0L } && sequences.zipWithNext().all { (left, right) -> right == left + 1L }) {
            "history repair page sequence range is invalid"
        }
        require(sequences.last() - sequences.first() + 1L == sequences.size.toLong()) {
            "history repair page sequence range is invalid"
        }
        current.pages.lastOrNull()?.let { previous ->
            require(previous.hasMore) { "history repair staging already reached its terminal page" }
            require(page.requestedBeforeSeq == previous.firstSequence) {
                "history repair cursor does not match the preceding staged page"
            }
            require(sequences.last() <= previous.firstSequence) {
                "history repair page overlaps a newer page with a fork"
            }
            if (sequences.last() == previous.firstSequence) {
                val previousFirst = readBoundedHistoryEntries(
                    DshHistoryPageEntity(
                        hostId = staging.owner.hostId,
                        sessionId = staging.owner.sessionId,
                        pageKey = "repair-stage:${previous.firstSequence}:${previous.lastSequence}",
                        beforeSeq = previous.requestedBeforeSeq,
                        hasMore = previous.hasMore,
                        entriesRef = previous.entriesRef,
                        projectionsRef = previous.projectionsRef,
                        fetchedAt = 0L,
                    ),
                ).firstOrNull()
                require(sameHistoryEntry(previousFirst, page.entries.last())) {
                    "history repair boundary contains conflicting content"
                }
            } else {
                require(sequences.last() + 1L == previous.firstSequence) {
                    "history repair pages contain a sequence gap"
                }
            }
        } ?: require(page.requestedBeforeSeq == null) { "first history repair page must use a null cursor" }
        if (!page.hasMore) {
            require(sequences.first() == 0L) { "history repair terminal page does not reach sequence zero" }
        }

        val references = mutableListOf<String>()
        try {
            val entriesBytes = page.entries.toHistoryEntriesJson().toByteArray(Charsets.UTF_8)
            require(entriesBytes.size.toLong() <= HISTORY_REPAIR_MAX_PLAINTEXT_BYTES) {
                "history repair page exceeds the encrypted staging bound"
            }
            val entriesRef = try {
                blobStore.write(staging.owner.hostId, HISTORY_REPAIR_STAGING_KIND, entriesBytes).also(references::add)
            } finally {
                entriesBytes.fill(0)
            }
            val projectionsRef = page.projectionsJson?.let { projections ->
                val projectionBytes = projections.toByteArray(Charsets.UTF_8)
                try {
                    require(projectionBytes.size.toLong() <= HISTORY_REPAIR_MAX_PLAINTEXT_BYTES) {
                        "history repair projection exceeds the encrypted staging bound"
                    }
                    blobStore.write(staging.owner.hostId, HISTORY_REPAIR_STAGING_KIND, projectionBytes).also(references::add)
                } finally {
                    projectionBytes.fill(0)
                }
            }
            val updated = current.copy(
                pages = current.pages + DshHistoryRepairStagedPage(
                    requestedBeforeSeq = page.requestedBeforeSeq,
                    hasMore = page.hasMore,
                    entriesRef = entriesRef,
                    projectionsRef = projectionsRef,
                    firstSequence = sequences.first(),
                    lastSequence = sequences.last(),
                    entryCount = sequences.size,
                ),
            )
            try {
                writeHistoryRepairStagingLocked(updated)
            } catch (error: Throwable) {
                references.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
                throw error
            }
            updated
        } catch (cancelled: CancellationException) {
            references.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
            throw cancelled
        } catch (error: Throwable) {
            references.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
            throw error
        }
    }

    /**
     * Publishes one complete staged chain as the only authoritative owner index. The lock is held
     * for the bounded read/canonicalization and one Room transaction; no network work occurs here.
     */
    override suspend fun commitAuthoritativeHistoryRepair(
        staging: DshHistoryRepairStaging,
    ): DshHistoryRepairCommit = withHistoryPageLock(staging.owner.hostId, staging.owner.sessionId) {
        val currentStaging = readHistoryRepairStagingLocked(staging.owner)
        require(currentStaging == staging) { "history repair staging changed before commit" }
        validateHistoryRepairStaging(staging)
        val dao = database.dshHistoryPageDao()
        val currentRows = dao.getForSession(staging.owner.hostId, staging.owner.sessionId)
        val currentState = database.dshSessionSyncStateDao().get(staging.owner.hostId, staging.owner.sessionId)
        if (historyRecoveryRevision(currentRows, currentState) != staging.expectedRevision) {
            return@withHistoryPageLock DshHistoryRepairCommit.Stale
        }
        if (currentState?.wouldRewindBeyond(staging) == true) {
            return@withHistoryPageLock DshHistoryRepairCommit.Stale
        }

        val createdReferences = mutableListOf<String>()
        val canonicalPages: List<DshHistoryPageEntity>
        try {
            val owner = staging.owner
            val canonicalizer = BoundedHistoryCanonicalizer(owner, createdReferences)
            staging.pages.asReversed().forEach { stagedPage ->
                val temporary = DshHistoryPageEntity(
                    hostId = owner.hostId,
                    sessionId = owner.sessionId,
                    pageKey = "repair:${stagedPage.firstSequence}:${stagedPage.lastSequence}",
                    beforeSeq = stagedPage.requestedBeforeSeq,
                    hasMore = stagedPage.hasMore,
                    entriesRef = stagedPage.entriesRef,
                    projectionsRef = stagedPage.projectionsRef,
                    fetchedAt = 0L,
                )
                readBoundedHistoryEntries(temporary).forEach { entry -> canonicalizer.append(entry) }
            }
            val projectionRef = staging.pages.asSequence()
                .mapNotNull(DshHistoryRepairStagedPage::projectionsRef)
                .firstOrNull()
                ?.let { reference -> copyRepairStagingBlob(owner.hostId, reference, createdReferences, "projection") }
            canonicalPages = canonicalizer.stagedEntities() + canonicalizer.finish(
                hasMore = false,
                projectionsRef = projectionRef,
            )
        } catch (error: Throwable) {
            createdReferences.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
            throw error
        }

        var published = false
        try {
            val committed = database.withTransaction {
                val current = dao.getForSession(staging.owner.hostId, staging.owner.sessionId)
                val state = database.dshSessionSyncStateDao().get(staging.owner.hostId, staging.owner.sessionId)
                if (
                    historyRecoveryRevision(current, state) != staging.expectedRevision ||
                    state?.wouldRewindBeyond(staging) == true
                ) {
                    false
                } else {
                    dao.deleteForSession(staging.owner.hostId, staging.owner.sessionId)
                    dao.upsertAll(canonicalPages)
                    state?.let { existing ->
                        val first = staging.pages.minOf { it.firstSequence }
                        val last = staging.pages.maxOf { it.lastSequence }
                        database.dshSessionSyncStateDao().upsert(
                            existing.copy(
                                lastAppliedSeq = maxOf(existing.lastAppliedSeq, last),
                                lastKnownServerSeq = maxOf(existing.lastKnownServerSeq, last),
                                oldestCachedSeq = first,
                                historyComplete = true,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                    true
                }
            }
            if (!committed) {
                createdReferences.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
                return@withHistoryPageLock DshHistoryRepairCommit.Stale
            }
            published = true
            createdReferences.clear()
            deleteUnreferencedHistoryReferences(
                hostId = staging.owner.hostId,
                previous = currentRows,
                current = canonicalPages,
            )
            val retained = canonicalPages.flatMapTo(mutableSetOf()) { row ->
                buildList {
                    add(row.entriesRef)
                    row.projectionsRef?.let(::add)
                }
            }
            runCatching {
                stagingReferences(staging).filterNot(retained::contains).forEach { reference ->
                    blobStore.delete(staging.owner.hostId, reference)
                }
                deleteHistoryRepairManifestLocked(staging.owner)
            }
            try {
                writeHistoryPreviewLocked(staging.owner.hostId, staging.owner.sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The canonical index is authoritative; the independently encrypted preview
                // can be rebuilt by the existing local preparation pass.
            }
            DshHistoryRepairCommit.Committed
        } catch (cancelled: CancellationException) {
            if (!published) createdReferences.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
            throw cancelled
        } catch (error: Throwable) {
            if (!published) createdReferences.forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
            throw error
        }
    }

    private fun validateHistoryRepairStaging(staging: DshHistoryRepairStaging) {
        require(staging.pages.isNotEmpty()) { "history repair staging has no pages" }
        require(staging.pages.size <= HISTORY_REPAIR_MAX_PAGES) { "history repair staging has too many pages" }
        staging.pages.forEachIndexed { index, page ->
            require(page.entryCount in 1..HISTORY_REPAIR_PAGE_SIZE)
            require(page.firstSequence >= 0L && page.lastSequence >= page.firstSequence)
            require(page.lastSequence - page.firstSequence + 1L == page.entryCount.toLong()) {
                "history repair staging contains a sparse page"
            }
            if (index == 0) {
                require(page.requestedBeforeSeq == null)
            } else {
                val previous = staging.pages[index - 1]
                require(previous.hasMore)
                require(page.requestedBeforeSeq == previous.firstSequence)
                require(page.lastSequence <= previous.firstSequence)
                require(
                    page.lastSequence == previous.firstSequence ||
                        page.lastSequence + 1L == previous.firstSequence,
                ) {
                    "history repair staging contains a sequence gap"
                }
            }
        }
        require(!staging.pages.last().hasMore) { "history repair staging is not terminal" }
        require(staging.pages.last().firstSequence == 0L) {
            "history repair terminal page does not reach sequence zero"
        }
    }

    private fun DshSessionSyncStateEntity.wouldRewindBeyond(staging: DshHistoryRepairStaging): Boolean {
        val stagedTail = staging.pages.maxOf { it.lastSequence }
        return lastAppliedSeq > stagedTail || lastKnownServerSeq > stagedTail
    }

    private fun copyRepairStagingBlob(
        hostId: String,
        reference: String,
        createdReferences: MutableList<String>,
        kind: String,
    ): String {
        val bytes = when (val result = blobStore.readBounded(hostId, reference, HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES)) {
            is DshBoundedBlobRead.Value -> result.bytes
            is DshBoundedBlobRead.TooLarge -> throw HistoryPreparationOversizedException(result.encryptedBytes)
            DshBoundedBlobRead.MissingOrUnreadable -> throw IllegalStateException("history repair staging blob is unreadable")
        }
        return try {
            blobStore.write(hostId, kind, bytes).also(createdReferences::add)
        } finally {
            bytes.fill(0)
        }
    }

    private fun stagingReferences(staging: DshHistoryRepairStaging): Set<String> = buildSet {
        staging.pages.forEach { page ->
            add(page.entriesRef)
            page.projectionsRef?.let(::add)
        }
    }

    private fun readHistoryRepairStagingLocked(owner: DshHistoryOwner): DshHistoryRepairStaging? {
        val bytes = blobStore.readNamed(owner.hostId, HISTORY_REPAIR_STAGING_KIND, historyRepairManifestName(owner))
            ?: return null
        return try {
            decodeHistoryRepairStaging(owner, bytes)
        } catch (_: Exception) {
            null
        } finally {
            bytes.fill(0)
        }
    }

    private fun writeHistoryRepairStagingLocked(staging: DshHistoryRepairStaging) {
        val bytes = encodeHistoryRepairStaging(staging)
        try {
            require(bytes.size <= HISTORY_REPAIR_STAGING_MANIFEST_MAX_BYTES) {
                "history repair staging manifest exceeds its bound"
            }
            blobStore.writeNamed(
                staging.owner.hostId,
                HISTORY_REPAIR_STAGING_KIND,
                historyRepairManifestName(staging.owner),
                bytes,
            )
        } finally {
            bytes.fill(0)
        }
    }

    private fun deleteHistoryRepairManifestLocked(owner: DshHistoryOwner) {
        blobStore.delete(
            owner.hostId,
            blobStore.namedReference(owner.hostId, HISTORY_REPAIR_STAGING_KIND, historyRepairManifestName(owner)),
        )
    }

    private fun deleteHistoryRepairStagingLocked(staging: DshHistoryRepairStaging) {
        stagingReferences(staging).forEach { reference -> blobStore.delete(staging.owner.hostId, reference) }
        deleteHistoryRepairManifestLocked(staging.owner)
    }

    private fun historyRepairManifestName(owner: DshHistoryOwner): String = MessageDigest.getInstance("SHA-256")
        .digest("${owner.hostId}\u0000${owner.sessionId}".toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    suspend fun saveRecoveryHistoryPage(page: DshHistoryPage) {
        require(parseRecoveryHistoryPageKey(page.pageKey) != null) {
            "recovery page key must encode its next cursor"
        }
        saveHistoryPage(page)
    }

    suspend fun listRecoveryHistoryPageHeaders(
        hostId: String,
        sessionId: String,
    ): List<DshHistoryPageHeader> = withHistoryPageLock(hostId, sessionId) {
        database.dshHistoryPageDao()
            .getHeadersForSession(hostId, sessionId)
            .filter { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
    }

    /** Reads the spool page, current latest tail, and state under one owner lock for a recovery CAS. */
    suspend fun loadRecoveryHistorySlice(
        hostId: String,
        sessionId: String,
        recoveryPageKey: String,
    ): DshRecoveryHistorySlice? = withHistoryPageLock(hostId, sessionId) {
        if (parseRecoveryHistoryPageKey(recoveryPageKey) == null) return@withHistoryPageLock null
        val dao = database.dshHistoryPageDao()
        val rows = dao.getForSession(hostId, sessionId)
        val recoveryRow = rows.firstOrNull { it.pageKey == recoveryPageKey } ?: return@withHistoryPageLock null
        val recoveryPage = decodeHistoryPageRow(recoveryRow) ?: return@withHistoryPageLock null
        val latestPage = rows.firstOrNull { it.pageKey == LATEST_PAGE }?.let(::decodeHistoryPageRow)
        val state = database.dshSessionSyncStateDao().get(hostId, sessionId)
        DshRecoveryHistorySlice(
            recoveryPage = recoveryPage,
            latestPage = latestPage,
            syncState = state?.toModel(),
            revision = historyRecoveryRevision(rows, state),
        )
    }

    /**
     * Writes new blobs before it compares the recovery slice revision in the Room transaction.
     * A mismatch only discards those staged blobs; the spool, live tail, and notification cursor
     * remain available for a fresh recovery slice.
     */
    suspend fun commitRecoveredHistory(
        canonicalPages: List<DshHistoryPage>,
        recoveryPageKeys: Collection<String>,
        progress: DshSessionSyncState? = null,
        expectedRevision: String,
    ): DshRecoveredHistoryCommit {
        val owner = canonicalPages.firstOrNull() ?: return DshRecoveredHistoryCommit.Stale
        val hostId = owner.hostId
        val sessionId = owner.sessionId
        return withHistoryPageLock(hostId, sessionId) {
            require(hostId.isNotBlank() && sessionId.isNotBlank()) { "history owner must not be blank" }
            require(canonicalPages.all { it.hostId == hostId && it.sessionId == sessionId }) {
                "recovered pages must belong to one session"
            }
            require(canonicalPages.none { parseRecoveryHistoryPageKey(it.pageKey) != null }) {
                "canonical pages must not use recovery keys"
            }
            require(canonicalPages.map { it.pageKey }.toSet().size == canonicalPages.size) {
                "canonical page keys must be unique"
            }
            require(progress == null || (progress.hostId == hostId && progress.sessionId == sessionId)) {
                "recovery progress must belong to the same session"
            }
            val recoveryKeys = recoveryPageKeys.toSet()
            require(recoveryKeys.isNotEmpty() && recoveryKeys.all { parseRecoveryHistoryPageKey(it) != null }) {
                "recovery page keys must encode their next cursor"
            }

            val createdReferences = mutableListOf<String>()
            val replacements = try {
                stageHistoryPageEntities(canonicalPages, createdReferences)
            } catch (error: Throwable) {
                createdReferences.forEach { blobStore.delete(hostId, it) }
                throw error
            }
            val dao = database.dshHistoryPageDao()
            var previous = emptyList<DshHistoryPageEntity>()
            var publishedRows = emptyList<DshHistoryPageEntity>()
            try {
                val committed = database.withTransaction {
                    val current = dao.getForSession(hostId, sessionId)
                    val currentState = database.dshSessionSyncStateDao().get(hostId, sessionId)
                    if (historyRecoveryRevision(current, currentState) != expectedRevision) {
                        false
                    } else {
                        previous = current
                        dao.upsertAll(replacements)
                        recoveryKeys.forEach { key -> dao.delete(hostId, sessionId, key) }
                        progress?.let { database.dshSessionSyncStateDao().upsert(it.toEntity()) }
                        // This transaction replaces only the canonical keys and removes only
                        // recovery keys, so the final reference set is known without a
                        // post-commit Room read that could be cancelled after publication.
                        val replacementKeys = replacements.mapTo(mutableSetOf()) { it.pageKey }
                        publishedRows = current.filterNot { row ->
                            row.pageKey in recoveryKeys || row.pageKey in replacementKeys
                        } + replacements
                        true
                    }
                }
                if (!committed) {
                    createdReferences.forEach { blobStore.delete(hostId, it) }
                    return@withHistoryPageLock DshRecoveredHistoryCommit.Stale
                }
                // Room now owns these durable references. Nothing after this point may delete
                // them, including a cancellation while rebuilding the disposable preview.
                createdReferences.clear()
                deleteUnreferencedHistoryReferences(hostId, previous, publishedRows)
                try {
                    writeHistoryPreviewLocked(hostId, sessionId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The canonical index is authoritative after publication. Preview generation
                    // can be retried independently by the local preparation pass.
                }
                DshRecoveredHistoryCommit.Committed
            } catch (error: Throwable) {
                createdReferences.forEach { blobStore.delete(hostId, it) }
                throw error
            }
        }
    }

    private fun stageHistoryPageEntities(
        pages: List<DshHistoryPage>,
        createdReferences: MutableList<String>,
    ): List<DshHistoryPageEntity> = pages.map { page ->
        val entriesBytes = page.entriesJson.toByteArray(Charsets.UTF_8)
        val entriesRef = try {
            blobStore.write(page.hostId, "history", entriesBytes).also(createdReferences::add)
        } finally {
            entriesBytes.fill(0)
        }
        val projectionsRef = page.projectionsJson?.let { projections ->
            val projectionBytes = projections.toByteArray(Charsets.UTF_8)
            try {
                blobStore.write(page.hostId, "projection", projectionBytes).also(createdReferences::add)
            } finally {
                projectionBytes.fill(0)
            }
        }
        page.toEntity(entriesRef, projectionsRef)
    }

    private fun historyRecoveryRevision(
        rows: List<DshHistoryPageEntity>,
        state: DshSessionSyncStateEntity?,
    ): String = MessageDigest.getInstance("SHA-256")
        .digest(
            buildString {
                append(historyRowsSourceVersion(rows))
                append('\u0000')
                if (state != null) {
                    listOf(
                        state.hostId,
                        state.sessionId,
                        state.lastAppliedSeq,
                        state.lastKnownServerSeq,
                        state.oldestCachedSeq,
                        state.historyComplete,
                        state.generation,
                        state.snapshotId,
                        state.baselineSeq,
                        state.baselineEstablished,
                        state.lastNotifiedSeq,
                        state.lastNotifiedKind,
                    ).forEach { value -> append(value).append('\u0000') }
                }
            }.toByteArray(Charsets.UTF_8),
        )
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    /**
     * Atomically replaces one session's page index after a legacy cache has been compacted.
     * New encrypted blobs are durable before Room switches references; old blobs are deleted only
     * after the transaction commits, so a crash can cause harmless orphan files but not skipped
     * history.
     */
    suspend fun replaceHistoryPages(
        pages: List<DshHistoryPage>,
        expectedCurrent: List<DshHistoryPage>? = null,
    ): Boolean {
        val owner = pages.firstOrNull() ?: return false
        return withHistoryPageLock(owner.hostId, owner.sessionId) {
            replaceHistoryPagesLocked(pages, expectedCurrent = expectedCurrent)
        }
    }

    private suspend fun replaceHistoryPagesLocked(
        pages: List<DshHistoryPage>,
        expectedCurrent: List<DshHistoryPage>? = null,
        expectedSourceVersion: String? = null,
    ): Boolean {
        if (pages.isEmpty()) return false
        val hostId = pages.first().hostId
        val sessionId = pages.first().sessionId
        require(hostId.isNotBlank() && sessionId.isNotBlank()) { "history owner must not be blank" }
        require(pages.all { it.hostId == hostId && it.sessionId == sessionId }) {
            "replacement pages must belong to one session"
        }
        require(pages.map { it.pageKey }.toSet().size == pages.size) {
            "replacement page keys must be unique"
        }

        val dao = database.dshHistoryPageDao()
        val previous = dao.getForSession(hostId, sessionId)
        if (
            expectedSourceVersion != null &&
            historyRowsSourceVersion(previous.filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }) != expectedSourceVersion
        ) {
            return false
        }
        if (expectedCurrent != null) {
            val expectedByKey = expectedCurrent.associateBy { it.pageKey }
            val unchanged = previous.size == expectedByKey.size && previous.all { row ->
                val expected = expectedByKey[row.pageKey] ?: return@all false
                val entries = blobStore.read(hostId, row.entriesRef)?.toString(Charsets.UTF_8)
                val projections = row.projectionsRef?.let { reference ->
                    blobStore.read(hostId, reference)?.toString(Charsets.UTF_8)
                }
                row.fetchedAt == expected.fetchedAt &&
                    entries == expected.entriesJson &&
                    projections == expected.projectionsJson
            }
            if (!unchanged) return false
        }
        val createdReferences = mutableListOf<String>()
        val replacements = try {
            stageHistoryPageEntities(pages, createdReferences)
        } catch (error: Throwable) {
            createdReferences.forEach { blobStore.delete(hostId, it) }
            throw error
        }

        try {
            database.withTransaction {
                dao.deleteForSession(hostId, sessionId)
                dao.upsertAll(replacements)
            }
        } catch (error: Throwable) {
            createdReferences.forEach { blobStore.delete(hostId, it) }
            throw error
        }
        deleteUnreferencedHistoryReferences(
            hostId = hostId,
            previous = previous,
            current = dao.getForSession(hostId, sessionId),
        )
        writeHistoryPreviewLocked(hostId, sessionId)
        return true
    }

    private suspend fun saveHistoryPageLocked(page: DshHistoryPage) {
        require(page.hostId.isNotBlank()) { "hostId must not be blank" }
        require(page.sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(page.pageKey.isNotBlank()) { "pageKey must not be blank" }
        saveHistoryPagesLocked(listOf(page))
    }

    /** All new blobs are durable before one Room transaction publishes their index rows. */
    private suspend fun saveHistoryPagesLocked(pages: List<DshHistoryPage>) {
        if (pages.isEmpty()) return
        val hostId = pages.first().hostId
        val sessionId = pages.first().sessionId
        require(pages.all { it.hostId == hostId && it.sessionId == sessionId }) {
            "history pages must belong to one session"
        }
        require(pages.map(DshHistoryPage::pageKey).toSet().size == pages.size) {
            "history page keys must be unique"
        }
        val dao = database.dshHistoryPageDao()
        val previous = pages.mapNotNull { page -> dao.get(hostId, sessionId, page.pageKey) }
        val createdReferences = mutableListOf<String>()
        val replacements = try {
            stageHistoryPageEntities(pages, createdReferences)
        } catch (error: Throwable) {
            createdReferences.forEach { blobStore.delete(hostId, it) }
            throw error
        }
        try {
            database.withTransaction { dao.upsertAll(replacements) }
        } catch (error: Throwable) {
            createdReferences.forEach { blobStore.delete(hostId, it) }
            throw error
        }
        deleteUnreferencedHistoryReferences(
            hostId = hostId,
            previous = previous,
            current = dao.getForSession(hostId, sessionId),
        )
    }

    suspend fun getHistoryPage(hostId: String, sessionId: String, pageKey: String): DshHistoryPage? = withHistoryPageLock(hostId, sessionId) {
        getHistoryPageLocked(hostId, sessionId, pageKey)
    }

    /** Checks a Room page header without opening or decrypting the referenced history blob. */
    suspend fun hasHistoryPage(hostId: String, sessionId: String, pageKey: String): Boolean = withHistoryPageLock(hostId, sessionId) {
        database.dshHistoryPageDao().get(hostId, sessionId, pageKey) != null
    }

    /**
     * Returns the first sequence in latest only when its encrypted page remains within the
     * bounded local-read budget. A legacy oversized or unreadable page stays authoritative and
     * leaves the caller's backfill cursor unchanged.
     */
    suspend fun earliestLatestHistorySequenceIfBounded(hostId: String, sessionId: String): Long? = withHistoryPageLock(hostId, sessionId) {
        val row = database.dshHistoryPageDao().get(hostId, sessionId, LATEST_PAGE) ?: return@withHistoryPageLock null
        try {
            readBoundedHistoryEntries(row).mapNotNull(::historyEntrySequence).minOrNull()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reads one encrypted page and the matching Room headers atomically. The headers are metadata
     * only, so callers can choose another page without opening every encrypted blob.
     */
    suspend fun getHistoryPageSnapshot(
        hostId: String,
        sessionId: String,
        pageKey: String,
    ): DshHistoryPageSnapshot? = withHistoryPageLock(hostId, sessionId) {
        val page = getHistoryPageLocked(hostId, sessionId, pageKey) ?: return@withHistoryPageLock null
        DshHistoryPageSnapshot(
            page = page,
            headers = database.dshHistoryPageDao().getHeadersForSession(hostId, sessionId)
                .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) },
        )
    }

    private fun decodeHistoryPageRow(row: DshHistoryPageEntity): DshHistoryPage? {
        val hostId = row.hostId
        val entries = blobStore.read(hostId, row.entriesRef)?.toString(Charsets.UTF_8) ?: return null
        val projections = row.projectionsRef?.let { blobStore.read(hostId, it)?.toString(Charsets.UTF_8) }
        return DshHistoryPage(
            hostId = row.hostId,
            sessionId = row.sessionId,
            pageKey = row.pageKey,
            beforeSeq = row.beforeSeq,
            hasMore = row.hasMore,
            entriesJson = entries,
            projectionsJson = projections,
            fetchedAt = row.fetchedAt,
        )
    }

    private suspend fun getHistoryPageLocked(hostId: String, sessionId: String, pageKey: String): DshHistoryPage? = database.dshHistoryPageDao()
        .get(hostId, sessionId, pageKey)
        ?.let(::decodeHistoryPageRow)

    suspend fun listHistoryPages(hostId: String, sessionId: String): List<DshHistoryPage> = withHistoryPageLock(hostId, sessionId) {
        database.dshHistoryPageDao()
            .getForSession(hostId, sessionId)
            .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
            .mapNotNull(::decodeHistoryPageRow)
    }

    /** Returns only Room metadata and never opens or decrypts history/projection blobs. */
    suspend fun listHistoryPageHeaders(hostId: String, sessionId: String): List<DshHistoryPageHeader> = withHistoryPageLock(hostId, sessionId) {
        database.dshHistoryPageDao()
            .getHeadersForSession(hostId, sessionId)
            .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
    }

    private suspend fun prepareHistoryPreviewLocked(owner: DshHistoryOwner): Boolean {
        val allRows = database.dshHistoryPageDao().getForSession(owner.hostId, owner.sessionId)
        // A recovery spool owns its own atomic commit and must not be compacted out from under it.
        if (allRows.any { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }) return false
        val rows = allRows
        if (rows.isEmpty()) return false
        val previewSource = previewSourceRows(rows)
        val sourceVersion = historyPreviewSourceVersion(previewSource)
        val sourcePages = previewSource.map { row -> readBoundedPreviewSourcePage(row) }
        val existingPreview = readHistoryPreview(owner.hostId, owner.sessionId)
        if (
            sourcePages.size == previewSource.size &&
            existingPreview?.sourceVersion == sourceVersion &&
            existingPreview.layoutVersion == HISTORY_CACHE_LAYOUT_VERSION &&
            isSharedHistoryCacheLayout(rows, sourcePages)
        ) {
            return false
        }
        if (isSharedHistoryCacheLayout(rows, sourcePages)) {
            if (!writeHistoryPreviewLocked(owner.hostId, owner.sessionId)) {
                throw IllegalStateException("history preview write failed")
            }
            return true
        }

        val staged = stageLegacyHistoryConversionLocked(owner, rows)
        // Keep the old payload outside replaceHistoryPreviewLocked so a failed replacement can
        // never turn an existing first-frame preview into a delete.
        var previousPreview: ByteArray? = readHistoryPreviewPayloadLocked(owner.hostId, owner.sessionId)
        try {
            replaceHistoryPreviewLocked(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                payload = staged.previewPayload,
                expectedSourceVersion = staged.previewSourceVersion,
            )
            val committed = publishStagedHistoryConversionLocked(
                owner = owner,
                expectedSourceVersion = historyRowsSourceVersion(rows),
                staged = staged,
            )
            if (!committed) {
                restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
                staged.deleteCreatedReferences(owner.hostId)
                return false
            }
            previousPreview?.fill(0)
            previousPreview = null
            // replaceHistoryPreviewLocked already authenticated the staged preview before the
            // Room publication. Do not re-read or roll back a committed canonical index here:
            // a later preview failure is disposable and will be repaired independently.
            return true
        } catch (cancelled: CancellationException) {
            restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
            staged.deleteCreatedReferences(owner.hostId)
            throw cancelled
        } catch (error: Throwable) {
            restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
            staged.deleteCreatedReferences(owner.hostId)
            throw error
        } finally {
            previousPreview?.fill(0)
            staged.previewPayload.fill(0)
        }
    }

    /**
     * Converts one owner in two bounded passes. The first pass retains page metadata only; the
     * second pass keeps one source page, one unfinished 128-event segment, and a 256-event tail.
     * A normal overlapping source page is verified against a staged encrypted segment on demand.
     */
    private suspend fun stageLegacyHistoryConversionLocked(
        owner: DshHistoryOwner,
        rows: List<DshHistoryPageEntity>,
    ): StagedHistoryConversion {
        val sources = rows.mapIndexed { order, row -> inspectHistorySourcePage(row, order) }
        val latest = sources.singleOrNull { it.row.pageKey == LATEST_PAGE }
        val ordered = sources
            .asSequence()
            .filterNot { it.row.pageKey == LATEST_PAGE }
            .onEach { source ->
                require(source.minSequence != null && source.maxSequence != null) {
                    "non-latest history page is empty or has no ordered sequence"
                }
            }
            .sortedWith(
                compareBy<SourceHistoryPage> { it.minSequence }
                    .thenBy { it.maxSequence }
                    .thenBy { it.stableOrder },
            )
            .toMutableList()
        latest?.let(ordered::add)

        val createdReferences = mutableListOf<String>()
        val canonicalizer = BoundedHistoryCanonicalizer(owner, createdReferences)
        try {
            ordered.forEach { source ->
                val entries = readBoundedHistoryEntries(source.row)
                val reread = inspectHistorySourceEntries(source.row, entries, source.stableOrder)
                check(
                    reread.minSequence == source.minSequence &&
                        reread.maxSequence == source.maxSequence,
                ) { "history source changed while being prepared" }
                for (entry in entries) canonicalizer.append(entry)
            }
            val latestRow = canonicalizer.finish(
                hasMore = latest?.row?.hasMore ?: rows.any { it.hasMore },
                projectionsRef = latest?.row?.projectionsRef
                    ?: ordered.asReversed().firstNotNullOfOrNull { it.row.projectionsRef },
            )
            val finalRows = canonicalizer.stagedEntities() + latestRow
            val sourceRows = previewSourceRows(finalRows)
            val previewPayload = encodePreparedHistoryPreview(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                sourceRows = sourceRows,
                entries = canonicalizer.latestEntries(),
            )
            return StagedHistoryConversion(
                rows = finalRows,
                createdReferences = createdReferences,
                previewPayload = previewPayload,
                previewSourceVersion = historyPreviewSourceVersion(sourceRows),
            )
        } catch (error: Throwable) {
            createdReferences.forEach { blobStore.delete(owner.hostId, it) }
            throw error
        }
    }

    private suspend fun inspectHistorySourcePage(
        row: DshHistoryPageEntity,
        stableOrder: Int,
    ): SourceHistoryPage = inspectHistorySourceEntries(row, readBoundedHistoryEntries(row), stableOrder)

    private fun inspectHistorySourceEntries(
        row: DshHistoryPageEntity,
        entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
        stableOrder: Int,
    ): SourceHistoryPage {
        var previousSequence: Long? = null
        var previousEntry: com.dsh.t.remote.model.DshHistoryEntry? = null
        entries.forEach { entry ->
            val sequence = historyEntrySequence(entry)
                ?: throw IllegalStateException("history page ${row.pageKey} has an unsequenced entry")
            val prior = previousSequence
            if (prior != null && sequence < prior) {
                throw IllegalStateException("history page ${row.pageKey} is not sequence ordered")
            }
            if (prior == sequence && !sameHistoryEntry(previousEntry, entry)) {
                throw IllegalStateException("history page ${row.pageKey} has conflicting duplicate sequence $sequence")
            }
            previousSequence = sequence
            previousEntry = entry
        }
        return SourceHistoryPage(
            row = row,
            minSequence = entries.firstOrNull()?.let(::historyEntrySequence),
            maxSequence = entries.lastOrNull()?.let(::historyEntrySequence),
            stableOrder = stableOrder,
        )
    }

    private fun sameHistoryEntry(
        first: com.dsh.t.remote.model.DshHistoryEntry?,
        second: com.dsh.t.remote.model.DshHistoryEntry,
    ): Boolean = first != null && first.eventJson == second.eventJson && first.viewJson == second.viewJson

    private fun readBoundedHistoryEntries(row: DshHistoryPageEntity): List<com.dsh.t.remote.model.DshHistoryEntry> {
        val bytes = when (
            val result = blobStore.readBounded(
                hostId = row.hostId,
                reference = row.entriesRef,
                maxEncryptedBytes = HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES,
            )
        ) {
            is DshBoundedBlobRead.Value -> result.bytes

            is DshBoundedBlobRead.TooLarge -> throw HistoryPreparationOversizedException(result.encryptedBytes)

            DshBoundedBlobRead.MissingOrUnreadable ->
                throw IllegalStateException("history cache page ${row.pageKey} is unreadable")
        }
        return try {
            decodeHistoryEntriesJsonStrict(bytes.toString(Charsets.UTF_8))
        } finally {
            bytes.fill(0)
        }
    }

    /** Strictly validates a bounded source page while retaining only its requested tail. */
    private fun readBoundedPreviewSourcePage(
        row: DshHistoryPageEntity,
        tailLimit: Int = HISTORY_PREVIEW_EVENT_LIMIT,
    ): BoundedPreviewSourcePage {
        require(tailLimit > 0) { "history tail limit must be positive" }
        val bytes = when (
            val result = blobStore.readBounded(
                hostId = row.hostId,
                reference = row.entriesRef,
                maxEncryptedBytes = HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES,
            )
        ) {
            is DshBoundedBlobRead.Value -> result.bytes

            is DshBoundedBlobRead.TooLarge -> throw HistoryPreparationOversizedException(result.encryptedBytes)

            DshBoundedBlobRead.MissingOrUnreadable ->
                throw IllegalStateException("history cache page ${row.pageKey} is unreadable")
        }
        return try {
            val array = JSONArray(bytes.toString(Charsets.UTF_8))
            val firstRetained = (array.length() - tailLimit).coerceAtLeast(0)
            val tail = ArrayList<com.dsh.t.remote.model.DshHistoryEntry>(array.length() - firstRetained)
            for (index in 0 until array.length()) {
                val item = array.get(index) as? JSONObject
                    ?: throw IllegalArgumentException("history entry $index is not an object")
                require(item.has("event") && !item.isNull("event")) {
                    "history entry $index has no event"
                }
                if (index >= firstRetained) {
                    tail += com.dsh.t.remote.model.DshHistoryEntry(
                        eventJson = item.get("event").toString(),
                        viewJson = item.opt("view")?.takeUnless { it == JSONObject.NULL }?.toString(),
                    )
                }
            }
            BoundedPreviewSourcePage(row = row, tailEntries = tail, totalEntryCount = array.length())
        } finally {
            bytes.fill(0)
        }
    }

    private fun readBoundedBlobText(hostId: String, reference: String): String {
        val bytes = when (
            val result = blobStore.readBounded(
                hostId = hostId,
                reference = reference,
                maxEncryptedBytes = HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES,
            )
        ) {
            is DshBoundedBlobRead.Value -> result.bytes
            is DshBoundedBlobRead.TooLarge -> throw HistoryPreparationOversizedException(result.encryptedBytes)
            DshBoundedBlobRead.MissingOrUnreadable -> throw IllegalStateException("history projection is unreadable")
        }
        return try {
            bytes.toString(Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    private inner class BoundedHistoryCanonicalizer(
        private val owner: DshHistoryOwner,
        private val createdReferences: MutableList<String>,
    ) {
        private val unfinishedSegment = ArrayList<com.dsh.t.remote.model.DshHistoryEntry>(HISTORY_CACHE_SEGMENT_SIZE)
        private val latestTail = java.util.ArrayDeque<com.dsh.t.remote.model.DshHistoryEntry>()
        private val stagedSegments = mutableListOf<StagedHistorySegment>()
        private var lastAcceptedSequence: Long? = null

        suspend fun append(entry: com.dsh.t.remote.model.DshHistoryEntry) {
            val sequence = historyEntrySequence(entry)
                ?: throw IllegalStateException("history conversion encountered an unsequenced entry")
            val last = lastAcceptedSequence
            if (last != null && sequence <= last) {
                val existing = existingEntry(sequence)
                    ?: throw IllegalStateException("history source order cannot place sequence $sequence")
                if (!sameHistoryEntry(existing, entry)) {
                    throw IllegalStateException("history sequence $sequence has conflicting cached content")
                }
                return
            }
            if (last != null && sequence != last + 1L) {
                throw IllegalStateException("history source has a sequence gap before $sequence")
            }
            latestTail.addLast(entry)
            lastAcceptedSequence = sequence
            if (latestTail.size > HISTORY_CACHE_LATEST_EVENT_LIMIT) {
                unfinishedSegment += latestTail.removeFirst()
                if (unfinishedSegment.size == HISTORY_CACHE_SEGMENT_SIZE) stageUnfinishedSegment()
            }
        }

        fun stagedEntities(): List<DshHistoryPageEntity> = stagedSegments.map(StagedHistorySegment::entity)

        fun latestEntries(): List<com.dsh.t.remote.model.DshHistoryEntry> = latestTail.toList()

        suspend fun finish(hasMore: Boolean, projectionsRef: String?): DshHistoryPageEntity {
            if (unfinishedSegment.isNotEmpty()) {
                while (unfinishedSegment.size < HISTORY_CACHE_SEGMENT_SIZE && latestTail.isNotEmpty()) {
                    unfinishedSegment += latestTail.removeFirst()
                }
                check(unfinishedSegment.size == HISTORY_CACHE_SEGMENT_SIZE) {
                    "history conversion cannot seal its final segment"
                }
                stageUnfinishedSegment()
            }
            check(latestTail.size <= HISTORY_CACHE_LATEST_EVENT_LIMIT) { "history latest tail exceeds limit" }
            val entriesJson = latestTail.toList().toHistoryEntriesJson()
            val entriesRef = writeStagedEntries(entriesJson)
            return DshHistoryPageEntity(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                pageKey = LATEST_PAGE,
                beforeSeq = null,
                hasMore = hasMore,
                entriesRef = entriesRef,
                projectionsRef = projectionsRef,
                fetchedAt = System.currentTimeMillis(),
            )
        }

        private suspend fun existingEntry(sequence: Long): com.dsh.t.remote.model.DshHistoryEntry? {
            unfinishedSegment.firstOrNull { historyEntrySequence(it) == sequence }?.let { return it }
            latestTail.firstOrNull { historyEntrySequence(it) == sequence }?.let { return it }
            val staged = stagedSegments.firstOrNull { sequence in it.firstSequence..it.lastSequence } ?: return null
            return readBoundedHistoryEntries(staged.entity).singleOrNull { historyEntrySequence(it) == sequence }
        }

        private fun stageUnfinishedSegment() {
            check(unfinishedSegment.size == HISTORY_CACHE_SEGMENT_SIZE) { "history segment must contain 128 entries" }
            val first = historyEntrySequence(unfinishedSegment.first())
                ?: throw IllegalStateException("history segment has no first sequence")
            val last = historyEntrySequence(unfinishedSegment.last())
                ?: throw IllegalStateException("history segment has no last sequence")
            check(last - first + 1L == HISTORY_CACHE_SEGMENT_SIZE.toLong()) {
                "history segment is not contiguous"
            }
            unfinishedSegment.zipWithNext().forEach { (left, right) ->
                check(historyEntrySequence(right) == historyEntrySequence(left)?.plus(1L)) {
                    "history segment is not contiguous"
                }
            }
            val entity = DshHistoryPageEntity(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                pageKey = "segment:$first:$last",
                beforeSeq = first,
                hasMore = true,
                entriesRef = writeStagedEntries(unfinishedSegment.toHistoryEntriesJson()),
                projectionsRef = null,
                fetchedAt = System.currentTimeMillis(),
            )
            stagedSegments += StagedHistorySegment(entity, first, last)
            unfinishedSegment.clear()
        }

        private fun writeStagedEntries(entriesJson: String): String {
            val bytes = entriesJson.toByteArray(Charsets.UTF_8)
            try {
                if (bytes.size.toLong() > HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES - HISTORY_ENCRYPTION_OVERHEAD_BYTES) {
                    throw HistoryPreparationOversizedException(bytes.size.toLong() + HISTORY_ENCRYPTION_OVERHEAD_BYTES)
                }
                return blobStore.write(owner.hostId, "history", bytes).also(createdReferences::add)
            } finally {
                bytes.fill(0)
            }
        }
    }

    private fun encodePreparedHistoryPreview(
        hostId: String,
        sessionId: String,
        sourceRows: List<DshHistoryPageEntity>,
        entries: List<com.dsh.t.remote.model.DshHistoryEntry>,
    ): ByteArray {
        require(sourceRows.isNotEmpty()) { "prepared history preview has no source rows" }
        val preview = DshHistoryPreview(
            hostId = hostId,
            sessionId = sessionId,
            entriesJson = boundPreviewEntries(entries).toHistoryEntriesJson(),
            projectionsJson = null,
            sourceVersion = historyPreviewSourceVersion(sourceRows),
            layoutVersion = HISTORY_CACHE_LAYOUT_VERSION,
            createdAt = System.currentTimeMillis(),
        )
        return encodeHistoryPreview(preview).also { payload ->
            require(payload.size <= HISTORY_PREVIEW_MAX_BYTES) { "prepared history preview exceeds limit" }
        }
    }

    private suspend fun replaceHistoryPreviewLocked(
        hostId: String,
        sessionId: String,
        payload: ByteArray,
        expectedSourceVersion: String,
    ) {
        previewBlobStore.writeNamed(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId), payload)
        check(readHistoryPreview(hostId, sessionId)?.sourceVersion == expectedSourceVersion) {
            "history preview atomic replacement did not verify"
        }
    }

    private fun restoreHistoryPreviewLocked(hostId: String, sessionId: String, previous: ByteArray?) {
        if (previous == null) {
            previewBlobStore.delete(
                hostId,
                previewBlobStore.namedReference(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId)),
            )
        } else {
            previewBlobStore.writeNamed(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId), previous)
        }
    }

    private suspend fun publishStagedHistoryConversionLocked(
        owner: DshHistoryOwner,
        expectedSourceVersion: String,
        staged: StagedHistoryConversion,
    ): Boolean {
        val dao = database.dshHistoryPageDao()
        val previous = dao.getForSession(owner.hostId, owner.sessionId)
        val committed = database.withTransaction {
            val current = dao.getForSession(owner.hostId, owner.sessionId)
            if (historyRowsSourceVersion(current) != expectedSourceVersion) {
                false
            } else {
                dao.deleteForSession(owner.hostId, owner.sessionId)
                dao.upsertAll(staged.rows)
                true
            }
        }
        if (!committed) return false
        // The transaction replaces the whole owner index, so [staged.rows] is the exact final
        // reference set. Transfer its durable blobs before any later work can throw or cancel.
        staged.createdReferences.clear()
        deleteUnreferencedHistoryReferences(
            hostId = owner.hostId,
            previous = previous,
            current = staged.rows,
        )
        return true
    }

    private fun StagedHistoryConversion.deleteCreatedReferences(hostId: String) {
        createdReferences.forEach { blobStore.delete(hostId, it) }
        createdReferences.clear()
    }

    private fun deleteUnreferencedHistoryReferences(
        hostId: String,
        previous: List<DshHistoryPageEntity>,
        current: List<DshHistoryPageEntity>,
    ) {
        val retained = current.flatMapTo(mutableSetOf()) { row ->
            buildList {
                add(row.entriesRef)
                row.projectionsRef?.let(::add)
            }
        }
        previous.forEach { row ->
            sequenceOf(row.entriesRef, row.projectionsRef).filterNotNull().filterNot(retained::contains)
                .forEach { reference ->
                    // Reference reclamation is best effort after a Room commit. A path-resolution
                    // failure must not make the caller treat the already-published index as
                    // failed, because a final row can intentionally reuse this reference.
                    try {
                        blobStore.delete(hostId, reference)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Unit
                    }
                }
        }
    }

    private suspend fun writeHistoryPreviewLocked(hostId: String, sessionId: String): Boolean = try {
        val rows = canonicalHistoryRows(hostId, sessionId)
        val sourceRows = previewSourceRows(rows)
        if (sourceRows.isEmpty()) return false
        val sourcePages = sourceRows.map { row -> readBoundedPreviewSourcePage(row) }
        if (sourcePages.size != sourceRows.size) return false
        val entries = deduplicateHistoryEntries(sourcePages.flatMap(BoundedPreviewSourcePage::tailEntries))
        val previewEntries = boundPreviewEntries(entries)
        val preview = DshHistoryPreview(
            hostId = hostId,
            sessionId = sessionId,
            entriesJson = previewEntries.toHistoryEntriesJson(),
            // Projection metadata can be much larger than a readable history snippet and is not
            // needed for the first timeline body. Full hydration opens it only after the draw.
            projectionsJson = null,
            sourceVersion = historyPreviewSourceVersion(sourceRows),
            layoutVersion = if (isSharedHistoryCacheLayout(rows, sourcePages)) {
                HISTORY_CACHE_LAYOUT_VERSION
            } else {
                0
            },
            createdAt = System.currentTimeMillis(),
        )
        val payload = encodeHistoryPreview(preview)
        try {
            if (payload.size > HISTORY_PREVIEW_MAX_BYTES) return false
            previewBlobStore.writeNamed(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId), payload)
            true
        } finally {
            payload.fill(0)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun canonicalHistoryRows(hostId: String, sessionId: String): List<DshHistoryPageEntity> = database.dshHistoryPageDao()
        .getForSession(hostId, sessionId)
        .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }

    private fun previewSourceRows(rows: List<DshHistoryPageEntity>): List<DshHistoryPageEntity> {
        val latest = rows.firstOrNull { it.pageKey == LATEST_PAGE }
        val older = rows.asSequence()
            .filterNot { it.pageKey == LATEST_PAGE }
            .sortedWith(
                compareByDescending<DshHistoryPageEntity> { canonicalSegmentEnd(it.pageKey) ?: Long.MIN_VALUE }
                    .thenByDescending { it.fetchedAt },
            )
            .take(HISTORY_PREVIEW_SOURCE_OLDER_PAGE_LIMIT)
            .toList()
        return buildList {
            latest?.let(::add)
            addAll(older)
        }
    }

    private fun canonicalSegmentEnd(pageKey: String): Long? = CANONICAL_SEGMENT_PAGE_KEY.matchEntire(pageKey)
        ?.groupValues
        ?.getOrNull(2)
        ?.toLongOrNull()

    /**
     * This is deliberately metadata-led: preparation must avoid decrypting every old body just
     * to decide that a prior successful conversion is ready. The latest page is already one of
     * the preview sources and proves the only size-bound invariant.
     */
    private fun isSharedHistoryCacheLayout(
        rows: List<DshHistoryPageEntity>,
        sourcePages: List<BoundedPreviewSourcePage>,
    ): Boolean {
        val latest = sourcePages.firstOrNull { it.row.pageKey == LATEST_PAGE } ?: return false
        if (latest.totalEntryCount > HISTORY_CACHE_LATEST_EVENT_LIMIT) return false
        return rows.all { row ->
            if (row.pageKey == LATEST_PAGE) {
                row.beforeSeq == null
            } else {
                CANONICAL_SEGMENT_PAGE_KEY.matchEntire(row.pageKey)?.let { match ->
                    val first = match.groupValues[1].toLongOrNull()
                    val last = match.groupValues[2].toLongOrNull()
                    first != null &&
                        last != null &&
                        last >= first &&
                        last - first + 1L == HISTORY_CACHE_SEGMENT_SIZE.toLong() &&
                        row.beforeSeq == first &&
                        row.hasMore
                } == true
            }
        }
    }

    private fun historyRowsSourceVersion(rows: List<DshHistoryPageEntity>): String = historySourceVersion(rows)

    private fun historyPreviewSourceVersion(rows: List<DshHistoryPageEntity>): String = historySourceVersion(rows)

    private fun historySourceVersion(rows: List<DshHistoryPageEntity>): String = MessageDigest.getInstance("SHA-256")
        .digest(
            rows.sortedBy(DshHistoryPageEntity::pageKey)
                .joinToString(separator = "\n") { row ->
                    listOf(
                        row.pageKey,
                        row.beforeSeq?.toString().orEmpty(),
                        row.hasMore.toString(),
                        row.entriesRef,
                        row.projectionsRef.orEmpty(),
                        row.fetchedAt.toString(),
                    ).joinToString(separator = "\u0000")
                }.toByteArray(Charsets.UTF_8),
        )
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun historyPreviewName(hostId: String, sessionId: String): String = MessageDigest.getInstance("SHA-256")
        .digest("$hostId\u0000$sessionId".toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun canonicalLayoutMatches(
        existing: List<DshHistoryPage>,
        expected: List<DshHistoryPage>,
    ): Boolean {
        val existingByKey = existing.associateBy(DshHistoryPage::pageKey)
        return existingByKey.size == expected.size && expected.all { page ->
            existingByKey[page.pageKey]?.let { current ->
                current.beforeSeq == page.beforeSeq &&
                    current.hasMore == page.hasMore &&
                    current.entriesJson == page.entriesJson &&
                    current.projectionsJson == page.projectionsJson
            } == true
        }
    }

    suspend fun getDraft(hostId: String, sessionId: String): DshSessionDraft? {
        val row = database.dshSessionDraftDao().get(hostId, sessionId) ?: return null
        val payload = blobStore.read(hostId, row.payloadRef)?.toString(Charsets.UTF_8) ?: return null
        return runCatching { decodeDraft(row.hostId, row.sessionId, row.updatedAt, payload) }.getOrNull()
    }

    suspend fun saveDraft(draft: DshSessionDraft) {
        require(draft.hostId.isNotBlank()) { "hostId must not be blank" }
        require(draft.sessionId.isNotBlank()) { "sessionId must not be blank" }
        val dao = database.dshSessionDraftDao()
        val previous = dao.get(draft.hostId, draft.sessionId)
        val payloadRef = blobStore.write(
            draft.hostId,
            "draft",
            encodeDraft(draft).toByteArray(Charsets.UTF_8),
        )
        try {
            dao.upsert(
                DshSessionDraftEntity(
                    hostId = draft.hostId,
                    sessionId = draft.sessionId,
                    payloadRef = payloadRef,
                    updatedAt = draft.updatedAt,
                ),
            )
        } catch (error: Throwable) {
            blobStore.delete(draft.hostId, payloadRef)
            throw error
        }
        previous?.payloadRef?.let { blobStore.delete(draft.hostId, it) }
    }

    suspend fun deleteDraft(hostId: String, sessionId: String) {
        val row = database.dshSessionDraftDao().get(hostId, sessionId)
        database.dshSessionDraftDao().delete(hostId, sessionId)
        row?.let { blobStore.delete(hostId, it.payloadRef) }
    }

    fun observeFileUploads(hostId: String, sessionId: String): Flow<List<DshFileUpload>> = database.dshFileUploadDao().observeForSession(hostId, sessionId).map { rows ->
        rows.mapNotNull { row ->
            blobStore.read(row.hostId, row.payloadRef)
                ?.toString(Charsets.UTF_8)
                ?.let { payload -> runCatching { row.toFileUpload(payload) }.getOrNull() }
        }
    }

    suspend fun getFileUpload(hostId: String, sessionId: String, transferId: String): DshFileUpload? = database.dshFileUploadDao().get(hostId, sessionId, transferId)?.let { row ->
        blobStore.read(row.hostId, row.payloadRef)
            ?.toString(Charsets.UTF_8)
            ?.let { payload -> runCatching { row.toFileUpload(payload) }.getOrNull() }
    }

    suspend fun listFileUploads(hostId: String, sessionId: String): List<DshFileUpload> = database.dshFileUploadDao().getForSession(hostId, sessionId).mapNotNull { row ->
        blobStore.read(row.hostId, row.payloadRef)
            ?.toString(Charsets.UTF_8)
            ?.let { payload -> runCatching { row.toFileUpload(payload) }.getOrNull() }
    }

    suspend fun listRecoverableFileUploads(hostId: String): List<DshFileUpload> = database.dshFileUploadDao().getRecoverableForHost(hostId).mapNotNull { row ->
        blobStore.read(row.hostId, row.payloadRef)
            ?.toString(Charsets.UTF_8)
            ?.let { payload -> runCatching { row.toFileUpload(payload) }.getOrNull() }
    }

    suspend fun saveFileUpload(upload: DshFileUpload) {
        require(upload.hostId.isNotBlank()) { "hostId must not be blank" }
        require(upload.sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(upload.transferId.isNotBlank()) { "transferId must not be blank" }
        require(upload.uri.isNotBlank()) { "upload URI must not be blank" }
        require(upload.displayName.isNotBlank()) { "upload display name must not be blank" }
        require(upload.totalBytes >= 0) { "upload size must not be negative" }
        require(upload.confirmedOffset in 0..upload.totalBytes) { "upload offset is invalid" }
        val dao = database.dshFileUploadDao()
        val previous = dao.get(upload.hostId, upload.sessionId, upload.transferId)
        val payloadRef = blobStore.write(
            upload.hostId,
            "file-upload",
            encodeFileUpload(upload).toByteArray(Charsets.UTF_8),
        )
        try {
            dao.upsert(upload.toEntity(payloadRef))
        } catch (error: Throwable) {
            blobStore.delete(upload.hostId, payloadRef)
            throw error
        }
        previous?.payloadRef?.takeIf { it != payloadRef }?.let { blobStore.delete(upload.hostId, it) }
    }

    suspend fun deleteFileUpload(hostId: String, sessionId: String, transferId: String) {
        val row = database.dshFileUploadDao().get(hostId, sessionId, transferId)
        database.dshFileUploadDao().delete(hostId, sessionId, transferId)
        row?.let { blobStore.delete(hostId, it.payloadRef) }
    }

    suspend fun getSyncState(hostId: String, sessionId: String): DshSessionSyncState? = database.dshSessionSyncStateDao().get(hostId, sessionId)?.toModel()

    suspend fun listSyncStates(hostId: String): List<DshSessionSyncState> = database.dshSessionSyncStateDao().getForHost(hostId).map { it.toModel() }

    suspend fun saveSyncState(state: DshSessionSyncState) {
        require(state.hostId.isNotBlank()) { "hostId must not be blank" }
        require(state.sessionId.isNotBlank()) { "sessionId must not be blank" }
        database.dshSessionSyncStateDao().upsert(state.toEntity())
    }

    suspend fun saveSyncStates(states: List<DshSessionSyncState>) {
        database.dshSessionSyncStateDao().upsertAll(states.map { it.toEntity() })
    }

    /** Stores one pending image as an encrypted no-backup blob and returns its opaque reference. */
    fun saveDraftImage(hostId: String, bytes: ByteArray): String {
        require(bytes.isNotEmpty()) { "image must not be empty" }
        return blobStore.write(hostId, "draft-image", bytes)
    }

    /** Resolves an image reference only inside the owning Host's encrypted blob directory. */
    fun readDraftImage(hostId: String, reference: String): ByteArray? = blobStore.read(hostId, reference)

    fun deleteDraftImage(hostId: String, reference: String) = blobStore.delete(hostId, reference)

    /** Remove all cached projects, sessions, history, drafts and encrypted blobs for one Host. */
    suspend fun clearHost(hostId: String) {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        withAllHistoryPageLocks {
            database.withTransaction {
                database.dshWorkspaceSummaryDao().deleteForHost(hostId)
                database.dshSessionSummaryDao().deleteForHost(hostId)
                database.dshHistoryPageDao().deleteForHost(hostId)
                database.dshSessionDraftDao().deleteForHost(hostId)
                database.dshFileUploadDao().deleteForHost(hostId)
                database.dshGenericFileTransferDao().deleteForHost(hostId)
                database.dshFileBrowserLocationDao().deleteForHost(hostId)
                database.dshSessionSyncStateDao().deleteForHost(hostId)
                val snapshot = database.dshUiSnapshotDao().get()
                if (snapshot?.selectedHostId == hostId || snapshot?.expandedHostId == hostId) {
                    database.dshUiSnapshotDao().upsert(
                        snapshot.copy(
                            selectedHostId = snapshot.selectedHostId.takeUnless { it == hostId },
                            expandedHostId = snapshot.expandedHostId.takeUnless { it == hostId },
                            expandedWorkspaceId = null,
                            scrollAnchor = null,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
            }
            blobStore.deleteHost(hostId)
        }
    }

    /** Tailnet logout has the same data-retention semantics as removing a Host. */
    suspend fun clearForTailnetLogout(hostId: String) = clearHost(hostId)

    private fun encodeDraft(draft: DshSessionDraft): String {
        val images = JSONArray()
        draft.imageRefs.forEach { image ->
            images.put(
                JSONObject()
                    .put("reference", image.reference)
                    .put("mediaType", image.mediaType)
                    .apply { image.name?.let { put("name", it) } }
                    .apply { image.width?.let { put("width", it) } }
                    .apply { image.height?.let { put("height", it) } }
                    .apply { image.policyFingerprint?.let { put("policyFingerprint", it) } }
                    .put("adapted", image.adapted),
            )
        }
        return JSONObject()
            .put("text", draft.text)
            .put("images", images)
            .toString()
    }

    private fun decodeDraft(hostId: String, sessionId: String, updatedAt: Long, payload: String): DshSessionDraft {
        val json = JSONObject(payload)
        val images = json.optJSONArray("images") ?: JSONArray()
        val refs = buildList {
            for (index in 0 until images.length()) {
                val image = images.optJSONObject(index) ?: continue
                val reference = image.optString("reference").takeIf { it.isNotBlank() } ?: continue
                val mediaType = image.optString("mediaType").takeIf { it.isNotBlank() } ?: continue
                add(
                    DshPendingImageRef(
                        reference = reference,
                        mediaType = mediaType,
                        name = image.optString("name").takeIf { it.isNotBlank() },
                        width = image.optInt("width").takeIf { it > 0 },
                        height = image.optInt("height").takeIf { it > 0 },
                        policyFingerprint = image.optString("policyFingerprint").takeIf { it.isNotBlank() },
                        adapted = image.optBoolean("adapted", false),
                    ),
                )
            }
        }
        return DshSessionDraft(hostId, sessionId, json.optString("text"), refs, updatedAt)
    }

    private fun encodeFileUpload(upload: DshFileUpload): String = JSONObject()
        .put("uri", upload.uri)
        .put("displayName", upload.displayName)
        .apply { upload.mediaType?.let { put("mediaType", it) } }
        .apply { upload.handling?.let { put("handling", it.name) } }
        .apply { upload.serverPath?.let { put("serverPath", it) } }
        .apply { upload.genericPrompt?.let { put("genericPrompt", it) } }
        .apply { upload.sha256?.let { put("sha256", it) } }
        .apply { upload.errorMessage?.let { put("errorMessage", it) } }
        .toString()

    private fun DshFileUpload.toEntity(payloadRef: String) = DshFileUploadEntity(
        hostId = hostId,
        sessionId = sessionId,
        transferId = transferId,
        serverUploadId = serverUploadId,
        payloadRef = payloadRef,
        state = state.name,
        totalBytes = totalBytes,
        confirmedOffset = confirmedOffset,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun DshFileUploadEntity.toFileUpload(payload: String): DshFileUpload {
        val json = JSONObject(payload)
        return DshFileUpload(
            hostId = hostId,
            sessionId = sessionId,
            transferId = transferId,
            serverUploadId = serverUploadId,
            uri = json.getString("uri"),
            displayName = json.getString("displayName"),
            mediaType = json.optString("mediaType").takeIf { it.isNotBlank() },
            totalBytes = totalBytes,
            confirmedOffset = confirmedOffset,
            state = runCatching { DshFileUploadState.valueOf(state) }.getOrDefault(DshFileUploadState.FAILED),
            handling = json.optString("handling").takeIf { it.isNotBlank() }
                ?.let { value -> runCatching { AttachmentHandling.valueOf(value) }.getOrNull() },
            serverPath = json.optString("serverPath").takeIf { it.isNotBlank() },
            genericPrompt = json.optString("genericPrompt").takeIf { it.isNotBlank() },
            sha256 = json.optString("sha256").takeIf { it.isNotBlank() },
            errorMessage = json.optString("errorMessage").takeIf { it.isNotBlank() },
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun DshUiSnapshot.toEntity() = DshUiSnapshotEntity(
        selectedHostId = selectedHostId,
        expandedHostId = expandedHostId,
        expandedWorkspaceId = expandedWorkspaceId,
        sortMode = sortMode.name,
        scrollAnchor = scrollAnchor,
        updatedAt = System.currentTimeMillis(),
    )

    private fun DshUiSnapshotEntity.toModel() = DshUiSnapshot(
        selectedHostId = selectedHostId,
        expandedHostId = expandedHostId,
        expandedWorkspaceId = expandedWorkspaceId,
        sortMode = runCatching { DshSortMode.valueOf(sortMode) }.getOrDefault(DshSortMode.RECENT),
        scrollAnchor = scrollAnchor,
    )

    private fun DshWorkspaceSummary.toEntity(rawJsonRef: String?) = DshWorkspaceSummaryEntity(
        hostId = hostId,
        workspaceId = workspaceId,
        title = title,
        path = path,
        sessionIdsJson = JSONArray(sessionIds).toString(),
        createdAt = createdAt,
        updatedAt = updatedAt,
        rawJsonRef = rawJsonRef,
        lastSeenAt = lastSeenAt,
    )

    private fun DshWorkspaceSummaryEntity.toModel(rawJson: ByteArray?) = DshWorkspaceSummary(
        hostId = hostId,
        workspaceId = workspaceId,
        title = title,
        path = path,
        sessionIds = runCatching {
            val array = JSONArray(sessionIdsJson)
            buildList { for (index in 0 until array.length()) add(array.getString(index)) }
        }.getOrDefault(emptyList()),
        createdAt = createdAt,
        updatedAt = updatedAt,
        rawJson = rawJson?.toString(Charsets.UTF_8),
        lastSeenAt = lastSeenAt,
    )

    private fun DshSessionSummary.toEntity(rawJsonRef: String?) = DshSessionSummaryEntity(
        hostId = hostId,
        sessionId = sessionId,
        workspaceId = workspaceId,
        title = title,
        updatedAt = updatedAt,
        running = running,
        blank = blank,
        archived = archived,
        parentSessionId = parentSessionId,
        cwd = cwd,
        agentPreset = agentPreset,
        rawJsonRef = rawJsonRef,
        lastSeenAt = lastSeenAt,
    )

    private fun DshSessionSummaryEntity.toModel(rawJson: ByteArray?) = DshSessionSummary(
        hostId = hostId,
        sessionId = sessionId,
        workspaceId = workspaceId,
        title = title,
        updatedAt = updatedAt,
        running = running,
        blank = blank,
        archived = archived,
        parentSessionId = parentSessionId,
        cwd = cwd,
        agentPreset = agentPreset,
        rawJson = rawJson?.toString(Charsets.UTF_8),
        lastSeenAt = lastSeenAt,
    )

    private fun DshHistoryPage.toEntity(entriesRef: String, projectionsRef: String?) = DshHistoryPageEntity(
        hostId = hostId,
        sessionId = sessionId,
        pageKey = pageKey,
        beforeSeq = beforeSeq,
        hasMore = hasMore,
        entriesRef = entriesRef,
        projectionsRef = projectionsRef,
        fetchedAt = fetchedAt,
    )

    private fun DshSessionSyncState.toEntity() = DshSessionSyncStateEntity(
        hostId = hostId,
        sessionId = sessionId,
        lastAppliedSeq = lastAppliedSeq,
        lastKnownServerSeq = lastKnownServerSeq,
        oldestCachedSeq = oldestCachedSeq,
        historyComplete = historyComplete,
        generation = generation,
        snapshotId = snapshotId,
        baselineSeq = baselineSeq,
        baselineEstablished = baselineEstablished,
        lastNotifiedSeq = lastNotifiedSeq,
        lastNotifiedKind = lastNotifiedKind,
        updatedAt = updatedAt,
    )

    private fun DshSessionSyncStateEntity.toModel() = DshSessionSyncState(
        hostId = hostId,
        sessionId = sessionId,
        lastAppliedSeq = lastAppliedSeq,
        lastKnownServerSeq = lastKnownServerSeq,
        oldestCachedSeq = oldestCachedSeq,
        historyComplete = historyComplete,
        generation = generation,
        snapshotId = snapshotId,
        baselineSeq = baselineSeq,
        baselineEstablished = baselineEstablished,
        lastNotifiedSeq = lastNotifiedSeq,
        lastNotifiedKind = lastNotifiedKind,
        updatedAt = updatedAt,
    )

    private companion object {
        const val CACHE_DIRECTORY = "dsh-session-cache"
        const val LATEST_PAGE = "latest"
    }
}

private fun boundPreviewEntries(entries: List<com.dsh.t.remote.model.DshHistoryEntry>): List<com.dsh.t.remote.model.DshHistoryEntry> {
    var bounded = entries.takeLast(HISTORY_PREVIEW_EVENT_LIMIT).map(::compactHistoryPreviewEntry)
    val byteBudget = HISTORY_PREVIEW_MAX_BYTES - HISTORY_PREVIEW_METADATA_RESERVE_BYTES
    while (bounded.isNotEmpty() && bounded.toHistoryEntriesJson().toByteArray(Charsets.UTF_8).size > byteBudget) {
        bounded = bounded.drop(1)
    }
    return bounded
}

private fun compactHistoryPreviewEntry(entry: com.dsh.t.remote.model.DshHistoryEntry): com.dsh.t.remote.model.DshHistoryEntry = entry.copy(
    eventJson = compactHistoryPreviewJson(
        entry.eventJson,
        HISTORY_PREVIEW_EVENT_JSON_MAX_BYTES,
    ),
    viewJson = entry.viewJson?.let { compactHistoryPreviewJson(it, HISTORY_PREVIEW_VIEW_MAX_BYTES) },
)

/** Keeps renderer-recognized context while making every preview event an independently bounded JSON value. */
private fun compactHistoryPreviewJson(raw: String, maxBytes: Int): String {
    val root = runCatching { JSONObject(raw) }.getOrNull()
        ?: return JSONObject()
            .put("type", "event")
            .put("data", JSONObject().put("text", raw.takeUtf8(maxBytes / 2)))
            .toString()
    var textLimit = HISTORY_PREVIEW_INITIAL_TEXT_CHARS
    repeat(HISTORY_PREVIEW_COMPACTION_ATTEMPTS) {
        val compact = compactHistoryPreviewValue(root, textLimit, depth = 0) as? JSONObject ?: JSONObject()
        val encoded = compact.toString()
        if (encoded.toByteArray(Charsets.UTF_8).size <= maxBytes) return encoded
        textLimit = (textLimit / 4).coerceAtLeast(HISTORY_PREVIEW_MIN_TEXT_CHARS)
    }
    return JSONObject().apply {
        if (root.has("seq")) put("seq", root.opt("seq"))
        put("type", root.optString("type", root.optString("eventType", root.optString("kind", "event"))))
        root.optJSONObject("data")?.let { data ->
            put("data", JSONObject().put("text", data.optString("text").takeUtf8(HISTORY_PREVIEW_MIN_TEXT_CHARS)))
        }
    }.toString()
}

private fun compactHistoryPreviewValue(value: Any?, textLimit: Int, depth: Int): Any? = when (value) {
    null, JSONObject.NULL -> JSONObject.NULL

    is String -> value.takeUtf8(textLimit)

    is Number, is Boolean -> value

    is JSONObject -> if (depth >= HISTORY_PREVIEW_MAX_JSON_DEPTH) {
        JSONObject()
    } else {
        JSONObject().apply {
            previewFieldNames(value).forEach { key ->
                put(key, compactHistoryPreviewValue(value.opt(key), textLimit, depth + 1))
            }
        }
    }

    is JSONArray -> JSONArray().apply {
        if (depth < HISTORY_PREVIEW_MAX_JSON_DEPTH) {
            for (index in 0 until minOf(value.length(), HISTORY_PREVIEW_MAX_ARRAY_ITEMS)) {
                put(compactHistoryPreviewValue(value.opt(index), textLimit, depth + 1))
            }
        }
    }

    else -> value.toString().takeUtf8(textLimit)
}

private fun previewFieldNames(value: JSONObject): List<String> {
    val fields = buildList {
        HISTORY_PREVIEW_FIELD_ORDER.filter(value::has).forEach(::add)
        val iterator = value.keys()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (key in HISTORY_PREVIEW_FIELD_SET && key !in this) add(key)
        }
    }
    return fields.take(HISTORY_PREVIEW_MAX_OBJECT_FIELDS)
}

private fun String.takeUtf8(maxBytes: Int): String {
    if (maxBytes <= 0 || isEmpty()) return ""
    if (toByteArray(Charsets.UTF_8).size <= maxBytes) return this
    var end = minOf(length, maxBytes)
    while (end > 0) {
        if (end < length && this[end - 1] in '\uD800'..'\uDBFF' && this[end] in '\uDC00'..'\uDFFF') {
            end--
            continue
        }
        val candidate = substring(0, end)
        if (candidate.toByteArray(Charsets.UTF_8).size <= maxBytes) return candidate
        end--
    }
    return ""
}

private fun encodeHistoryPreview(preview: DshHistoryPreview): ByteArray = JSONObject()
    .put("format", HISTORY_PREVIEW_FORMAT)
    .put("hostId", preview.hostId)
    .put("sessionId", preview.sessionId)
    .put("sourceVersion", preview.sourceVersion)
    .put("layoutVersion", preview.layoutVersion)
    .put("createdAt", preview.createdAt)
    .put("entries", JSONArray(preview.entriesJson))
    .apply { preview.projectionsJson?.let { put("projections", it) } }
    .toString()
    .toByteArray(Charsets.UTF_8)

private fun decodeHistoryPreview(hostId: String, sessionId: String, bytes: ByteArray): DshHistoryPreview? = runCatching {
    require(bytes.size <= HISTORY_PREVIEW_MAX_BYTES) { "history preview exceeds 64 KiB" }
    val root = JSONObject(bytes.toString(Charsets.UTF_8))
    require(root.optInt("format", -1) == HISTORY_PREVIEW_FORMAT) { "history preview format mismatch" }
    require(root.optString("hostId") == hostId && root.optString("sessionId") == sessionId) {
        "history preview owner mismatch"
    }
    val array = root.getJSONArray("entries")
    val entriesJson = array.toString()
    val entries = decodeHistoryEntriesJson(entriesJson)
    require(entries.size == array.length()) { "history preview entries are malformed" }
    require(entries.size <= HISTORY_PREVIEW_EVENT_LIMIT) { "history preview contains too many events" }
    require(entriesJson.toByteArray(Charsets.UTF_8).size <= HISTORY_PREVIEW_MAX_BYTES) { "history preview body exceeds limit" }
    require(
        entries.all { entry ->
            entry.eventJson.toByteArray(Charsets.UTF_8).size <= HISTORY_PREVIEW_EVENT_JSON_MAX_BYTES &&
                (entry.viewJson?.toByteArray(Charsets.UTF_8)?.size ?: 0) <= HISTORY_PREVIEW_VIEW_MAX_BYTES
        },
    ) { "history preview event exceeds bounded readable payload" }
    DshHistoryPreview(
        hostId = hostId,
        sessionId = sessionId,
        entriesJson = entriesJson,
        projectionsJson = root.optString("projections").takeIf { root.has("projections") && it.isNotBlank() },
        sourceVersion = root.optString("sourceVersion").also { require(it.isNotBlank()) { "history preview source is missing" } },
        layoutVersion = root.optInt("layoutVersion", 0),
        createdAt = root.optLong("createdAt", 0L),
    )
}.getOrNull()

private fun encodeHistoryRepairStaging(staging: DshHistoryRepairStaging): ByteArray = JSONObject()
    .put("format", HISTORY_REPAIR_STAGING_FORMAT)
    .put("hostId", staging.owner.hostId)
    .put("sessionId", staging.owner.sessionId)
    .put("expectedRevision", staging.expectedRevision)
    .put("attemptId", staging.attemptId)
    .put(
        "pages",
        JSONArray().apply {
            staging.pages.forEach { page ->
                put(
                    JSONObject()
                        .put("requestedBeforeSeq", page.requestedBeforeSeq ?: JSONObject.NULL)
                        .put("hasMore", page.hasMore)
                        .put("entriesRef", page.entriesRef)
                        .put("projectionsRef", page.projectionsRef ?: JSONObject.NULL)
                        .put("firstSequence", page.firstSequence)
                        .put("lastSequence", page.lastSequence)
                        .put("entryCount", page.entryCount),
                )
            }
        },
    )
    .toString()
    .toByteArray(Charsets.UTF_8)

private fun decodeHistoryRepairStaging(owner: DshHistoryOwner, bytes: ByteArray): DshHistoryRepairStaging {
    val root = JSONObject(bytes.toString(Charsets.UTF_8))
    require(root.optInt("format", -1) == HISTORY_REPAIR_STAGING_FORMAT) { "history repair staging format mismatch" }
    require(root.optString("hostId") == owner.hostId && root.optString("sessionId") == owner.sessionId) {
        "history repair staging owner mismatch"
    }
    val revision = root.optString("expectedRevision").takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("history repair staging revision is missing")
    val attemptId = root.optString("attemptId").takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("history repair staging attempt is missing")
    val pages = root.getJSONArray("pages")
    require(pages.length() <= HISTORY_REPAIR_MAX_PAGES) { "history repair staging has too many pages" }
    val stagedPages = buildList {
        for (index in 0 until pages.length()) {
            val page = pages.getJSONObject(index)
            val requestedBefore = page.opt("requestedBeforeSeq")
                .takeUnless { it == JSONObject.NULL }
                ?.let { value -> (value as? Number)?.toLong() ?: throw IllegalArgumentException("invalid repair cursor") }
            val projectionsRef = page.opt("projectionsRef")
                .takeUnless { it == JSONObject.NULL }
                ?.toString()
                ?.takeIf { it.isNotBlank() }
            add(
                DshHistoryRepairStagedPage(
                    requestedBeforeSeq = requestedBefore,
                    hasMore = page.getBoolean("hasMore"),
                    entriesRef = page.getString("entriesRef"),
                    projectionsRef = projectionsRef,
                    firstSequence = page.getLong("firstSequence"),
                    lastSequence = page.getLong("lastSequence"),
                    entryCount = page.getInt("entryCount"),
                ),
            )
        }
    }
    return DshHistoryRepairStaging(owner, revision, attemptId, stagedPages)
}

private const val HISTORY_PREVIEW_FORMAT = 1
private const val HISTORY_PREVIEW_KIND = "history-preview"
private const val HISTORY_REPAIR_STAGING_FORMAT = 1
private const val HISTORY_REPAIR_STAGING_KIND = "history-repair-stage"
private const val HISTORY_REPAIR_STAGING_MANIFEST_MAX_BYTES = 4 * 1024 * 1024
private const val HISTORY_PAGE_LOCK_STRIPES = 32
private const val HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES = 16 * 1024 * 1024L
private const val HISTORY_ENCRYPTION_OVERHEAD_BYTES = 64L
private const val HISTORY_REPAIR_MAX_PLAINTEXT_BYTES =
    HISTORY_PREPARATION_MAX_ENCRYPTED_PAGE_BYTES - HISTORY_ENCRYPTION_OVERHEAD_BYTES
private const val HISTORY_PREVIEW_MAX_ENCRYPTED_BYTES = HISTORY_PREVIEW_MAX_BYTES.toLong() + 1_024L
private const val HISTORY_PREVIEW_SOURCE_OLDER_PAGE_LIMIT = 1
private const val HISTORY_PREVIEW_METADATA_RESERVE_BYTES = 1_024
private const val HISTORY_PREVIEW_VIEW_MAX_BYTES = 768

// Leave wrapper JSON overhead below the 8 KiB readable event budget.
private const val HISTORY_PREVIEW_EVENT_JSON_MAX_BYTES =
    HISTORY_PREVIEW_EVENT_MAX_BYTES - HISTORY_PREVIEW_VIEW_MAX_BYTES - 64
private const val HISTORY_PREVIEW_INITIAL_TEXT_CHARS = 2_048
private const val HISTORY_PREVIEW_MIN_TEXT_CHARS = 32
private const val HISTORY_PREVIEW_COMPACTION_ATTEMPTS = 4
private const val HISTORY_PREVIEW_MAX_JSON_DEPTH = 6
private const val HISTORY_PREVIEW_MAX_ARRAY_ITEMS = 16
private const val HISTORY_PREVIEW_MAX_OBJECT_FIELDS = 32
private val CANONICAL_SEGMENT_PAGE_KEY = Regex("segment:(\\d+):(\\d+)")
private val HISTORY_PREVIEW_FIELD_ORDER = listOf(
    "type", "eventType", "kind", "seq", "sequence", "eventSeq", "time", "id", "messageId", "message_id",
    "assistantMessageId", "data", "body", "message", "content", "text", "delta", "chunk", "summary", "reason",
    "error", "status", "state", "toolName", "tool", "name", "arguments", "detailRef", "detailsRef", "cachedTextBody",
    "sourceEventSeqs", "surfaceOp", "turn", "outcome", "decision", "failureKind", "failure", "errorKind", "source",
    "callId", "call_id", "agentId", "agent_id", "agentName", "agent_name", "sessionId", "childSessionId", "compactionId",
    "shadowedSeqs", "shadowedTokenCount", "role", "parts",
)
private val HISTORY_PREVIEW_FIELD_SET = HISTORY_PREVIEW_FIELD_ORDER.toSet()

private fun mergeHistoryEntriesJson(existingJson: String, incomingJson: String): String {
    data class StoredHistoryEntry(
        val sequence: Long?,
        val insertionOrder: Int,
        val wrapper: JSONObject,
    )

    val entries = linkedMapOf<String, StoredHistoryEntry>()
    var insertionOrder = 0

    fun append(json: String) {
        val array = JSONArray(json)
        for (index in 0 until array.length()) {
            val wrapper = array.getJSONObject(index)
            val eventJson = wrapper.get("event").toString()
            val sequence = runCatching {
                JSONObject(eventJson).optLong("seq", Long.MIN_VALUE)
                    .takeUnless { it == Long.MIN_VALUE }
            }.getOrNull()
            val identity = sequence?.let { "seq:$it" }
                ?: "raw:$eventJson\u0000${wrapper.opt("view")?.toString().orEmpty()}"
            val existing = entries[identity]
            if (existing == null) {
                entries[identity] = StoredHistoryEntry(sequence, insertionOrder++, wrapper)
            } else if (sequence != null && existing.wrapper.toString() != wrapper.toString()) {
                throw IllegalStateException("history sequence $sequence has conflicting cached content")
            }
        }
    }

    append(existingJson)
    append(incomingJson)

    return JSONArray().apply {
        entries.values
            .sortedWith(compareBy<StoredHistoryEntry>({ it.sequence ?: Long.MAX_VALUE }, { it.insertionOrder }))
            .forEach { put(it.wrapper) }
    }.toString()
}
