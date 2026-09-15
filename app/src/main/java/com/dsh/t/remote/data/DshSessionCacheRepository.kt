package com.dsh.t.remote.data


import android.content.Context
import androidx.room.withTransaction
import com.dsh.t.remote.filetransfer.AttachmentHandling
import com.dsh.t.remote.model.DshHistoryEntry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.di.CoroutineDispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

internal const val RECOVERY_HISTORY_PAGE_PREFIX = "recovery:"
private val RECOVERY_PAGE_KEY = Regex("recovery:(latest|-?\\d+):next:(-?\\d+)")

/** Bounded outcomes expose only recovery-path timing, never durable epoch values. */
internal enum class HistoryEpochRecoveryGateOutcome(val diagnosticReasonCode: String) {
    CACHED_VERIFIED("cached_verified"),
    FRESH_VERIFIED("fresh_verified"),
    RECOVERED("recovered"),
    RECOVERY_UNVERIFIED("recovery_unverified"),
}

/** Safe first-frame timing handoff; fields deliberately exclude cache bodies, paths, and epochs. */
internal enum class HistoryPreviewReadPhase(val diagnosticPhase: String) {
    EPOCH_GATE("preview_epoch_gate"),
    OWNER_LOCK("preview_owner_lock"),
    OWNER_LOCK_HOLDER("preview_owner_lock_holder"),
    AUTHORITY("preview_authority"),
}

internal data class HistoryPreviewReadMetric(
    val phase: HistoryPreviewReadPhase,
    val durationMs: Long,
    val reasonCode: String? = null,
)

/** Bounded, anonymous classification of work holding a history-owner stripe. */
internal enum class HistoryPageLockOperation(val diagnosticReasonCode: String) {
    HISTORY_READ("history_read"),
    REMOTE_WRITE("remote_write"),
    LOCAL_PREPARATION("local_prepare"),
}

internal enum class HistoryPageLockOwnerRelation(val diagnosticReasonCode: String) {
    SAME_OWNER("same_owner"),
    OTHER_OWNER("other_owner"),
}

/**
 * Observes only the holder categories that overlap a traced first-frame preview wait. The
 * in-memory owner tuple never leaves this class; exported metrics contain only bounded enums,
 * an owner stripe timing contribution, and a same/other-owner relation.
 */
internal class HistoryPageLockDiagnostics(
    private val stripeCount: Int,
    private val minimumPreviewWaitMillis: Long = HISTORY_PREVIEW_OWNER_LOCK_TRACE_THRESHOLD_MILLIS,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    internal data class Owner(
        val hostId: String,
        val sessionId: String,
    )

    internal data class LockDomain(
        val hostId: String,
        val stripe: Int,
    )

    internal data class Holder(
        val owner: Owner,
        val operation: HistoryPageLockOperation,
        val acquiredAtNanos: Long,
    )

    internal data class ContributionKey(
        val operation: HistoryPageLockOperation,
        val relation: HistoryPageLockOwnerRelation,
    )

    internal class LockToken internal constructor(
        internal val domain: LockDomain,
        internal val holder: Holder,
    )

    internal class PreviewWaiter internal constructor(
        internal val domain: LockDomain,
        internal val owner: Owner,
        internal val startedAtNanos: Long,
        internal val contributions: LinkedHashMap<ContributionKey, Long> = linkedMapOf(),
    )

    private val monitor = Any()
    private val holders = mutableMapOf<LockDomain, Holder>()
    private val previewWaiters = mutableMapOf<LockDomain, MutableList<PreviewWaiter>>()

    init {
        require(stripeCount > 0) { "history lock stripe count must be positive" }
        require(minimumPreviewWaitMillis >= 0L) { "preview wait threshold must not be negative" }
    }

    /** Starts a bounded trace only for the user-visible first-frame preview path. */
    internal fun beginPreviewWait(stripe: Int, hostId: String, sessionId: String): PreviewWaiter? = synchronized(monitor) {
        requireStripe(stripe)
        val domain = LockDomain(hostId, stripe)
        val waiters = previewWaiters.getOrPut(domain) { mutableListOf() }
        if (waiters.size >= HISTORY_PREVIEW_OWNER_LOCK_TRACE_MAX_WAITERS) return@synchronized null
        PreviewWaiter(domain, Owner(hostId, sessionId), nowNanos()).also(waiters::add)
    }

    /** Marks an already-acquired stripe; it has no logging side effect on its own. */
    internal fun acquired(
        stripe: Int,
        hostId: String,
        sessionId: String,
        operation: HistoryPageLockOperation,
    ): LockToken = synchronized(monitor) {
        requireStripe(stripe)
        val domain = LockDomain(hostId, stripe)
        LockToken(domain, Holder(Owner(hostId, sessionId), operation, nowNanos())).also { token ->
            holders[domain] = token.holder
        }
    }

    /** Records a holder's blocking contribution only while a traced preview is waiting. */
    internal fun released(token: LockToken) {
        synchronized(monitor) {
            val holder = token.holder
            if (holders[token.domain] !== holder) return
            val releasedAtNanos = nowNanos()
            previewWaiters[token.domain].orEmpty().forEach { waiter ->
                val overlapStartedAt = maxOf(waiter.startedAtNanos, holder.acquiredAtNanos)
                val blockedNanos = (releasedAtNanos - overlapStartedAt).coerceAtLeast(0L)
                if (blockedNanos <= 0L) return@forEach
                val relation = if (waiter.owner == holder.owner) {
                    HistoryPageLockOwnerRelation.SAME_OWNER
                } else {
                    HistoryPageLockOwnerRelation.OTHER_OWNER
                }
                val key = ContributionKey(holder.operation, relation)
                waiter.contributions[key] = (waiter.contributions[key] ?: 0L) + blockedNanos
            }
            holders.remove(token.domain)
        }
    }

    /** Completes one preview trace after it acquired the stripe; metrics remain bounded to six. */
    internal fun finishPreviewWait(waiter: PreviewWaiter): List<HistoryPreviewReadMetric> = synchronized(monitor) {
        val waiters = previewWaiters[waiter.domain] ?: return@synchronized emptyList()
        waiters.remove(waiter)
        if (waiters.isEmpty()) previewWaiters.remove(waiter.domain, waiters)
        val waitedNanos = (nowNanos() - waiter.startedAtNanos).coerceAtLeast(0L)
        if (nanosToMillis(waitedNanos) < minimumPreviewWaitMillis) return@synchronized emptyList()
        waiter.contributions
            .asSequence()
            .map { (key, blockedNanos) ->
                HistoryPreviewReadMetric(
                    phase = HistoryPreviewReadPhase.OWNER_LOCK_HOLDER,
                    durationMs = nanosToMillis(blockedNanos),
                    reasonCode = "holder_${key.operation.diagnosticReasonCode}_${key.relation.diagnosticReasonCode}",
                )
            }
            .filter { it.durationMs > 0L }
            .sortedByDescending(HistoryPreviewReadMetric::durationMs)
            .toList()
            .ifEmpty {
                listOf(
                    HistoryPreviewReadMetric(
                        phase = HistoryPreviewReadPhase.OWNER_LOCK_HOLDER,
                        durationMs = nanosToMillis(waitedNanos),
                        reasonCode = "holder_unattributed",
                    ),
                )
            }
    }

    /** Cancellation while awaiting the mutex must not retain an owner tuple in diagnostic state. */
    internal fun cancelPreviewWait(waiter: PreviewWaiter) {
        synchronized(monitor) {
            previewWaiters[waiter.domain]?.let { waiters ->
                waiters.remove(waiter)
                if (waiters.isEmpty()) previewWaiters.remove(waiter.domain, waiters)
            }
        }
    }

    private fun requireStripe(stripe: Int) {
        require(stripe in 0 until stripeCount) { "history lock stripe is out of range" }
    }

    private fun nanosToMillis(value: Long): Long = (value / NANOS_PER_MILLISECOND).coerceAtLeast(0L)
}

private const val NANOS_PER_MILLISECOND = 1_000_000L
private const val HISTORY_PREVIEW_OWNER_LOCK_TRACE_THRESHOLD_MILLIS = 100L
private const val HISTORY_PREVIEW_OWNER_LOCK_TRACE_MAX_WAITERS = 2

internal data class HistoryToolReferenceCounts(val tools: Int, val references: Int, val incomplete: Boolean)

/** Counts only structure in already-loaded events; never exports content or loads another page. */
internal fun historyToolReferenceCounts(entries: List<DshHistoryEntry>): HistoryToolReferenceCounts {
    var tools = 0
    var references = 0
    var remainingNodes = 4096
    var incomplete = false
    fun visit(value: Any?, inTool: Boolean, depth: Int) {
        if (value !is JSONObject && value !is JSONArray) return
        if (depth > 16 || remainingNodes-- <= 0) {
            incomplete = true
            return
        }
        when (value) {
            is JSONObject -> {
                val type = value.optString("type").replace('/', '-').replace('.', '-')
                val isTool = type.startsWith("tool-")
                if (isTool) tools++
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if ((inTool || isTool) && key == "detailRef" && child is JSONObject) references++
                    visit(child, inTool || isTool, depth + 1)
                }
            }

            is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index), inTool, depth + 1)
        }
    }
    entries.take(256).forEach { entry ->
        if (entry.eventJson.length > 64 * 1024) {
            incomplete = true
        } else {
            val event = runCatching { JSONObject(entry.eventJson) }.getOrNull()
            if (event == null) incomplete = true else visit(event, false, 0)
        }
    }
    return HistoryToolReferenceCounts(tools, references, incomplete || entries.size > 256)
}

/**
 * Records the recovery generation that was checked while the complete history lock set was held.
 * A verified host can then bypass another host's recovery work, while any local epoch mutation
 * atomically invalidates that verification before it changes durable authority.
 */
internal class HistoryEpochRecoveryGate {
    private val recoveryMutex = Mutex()
    private val generations = ConcurrentHashMap<String, AtomicLong>()
    private val recoveredGenerations = ConcurrentHashMap<String, Long>()

    suspend fun ensure(hostId: String, recover: suspend () -> Boolean): HistoryEpochRecoveryGateOutcome = ensureInternal(hostId, { true }, recover, permitFreshVerification = false)

    suspend fun ensure(
        hostId: String,
        isStillRecovered: suspend () -> Boolean,
        recover: suspend () -> Boolean,
    ): HistoryEpochRecoveryGateOutcome = ensureInternal(hostId, isStillRecovered, recover, permitFreshVerification = true)

    private suspend fun ensureInternal(
        hostId: String,
        isStillRecovered: suspend () -> Boolean,
        recover: suspend () -> Boolean,
        permitFreshVerification: Boolean,
    ): HistoryEpochRecoveryGateOutcome {
        val observedGeneration = generation(hostId)
        if (isRecoveredAndCurrent(hostId, observedGeneration, isStillRecovered)) {
            return HistoryEpochRecoveryGateOutcome.CACHED_VERIFIED
        }
        if (
            permitFreshVerification &&
            registerFreshVerifiedGeneration(hostId, observedGeneration, isStillRecovered)
        ) {
            return HistoryEpochRecoveryGateOutcome.FRESH_VERIFIED
        }
        return recoveryMutex.withLock {
            val lockedGeneration = generation(hostId)
            if (isRecoveredAndCurrent(hostId, lockedGeneration, isStillRecovered)) {
                return@withLock HistoryEpochRecoveryGateOutcome.CACHED_VERIFIED
            }
            if (recover() && generation(hostId) == lockedGeneration) {
                recoveredGenerations[hostId] = lockedGeneration
                HistoryEpochRecoveryGateOutcome.RECOVERED
            } else {
                HistoryEpochRecoveryGateOutcome.RECOVERY_UNVERIFIED
            }
        }
    }

    /**
     * A new process has no in-memory recovery entry yet. The explicit verifier is a complete
     * durable-authority probe, so a healthy host need not wait behind another host's repair.
     * The generation checks bracket publication: an invalidation during verification cannot
     * install an old healthy observation after the mutation began.
     */
    private suspend fun registerFreshVerifiedGeneration(
        hostId: String,
        observedGeneration: Long,
        isStillRecovered: suspend () -> Boolean,
    ): Boolean {
        if (recoveredGenerations.containsKey(hostId) || !isStillRecovered()) return false
        if (generation(hostId) != observedGeneration) return false
        recoveredGenerations[hostId] = observedGeneration
        if (generation(hostId) == observedGeneration) return true
        recoveredGenerations.remove(hostId, observedGeneration)
        return false
    }

    /** Safe while history page locks are held: it never waits for [recoveryMutex]. */
    fun invalidate(hostId: String) {
        generations.computeIfAbsent(hostId) { AtomicLong() }.incrementAndGet()
        recoveredGenerations.remove(hostId)
    }

    private suspend fun isRecoveredAndCurrent(
        hostId: String,
        generation: Long,
        isStillRecovered: suspend () -> Boolean,
    ): Boolean {
        if (recoveredGenerations[hostId] != generation) return false
        return try {
            if (isStillRecovered()) {
                true
            } else {
                recoveredGenerations.remove(hostId, generation)
                false
            }
        } catch (error: Throwable) {
            // A failed durable-authority probe must not preserve the previous in-memory grant.
            // The next call will recover again rather than trusting an unverifiable generation.
            recoveredGenerations.remove(hostId, generation)
            throw error
        }
    }

    private fun generation(hostId: String): Long = generations.computeIfAbsent(hostId) { AtomicLong() }.get()
}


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
    private val ioDispatcher: CoroutineDispatcher,
) : DshHistoryRepairStore {
    // Each host owns a permanent stripe domain. Equal session ids on different hosts never
    // contend, while an epoch transition can still exclusively freeze every owner for its host.
    private val historyPageLockDomains = HistoryPageLockDomains(HISTORY_PAGE_LOCK_STRIPES)
    private val historyPageLockDiagnostics = HistoryPageLockDiagnostics(HISTORY_PAGE_LOCK_STRIPES)

    /** Serializes only unverified crash-journal recovery before any owner stripe is exposed. */
    private val historyEpochRecoveryGate = HistoryEpochRecoveryGate()
    private val historyEpochMetadataDecoderOwner = Any()

    /** Set only while a migrated Room marker exists but its encrypted manifest cannot be read. */
    private val historyEpochFailClosedEpochs = ConcurrentHashMap<String, String>()

    // Named previews use the same encrypted namespace but an independent store monitor. Their
    // names cannot collide with immutable UUID history references.
    private val previewBlobStore = blobStore.independentHandle()

    /**
     * Encrypted authority for a host's history namespace. Room is a reconstructible mirror:
     * [pending] retains the complete old index until the active pointer is durably replaced.
     */
    private data class HistoryEpochMetadata(
        val activeEpoch: String = LEGACY_HISTORY_EPOCH,
        val fallback: HistoryEpochFallback? = null,
        val pending: HistoryEpochPending? = null,
    )

    /** The only epoch/fallback pair an interrupted or damaged metadata read may expose. */
    private data class HistoryEpochReadAuthority(
        val activeEpoch: String,
        val fallback: HistoryEpochFallback?,
    )

    /** A real, read-only prior body index. It is never used to resume a new epoch cursor. */
    private data class HistoryEpochFallback(
        val epoch: String,
        /** Old real-body index only; sync state must never survive as a fallback cursor. */
        val pages: List<HistoryEpochPageSet>,
    )

    private data class HistoryEpochIndex(
        val pages: List<HistoryEpochPageSet> = emptyList(),
        val syncStates: List<DshSessionSyncStateEntity> = emptyList(),
    )

    private data class HistoryEpochPageSet(
        val sessionId: String,
        val pages: List<DshHistoryPageEntity>,
        val historyEpoch: String? = null,
    )

    private enum class HistoryEpochPendingPhase {
        READY,
        APPLYING,
    }

    private data class HistoryEpochPending(
        val epoch: String,
        val token: String,
        /** Complete active index captured before any Room epoch replacement starts. */
        val previous: HistoryEpochIndex? = null,
        val sessions: List<HistoryEpochStagedSession> = emptyList(),
        val ready: Boolean = false,
        val phase: HistoryEpochPendingPhase = HistoryEpochPendingPhase.READY,
    )

    private data class HistoryEpochStagedSession(
        val sessionId: String,
        val pages: List<DshHistoryPageEntity>,
        val syncState: DshSessionSyncStateEntity,
        /** Digest of every source field that can affect the published body, projection, or cursor. */
        val sourceIdentity: String? = null,
    )

    private sealed interface HistoryEpochMetadataRead {
        data class Value(val metadata: HistoryEpochMetadata) : HistoryEpochMetadataRead
        data object Missing : HistoryEpochMetadataRead
        data object Invalid : HistoryEpochMetadataRead
    }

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
        dispatchers: CoroutineDispatchers,
    ) : this(
        database = database,
        blobStore = DshEncryptedBlobStore(
            rootDirectory = File(context.noBackupFilesDir, CACHE_DIRECTORY),
            codec = AndroidDshSensitiveBlobCodec(context),
        ),
        constructorMarker = true,
        ioDispatcher = dispatchers.io,
    )

    /** JVM/test seam with an injected encrypted store. */
    constructor(
        database: ConnectBotDatabase,
        blobStore: DshEncryptedBlobStore,
    ) : this(database, blobStore, true, Dispatchers.IO)

    /** JVM/test seam with an injected encrypted store and persistence dispatcher. */
    constructor(
        database: ConnectBotDatabase,
        blobStore: DshEncryptedBlobStore,
        ioDispatcher: CoroutineDispatcher,
    ) : this(database, blobStore, true, ioDispatcher)

    private suspend fun <T> withHistoryPageLock(
        hostId: String,
        sessionId: String,
        onPreviewReadStage: ((HistoryPreviewReadMetric) -> Unit)? = null,
        block: suspend () -> T,
    ): T {
        val recoveryStartedAt = onPreviewReadStage?.let { System.nanoTime() }
        val recoveryOutcome = ensureHistoryEpochJournalRecovered(hostId)
        recoveryStartedAt?.let { startedAt ->
            recordPreviewReadStage(
                onPreviewReadStage,
                HistoryPreviewReadPhase.EPOCH_GATE,
                startedAt,
                recoveryOutcome.diagnosticReasonCode,
            )
        }
        val ownerLockStartedAt = onPreviewReadStage?.let { System.nanoTime() }
        val stripe = historyPageLockDomains.ownerStripe(sessionId)
        val waiter = onPreviewReadStage?.let {
            historyPageLockDiagnostics.beginPreviewWait(stripe, hostId, sessionId)
        }
        return try {
            historyPageLockDomains.withOwnerLock(hostId, sessionId) {
                ownerLockStartedAt?.let { startedAt ->
                    recordPreviewReadStage(onPreviewReadStage, HistoryPreviewReadPhase.OWNER_LOCK, startedAt)
                }
                waiter?.let { pending ->
                    historyPageLockDiagnostics.finishPreviewWait(pending).forEach { metric ->
                        onPreviewReadStage?.invoke(metric)
                    }
                }
                val token = historyPageLockDiagnostics.acquired(stripe, hostId, sessionId, HistoryPageLockOperation.HISTORY_READ)
                try {
                    block()
                } finally {
                    historyPageLockDiagnostics.released(token)
                }
            }
        } finally {
            waiter?.let(historyPageLockDiagnostics::cancelPreviewWait)
        }
    }

    private fun recordPreviewReadStage(
        onPreviewReadStage: ((HistoryPreviewReadMetric) -> Unit)?,
        phase: HistoryPreviewReadPhase,
        startedAt: Long,
        reasonCode: String? = null,
    ) {
        onPreviewReadStage?.invoke(
            HistoryPreviewReadMetric(
                phase = phase,
                durationMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L),
                reasonCode = reasonCode,
            ),
        )
    }

    /**
     * Admits a remote-derived write only while its request epoch is still active. A null lease is
     * accepted only for the legacy namespace so migrated callers cannot silently bypass fencing.
     */
    private suspend fun <T> withHistoryPageWriteLock(
        hostId: String,
        sessionId: String,
        expectedHistoryEpoch: String?,
        rejected: T,
        block: suspend () -> T,
    ): T {
        ensureHistoryEpochJournalRecovered(hostId)
        val stripe = historyPageLockDomains.ownerStripe(sessionId)
        return historyPageLockDomains.withOwnerLock(hostId, sessionId) {
            val token = historyPageLockDiagnostics.acquired(stripe, hostId, sessionId, HistoryPageLockOperation.REMOTE_WRITE)
            try {
                if (!historyEpochWriteAllowedLocked(hostId, expectedHistoryEpoch)) rejected else block()
            } finally {
                historyPageLockDiagnostics.released(token)
            }
        }
    }

    /** Local-only canonicalization has no remote response to stale, but still cannot cross READY. */
    private suspend fun <T> withLocalHistoryPageWriteLock(
        hostId: String,
        sessionId: String,
        rejected: T,
        block: suspend () -> T,
    ): T {
        ensureHistoryEpochJournalRecovered(hostId)
        val stripe = historyPageLockDomains.ownerStripe(sessionId)
        return historyPageLockDomains.withOwnerLock(hostId, sessionId) {
            val token = historyPageLockDiagnostics.acquired(stripe, hostId, sessionId, HistoryPageLockOperation.LOCAL_PREPARATION)
            try {
                if (currentWritableHistoryEpochLocked(hostId) == null) rejected else block()
            } finally {
                historyPageLockDiagnostics.released(token)
            }
        }
    }

    private suspend fun historyEpochWriteAllowedLocked(hostId: String, expectedHistoryEpoch: String?): Boolean {
        val active = currentWritableHistoryEpochLocked(hostId) ?: return false
        return expectedHistoryEpoch?.let { it == active } ?: (active == LEGACY_HISTORY_EPOCH)
    }

    private suspend fun currentWritableHistoryEpochLocked(hostId: String): String? {
        if (historyEpochFailClosedEpochs.containsKey(hostId)) return null
        val marker = database.dshSessionSyncStateDao().get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID)
        val markerEpoch = marker?.takeIf(::isHistoryEpochMarker)?.snapshotId
        return when (val read = readHistoryEpochMetadataStatus(hostId)) {
            is HistoryEpochMetadataRead.Value -> {
                val metadata = read.metadata
                val markerMatches = if (metadata.activeEpoch == LEGACY_HISTORY_EPOCH) {
                    marker == null
                } else {
                    markerEpoch == metadata.activeEpoch
                }
                if (metadata.pending == null && markerMatches) {
                    metadata.activeEpoch
                } else {
                    val readOnlyEpoch = markerEpoch ?: metadata.activeEpoch.takeUnless { it == LEGACY_HISTORY_EPOCH }
                    if (readOnlyEpoch != null) historyEpochFailClosedEpochs[hostId] = readOnlyEpoch
                    null
                }
            }

            HistoryEpochMetadataRead.Missing -> when {
                marker == null -> LEGACY_HISTORY_EPOCH

                markerEpoch != null -> {
                    adoptUnreadableHistoryEpochMarkerLocked(hostId, requireNotNull(marker))
                    null
                }

                else -> null
            }

            HistoryEpochMetadataRead.Invalid -> {
                if (markerEpoch != null) {
                    adoptUnreadableHistoryEpochMarkerLocked(hostId, requireNotNull(marker))
                }
                null
            }
        }
    }

    private suspend fun <T> withAllHistoryPageLocks(hostId: String, block: suspend () -> T): T = historyPageLockDomains.withHostExclusive(hostId, block)

    private suspend fun <T> withHistoryPageLocksForHosts(hostIds: Collection<String>, block: suspend () -> T): T = historyPageLockDomains.withHostsExclusive(hostIds, block)

    fun toolDetailsCache(): com.dsh.t.remote.dsh.DshToolDetailsCache = com.dsh.t.remote.dsh.DshToolDetailsCache(blobStore)

    private val sharedTextBodyStore: DshTextBodyStore by lazy { DshTextBodyStore(blobStore) }

    fun textBodyStore(): DshTextBodyStore = sharedTextBodyStore

    /** Returns the active history namespace after repairing an interrupted pointer replacement. */
    suspend fun activeHistoryEpoch(hostId: String): String {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        ensureHistoryEpochJournalRecovered(hostId)
        return withAllHistoryPageLocks(hostId) {
            historyEpochReadAuthorityLocked(hostId).activeEpoch
        }
    }

    /**
     * Records a replacement before any new Room row becomes visible. The journal includes the
     * complete current Room index, so a process death after the mirror transaction but before the
     * encrypted active pointer can be restored to this exact old, read-only baseline.
     */
    suspend fun beginHistoryEpochReplacement(hostId: String, historyEpoch: String): DshHistoryEpochPreparation? = withAllHistoryPageLocks(hostId) {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(historyEpoch.isNotBlank()) { "historyEpoch must not be blank" }
        recoverHistoryEpochJournalLocked(hostId)
        val current = readWritableHistoryEpochMetadata(hostId)
        if (current.activeEpoch == historyEpoch) return@withAllHistoryPageLocks null
        val pending = current.pending
        val replacementPending = if (pending != null && pending.epoch != historyEpoch) {
            require(historyEpochMirrorMatchesActiveEpoch(hostId, current.activeEpoch)) {
                "history epoch mirror is not at the active namespace"
            }
            HistoryEpochPending(
                epoch = historyEpoch,
                token = UUID.randomUUID().toString(),
                previous = captureHistoryEpochIndexLocked(hostId),
            )
        } else {
            null
        }
        val retained = when {
            replacementPending != null -> replacementPending

            pending == null -> HistoryEpochPending(
                epoch = historyEpoch,
                token = UUID.randomUUID().toString(),
                previous = captureHistoryEpochIndexLocked(hostId),
            )

            pending.previous == null -> pending.copy(previous = captureHistoryEpochIndexLocked(hostId))

            else -> pending
        }
        if (retained !== pending) {
            writeHistoryEpochMetadata(hostId, current.copy(pending = retained))
            if (replacementPending != null) discardHistoryEpochPreparationLocked(hostId, pending)
        }
        DshHistoryEpochPreparation(hostId, retained.epoch, retained.token)
    }

    /**
     * Writes encrypted pages and epoch-specific previews while the current cache remains fully
     * readable. Only the encrypted preparation record refers to these new page references.
     */
    suspend fun stageHistoryEpochBaseline(
        preparation: DshHistoryEpochPreparation,
        baselines: List<DshHistoryEpochBaseline>,
    ): Boolean = withAllHistoryPageLocks(preparation.hostId) {
        recoverHistoryEpochJournalLocked(preparation.hostId)
        val metadata = readWritableHistoryEpochMetadata(preparation.hostId)
        if (metadata.activeEpoch == preparation.historyEpoch) return@withAllHistoryPageLocks true
        var pending = metadata.pending
            ?.takeIf { it.epoch == preparation.historyEpoch && it.token == preparation.token }
            ?: return@withAllHistoryPageLocks false
        if (pending.ready) {
            if (historyEpochBaselinesMatch(pending, baselines)) return@withAllHistoryPageLocks true
            val previousStage = pending
            pending = pending.copy(
                sessions = emptyList(),
                ready = false,
                phase = HistoryEpochPendingPhase.READY,
            )
            writeHistoryEpochMetadata(preparation.hostId, metadata.copy(pending = pending))
            discardHistoryEpochPreparationLocked(preparation.hostId, previousStage)
        }

        val stagedReferences = mutableListOf<String>()
        val staged = try {
            baselines.map { baseline ->
                val write = baseline.cacheWrite
                val state = baseline.syncState
                require(write.hostId == preparation.hostId && state.hostId == preparation.hostId) {
                    "history epoch baseline host mismatch"
                }
                require(write.sessionId == state.sessionId) { "history epoch baseline session mismatch" }
                val pages = buildPagedHistoryPages(write)
                val rows = stageHistoryPageEntities(pages, stagedReferences)
                require(writeHistoryEpochPreviewLocked(preparation.hostId, write.sessionId, preparation.historyEpoch, rows)) {
                    "history epoch preview preparation failed"
                }
                HistoryEpochStagedSession(
                    sessionId = write.sessionId,
                    pages = rows,
                    syncState = state.toEntity(),
                    sourceIdentity = historyEpochBaselineIdentity(baseline),
                )
            }
        } catch (error: Throwable) {
            stagedReferences.forEach { reference -> runCatching { blobStore.delete(preparation.hostId, reference) } }
            throw error
        }
        try {
            writeHistoryEpochMetadata(preparation.hostId, metadata.copy(pending = pending.copy(sessions = staged, ready = true)))
            true
        } catch (error: Throwable) {
            stagedReferences.forEach { reference -> runCatching { blobStore.delete(preparation.hostId, reference) } }
            throw error
        }
    }

    /**
     * Replaces the Room mirror only while an encrypted journal retains the complete old index.
     * The active pointer is written last. If that write fails after Room commits, the old pointer
     * remains authoritative and [recoverHistoryEpochJournalLocked] restores the exact old pages
     * and cursors before any later history, preview, or sync-state read is served.
     */
    suspend fun commitHistoryEpochBaseline(preparation: DshHistoryEpochPreparation): Boolean = withAllHistoryPageLocks(preparation.hostId) {
        recoverHistoryEpochJournalLocked(preparation.hostId)
        val metadata = readWritableHistoryEpochMetadata(preparation.hostId)
        if (metadata.activeEpoch == preparation.historyEpoch) return@withAllHistoryPageLocks true
        val pending = metadata.pending
            ?.takeIf { it.epoch == preparation.historyEpoch && it.token == preparation.token }
            ?: return@withAllHistoryPageLocks false
        if (!pending.ready || pending.phase != HistoryEpochPendingPhase.READY) return@withAllHistoryPageLocks false
        val previous = pending.previous ?: return@withAllHistoryPageLocks false
        val applying = pending.copy(phase = HistoryEpochPendingPhase.APPLYING)

        // This durable intent is the recovery boundary. Its write happens before the Room mirror
        // can contain any new-epoch page or cursor, so a pointer failure never destroys old data.
        writeHistoryEpochMetadata(preparation.hostId, metadata.copy(pending = applying))
        var mirrorCommitted = false
        try {
            publishHistoryEpochMirrorLocked(preparation.hostId, applying)
            mirrorCommitted = true
            // writeNamed uses an fsynced temporary file plus atomic move. It is the single
            // visibility switch for history previews, Room mirror cursors, and epoch-keyed details.
            writeHistoryEpochMetadata(
                preparation.hostId,
                HistoryEpochMetadata(
                    activeEpoch = preparation.historyEpoch,
                    fallback = HistoryEpochFallback(
                        epoch = metadata.activeEpoch,
                        // A second epoch change must retain still-cold bodies from earlier
                        // fallbacks. Newer active rows win, and only migrated targets leave it.
                        pages = (
                            previous.pages.map { it.copy(historyEpoch = metadata.activeEpoch) } +
                                metadata.fallback?.pages.orEmpty().map {
                                    it.copy(historyEpoch = it.historyEpoch ?: metadata.fallback?.epoch)
                                }
                            ).distinctBy { it.sessionId }.filterNot { pageSet ->
                            pageSet.sessionId in applying.sessions.map { it.sessionId }
                        },
                    ),
                ),
            )
            true
        } catch (error: Throwable) {
            val restored = if (mirrorCommitted) {
                // Return callers to a coherent old epoch now; if this transaction itself is
                // interrupted, the APPLYING journal forces the same restoration on next open.
                runCatching { restoreHistoryEpochMirrorLocked(preparation.hostId, previous, metadata.activeEpoch) }.isSuccess
            } else {
                true
            }
            // Never clear APPLYING unless the old Room index is known to be restored. Otherwise
            // the durable journal itself remains the fail-closed recovery instruction on reopen.
            if (restored) {
                runCatching {
                    writeHistoryEpochMetadata(
                        preparation.hostId,
                        metadata.copy(pending = applying.copy(phase = HistoryEpochPendingPhase.READY)),
                    )
                }
            }
            throw error
        }
    }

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

    suspend fun saveHistoryPage(
        page: DshHistoryPage,
        expectedHistoryEpoch: String? = null,
    ): Boolean = withHistoryPageWriteLock(page.hostId, page.sessionId, expectedHistoryEpoch, rejected = false) {
        saveHistoryPageLocked(page)
        if (!page.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX)) {
            writeHistoryPreviewLocked(page.hostId, page.sessionId)
        }
        true
    }

    /**
     * Folds a fetched cursor page into the shared layout before returning to a production caller.
     * Its temporary input blobs are never published: only a source-version-matched canonical
     * index is committed. False means a recovery spool still owns this session and no authority
     * was changed; true means a canonical page was saved or a valid empty terminal marker arrived.
     */
    suspend fun saveCanonicalHistoryPage(
        page: DshHistoryPage,
        expectedHistoryEpoch: String? = null,
    ): Boolean = withHistoryPageWriteLock(page.hostId, page.sessionId, expectedHistoryEpoch, rejected = false) {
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
            return@withHistoryPageWriteLock false
        }
        val incomingEntries = decodeHistoryEntriesJsonStrict(page.entriesJson)
        if (incomingEntries.isEmpty()) {
            require(!page.hasMore) { "empty history cursor page must be terminal" }
            // A terminal empty page is a protocol marker, not an empty replacement for the
            // already cached log. Its caller persists historyComplete after this returns.
            return@withHistoryPageWriteLock true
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
                return@withHistoryPageWriteLock false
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
            try {
                restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
            } catch (_: Throwable) {
                Unit
            }
            throw cancelled
        } catch (error: Throwable) {
            staged.deleteCreatedReferences(owner.hostId)
            if (published) {
                deleteUnreferencedHistoryReferences(owner.hostId, rawRows, staged.rows)
            } else {
                rawReferences.forEach { blobStore.delete(owner.hostId, it) }
            }
            try {
                restoreHistoryPreviewLocked(owner.hostId, owner.sessionId, previousPreview)
            } catch (_: Throwable) {
                Unit
            }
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
    suspend fun mergeHistoryPage(
        page: DshHistoryPage,
        expectedHistoryEpoch: String? = null,
    ): Boolean = withHistoryPageWriteLock(page.hostId, page.sessionId, expectedHistoryEpoch, rejected = false) {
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
        true
    }

    /**
     * Writes the shared 128-event segment / 256-event latest layout. Callers that only own a
     * legacy live suffix may retain the currently cached latest page without reopening old pages.
     */
    suspend fun savePagedHistory(
        write: DshHistoryCacheWrite,
        expectedHistoryEpoch: String? = null,
    ): Boolean = withHistoryPageWriteLock(write.hostId, write.sessionId, expectedHistoryEpoch, rejected = false) {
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
                return@withHistoryPageWriteLock false
            }
        } else {
            null
        }
        if (currentSource != null && currentSource.totalEntryCount > HISTORY_CACHE_LATEST_EVENT_LIMIT) {
            // This is a bounded legacy-layout detection, not a tail truncation. Defer the live
            // suffix and retain the complete old latest row for local preparation/retry.
            return@withHistoryPageWriteLock false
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
                return@withHistoryPageWriteLock false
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
    suspend fun readHistoryPreview(hostId: String, sessionId: String): DshHistoryPreview? = readHistoryPreview(hostId, sessionId, onStage = null)

    internal suspend fun readHistoryPreview(
        hostId: String,
        sessionId: String,
        onStage: ((HistoryPreviewReadMetric) -> Unit)?,
    ): DshHistoryPreview? {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        return withHistoryPageLock(hostId, sessionId, onPreviewReadStage = onStage) {
            readHistoryPreviewLocked(hostId, sessionId, onStage)
        }
    }

    private suspend fun readHistoryPreviewLocked(
        hostId: String,
        sessionId: String,
        onStage: ((HistoryPreviewReadMetric) -> Unit)? = null,
    ): DshHistoryPreview? {
        val bytes = readHistoryPreviewPayloadLocked(hostId, sessionId, onStage) ?: return null
        return try {
            decodeHistoryPreview(hostId, sessionId, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun activeHistoryEpochForPreview(hostId: String): String = historyEpochReadAuthorityLocked(hostId).activeEpoch

    /**
     * Reads the current authority at the point a caller consumes it. A fast recovery-gate check
     * can race an external metadata change, so this must never turn a migrated Room marker into
     * a legacy preview or fallback read.
     */
    private suspend fun historyEpochReadAuthorityLocked(hostId: String): HistoryEpochReadAuthority {
        historyEpochFailClosedEpochs[hostId]?.let { epoch ->
            return HistoryEpochReadAuthority(activeEpoch = epoch, fallback = null)
        }
        val marker = database.dshSessionSyncStateDao().get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID)
        val markerEpoch = marker?.takeIf(::isHistoryEpochMarker)?.snapshotId
        return when (val read = readHistoryEpochMetadataStatus(hostId)) {
            is HistoryEpochMetadataRead.Value -> {
                val metadata = read.metadata
                val markerMatches = if (metadata.activeEpoch == LEGACY_HISTORY_EPOCH) {
                    marker == null
                } else {
                    markerEpoch == metadata.activeEpoch
                }
                if (markerMatches) {
                    HistoryEpochReadAuthority(metadata.activeEpoch, metadata.fallback)
                } else {
                    val readOnlyEpoch = markerEpoch ?: metadata.activeEpoch.takeUnless { it == LEGACY_HISTORY_EPOCH }
                        ?: error("history epoch marker is invalid")
                    historyEpochFailClosedEpochs[hostId] = readOnlyEpoch
                    HistoryEpochReadAuthority(readOnlyEpoch, fallback = null)
                }
            }

            HistoryEpochMetadataRead.Missing -> when {
                marker == null -> HistoryEpochReadAuthority(LEGACY_HISTORY_EPOCH, fallback = null)

                markerEpoch != null -> {
                    adoptUnreadableHistoryEpochMarkerLocked(hostId, requireNotNull(marker))
                    HistoryEpochReadAuthority(markerEpoch, fallback = null)
                }

                else -> error("history epoch marker is invalid")
            }

            HistoryEpochMetadataRead.Invalid -> {
                if (markerEpoch == null) error("history epoch manifest is invalid")
                adoptUnreadableHistoryEpochMarkerLocked(hostId, requireNotNull(marker))
                HistoryEpochReadAuthority(markerEpoch, fallback = null)
            }
        }
    }

    /**
     * A Room commit can survive a process death while the encrypted pointer still selects the old
     * namespace. Restore before exposing any history-derived state, rather than guessing which
     * cursor belongs to the active ordering.
     */
    private suspend fun ensureHistoryEpochJournalRecovered(hostId: String): HistoryEpochRecoveryGateOutcome = historyEpochRecoveryGate.ensure(
        hostId = hostId,
        isStillRecovered = { isHistoryEpochRecoveryStillValid(hostId) },
    ) {
        withAllHistoryPageLocks(hostId) {
            recoverHistoryEpochJournalLocked(hostId)
        }
    }

    /**
     * Checks the durable authority before reusing an in-process recovery result. This avoids the
     * global recovery lock for a healthy host, but an external metadata loss or corruption still
     * returns to the fail-closed recovery path before any history read sees a legacy default.
     */
    private suspend fun isHistoryEpochRecoveryStillValid(hostId: String): Boolean {
        if (historyEpochFailClosedEpochs.containsKey(hostId)) return false
        return when (val read = readHistoryEpochMetadataStatus(hostId)) {
            is HistoryEpochMetadataRead.Value -> {
                read.metadata.pending == null &&
                    historyEpochMirrorMatchesActiveEpoch(hostId, read.metadata.activeEpoch)
            }

            HistoryEpochMetadataRead.Missing -> database.dshSessionSyncStateDao()
                .get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID) == null

            HistoryEpochMetadataRead.Invalid -> false
        }
    }

    /**
     * Returns true only when the encrypted authority and Room epoch marker agree with no pending
     * replacement. Pending, damaged, or restored journals remain unverified for a later retry.
     */
    private suspend fun recoverHistoryEpochJournalLocked(hostId: String): Boolean {
        val metadata = when (val read = readHistoryEpochMetadataStatus(hostId)) {
            is HistoryEpochMetadataRead.Value -> read.metadata

            HistoryEpochMetadataRead.Missing -> {
                val marker = database.dshSessionSyncStateDao().get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID)
                if (marker != null && isHistoryEpochMarker(marker)) {
                    // The marker was committed with its pages/cursors in Room. Keep that
                    // coherent mirror intact, but fail closed to its epoch until the encrypted
                    // manifest becomes readable again; never reinterpret it as legacy.
                    adoptUnreadableHistoryEpochMarkerLocked(hostId, marker)
                    return false
                }
                if (marker != null) return false
                historyEpochFailClosedEpochs.remove(hostId)
                return true
            }

            HistoryEpochMetadataRead.Invalid -> {
                val marker = database.dshSessionSyncStateDao().get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID)
                if (marker != null && isHistoryEpochMarker(marker)) {
                    adoptUnreadableHistoryEpochMarkerLocked(hostId, marker)
                }
                return false
            }
        }
        val pending = metadata.pending
        if (pending != null) {
            if (pending.phase == HistoryEpochPendingPhase.APPLYING && metadata.activeEpoch != pending.epoch) {
                val previous = pending.previous ?: return false
                restoreHistoryEpochMirrorLocked(hostId, previous, metadata.activeEpoch)
                writeHistoryEpochMetadata(
                    hostId,
                    metadata.copy(pending = pending.copy(phase = HistoryEpochPendingPhase.READY)),
                )
            }
            return false
        }
        if (!historyEpochMirrorMatchesActiveEpoch(hostId, metadata.activeEpoch)) return false
        historyEpochFailClosedEpochs.remove(hostId)
        return true
    }

    private suspend fun captureHistoryEpochIndexLocked(hostId: String): HistoryEpochIndex {
        val historyDao = database.dshHistoryPageDao()
        val pages = buildList {
            historyDao.getOwners()
                .asSequence()
                .filter { it.hostId == hostId }
                .forEach { owner ->
                    add(
                        HistoryEpochPageSet(
                            sessionId = owner.sessionId,
                            pages = historyDao.getForSession(hostId, owner.sessionId),
                        ),
                    )
                }
        }
        return HistoryEpochIndex(
            pages = pages,
            syncStates = database.dshSessionSyncStateDao().getForHost(hostId)
                .filterNot(::isHistoryEpochMarker),
        )
    }

    /** Replaces only the history/cursor mirror; host/account/draft/attachment tables are untouched. */
    private suspend fun restoreHistoryEpochMirrorLocked(
        hostId: String,
        index: HistoryEpochIndex,
        activeEpoch: String,
    ) {
        database.withTransaction {
            val historyDao = database.dshHistoryPageDao()
            val syncDao = database.dshSessionSyncStateDao()
            historyDao.deleteForHost(hostId)
            index.pages.forEach { pageSet -> historyDao.upsertAll(pageSet.pages) }
            syncDao.deleteForHost(hostId)
            syncDao.upsertAll(
                buildList {
                    addAll(index.syncStates)
                    historyEpochMarker(hostId, activeEpoch)?.let(::add)
                },
            )
        }
    }

    /** Publishes target entries and intentionally omits cold old-epoch cursors from the Room mirror. */
    private suspend fun publishHistoryEpochMirrorLocked(hostId: String, pending: HistoryEpochPending) {
        database.withTransaction {
            val historyDao = database.dshHistoryPageDao()
            val syncDao = database.dshSessionSyncStateDao()
            historyDao.deleteForHost(hostId)
            pending.sessions.forEach { staged -> historyDao.upsertAll(staged.pages) }
            syncDao.deleteForHost(hostId)
            syncDao.upsertAll(
                buildList {
                    addAll(pending.sessions.map(HistoryEpochStagedSession::syncState))
                    historyEpochMarker(hostId, pending.epoch)?.let(::add)
                },
            )
        }
    }

    private suspend fun historyEpochMirrorMatchesActiveEpoch(
        hostId: String,
        activeEpoch: String,
    ): Boolean {
        val marker = database.dshSessionSyncStateDao().get(hostId, HISTORY_EPOCH_MARKER_SESSION_ID)
        return if (activeEpoch == LEGACY_HISTORY_EPOCH) {
            marker == null
        } else {
            marker != null && isHistoryEpochMarker(marker) && marker.snapshotId == activeEpoch
        }
    }

    private fun historyEpochBaselinesMatch(
        pending: HistoryEpochPending,
        baselines: List<DshHistoryEpochBaseline>,
    ): Boolean {
        if (pending.phase != HistoryEpochPendingPhase.READY) return false
        val expected = baselines.associateBy { it.syncState.sessionId }
        if (expected.size != baselines.size || pending.sessions.size != expected.size) return false
        return pending.sessions.all { staged ->
            val baseline = expected[staged.sessionId] ?: return@all false
            staged.sourceIdentity != null && staged.sourceIdentity == historyEpochBaselineIdentity(baseline)
        }
    }

    private fun historyEpochBaselineIdentity(baseline: DshHistoryEpochBaseline): String {
        val write = baseline.cacheWrite
        val source = JSONObject()
            .put("hostId", write.hostId)
            .put("sessionId", write.sessionId)
            .put(
                "entries",
                JSONArray().apply {
                    write.entries.forEach { entry ->
                        put(JSONObject().put("event", entry.eventJson).put("view", entry.viewJson ?: JSONObject.NULL))
                    }
                },
            )
            .put("hasMore", write.hasMore)
            .put("projections", write.projectionsJson ?: JSONObject.NULL)
            .put("mergeWithLatest", write.mergeWithLatest)
            .put("fetchedAt", write.fetchedAt)
            .put("syncState", baseline.syncState.toEntity().toEpochJsonWithSessionId())
            .toString()
            .toByteArray(Charsets.UTF_8)
        return try {
            MessageDigest.getInstance("SHA-256")
                .digest(source)
                .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
        } finally {
            source.fill(0)
        }
    }

    private fun discardHistoryEpochPreparationLocked(hostId: String, pending: HistoryEpochPending?) {
        pending ?: return
        pending.sessions.flatMap { staged ->
            staged.pages.flatMap { page -> listOfNotNull(page.entriesRef, page.projectionsRef) }
        }.distinct().forEach { reference ->
            runCatching { blobStore.delete(hostId, reference) }
        }
        pending.sessions.forEach { staged ->
            runCatching {
                previewBlobStore.delete(
                    hostId,
                    previewBlobStore.namedReference(
                        hostId,
                        HISTORY_PREVIEW_KIND,
                        historyPreviewName(hostId, staged.sessionId, pending.epoch),
                    ),
                )
            }
        }
    }

    private fun historyEpochMarker(hostId: String, epoch: String): DshSessionSyncStateEntity? = epoch.takeUnless { it == LEGACY_HISTORY_EPOCH }?.let { nonLegacyEpoch ->
        DshSessionSyncStateEntity(
            hostId = hostId,
            sessionId = HISTORY_EPOCH_MARKER_SESSION_ID,
            snapshotId = nonLegacyEpoch,
            baselineSeq = HISTORY_EPOCH_MARKER_VERSION,
            baselineEstablished = true,
        )
    }

    private fun isHistoryEpochMarker(state: DshSessionSyncStateEntity): Boolean = state.sessionId == HISTORY_EPOCH_MARKER_SESSION_ID &&
        state.baselineSeq == HISTORY_EPOCH_MARKER_VERSION &&
        !state.snapshotId.isNullOrBlank()

    private fun adoptUnreadableHistoryEpochMarkerLocked(
        hostId: String,
        marker: DshSessionSyncStateEntity,
    ) {
        // readNamed may be transiently unavailable (for example while the Keystore is locked).
        // The same Room transaction committed this marker with the target history/cursor rows, so
        // deleting those rows would turn a recoverable metadata read failure into data loss.
        marker.snapshotId?.let { historyEpochFailClosedEpochs[hostId] = it }
    }

    private fun readHistoryEpochMetadataStatus(hostId: String): HistoryEpochMetadataRead {
        return try {
            val metadata = blobStore.readNamedDecoded(
                hostId,
                HISTORY_EPOCH_METADATA_KIND,
                HISTORY_EPOCH_METADATA_NAME,
                historyEpochMetadataDecoderOwner,
            ) { bytes -> decodeHistoryEpochMetadata(hostId, bytes.toString(Charsets.UTF_8)) }
                ?: return HistoryEpochMetadataRead.Missing
            HistoryEpochMetadataRead.Value(metadata)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HistoryEpochMetadataRead.Invalid
        }
    }

    private suspend fun readWritableHistoryEpochMetadata(hostId: String): HistoryEpochMetadata {
        // Missing metadata is legacy only when the transactionally committed mirror also is.
        // An unreadable migrated manifest must never be overwritten by a new "legacy" journal.
        return when (val read = readHistoryEpochMetadataStatus(hostId)) {
            is HistoryEpochMetadataRead.Value -> read.metadata

            HistoryEpochMetadataRead.Missing -> {
                check(historyEpochMirrorMatchesActiveEpoch(hostId, LEGACY_HISTORY_EPOCH)) {
                    "history epoch manifest unavailable; replacement is deferred"
                }
                HistoryEpochMetadata()
            }

            HistoryEpochMetadataRead.Invalid -> error("history epoch manifest invalid; replacement is deferred")
        }
    }

    private fun writeHistoryEpochMetadata(hostId: String, metadata: HistoryEpochMetadata) {
        // This runs under the full history lock set. Invalidate before encoding so a failed
        // durable write can never leave an earlier recovery observation marked healthy.
        historyEpochRecoveryGate.invalidate(hostId)
        blobStore.invalidateNamedDecoded(hostId, HISTORY_EPOCH_METADATA_KIND, HISTORY_EPOCH_METADATA_NAME)
        val bytes = encodeHistoryEpochMetadata(metadata).toByteArray(Charsets.UTF_8)
        try {
            blobStore.writeNamed(hostId, HISTORY_EPOCH_METADATA_KIND, HISTORY_EPOCH_METADATA_NAME, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun encodeHistoryEpochMetadata(metadata: HistoryEpochMetadata): String = JSONObject()
        .put("version", HISTORY_EPOCH_METADATA_VERSION)
        .put("activeEpoch", metadata.activeEpoch)
        .apply {
            metadata.fallback?.let { fallback ->
                put(
                    "fallback",
                    JSONObject()
                        .put("epoch", fallback.epoch)
                        .put("pages", HistoryEpochIndex(pages = fallback.pages).toEpochJson()),
                )
            }
            metadata.pending?.let { pending ->
                put(
                    "pending",
                    JSONObject()
                        .put("epoch", pending.epoch)
                        .put("token", pending.token)
                        .put("ready", pending.ready)
                        .put("phase", pending.phase.name)
                        .apply { pending.previous?.let { put("previous", it.toEpochJson()) } }
                        .put(
                            "sessions",
                            JSONArray().apply {
                                pending.sessions.forEach { staged -> put(staged.toEpochJson()) }
                            },
                        ),
                )
            }
        }
        .toString()

    private fun decodeHistoryEpochMetadata(hostId: String, raw: String): HistoryEpochMetadata {
        val root = JSONObject(raw)
        val version = root.optInt("version", -1)
        require(version in 1..HISTORY_EPOCH_METADATA_VERSION) { "history epoch metadata version is invalid" }
        val activeEpoch = root.optString("activeEpoch").takeIf { it.isNotBlank() } ?: LEGACY_HISTORY_EPOCH
        val fallback = if (version >= 2) {
            root.optJSONObject("fallback")?.let { objectValue ->
                val epoch = objectValue.optString("epoch").takeIf { it.isNotBlank() }
                    ?: error("history epoch fallback epoch is invalid")
                val pages = objectValue.optJSONObject("pages")?.toEpochIndex(hostId)?.pages
                    ?: error("history epoch fallback pages are invalid")
                HistoryEpochFallback(epoch, pages)
            }
        } else {
            null
        }
        val pendingObject = root.optJSONObject("pending") ?: return HistoryEpochMetadata(activeEpoch, fallback)
        val epoch = pendingObject.optString("epoch").takeIf { it.isNotBlank() } ?: error("history epoch pending epoch is invalid")
        val token = pendingObject.optString("token").takeIf { it.isNotBlank() } ?: error("history epoch pending token is invalid")
        val sessions = pendingObject.optJSONArray("sessions") ?: JSONArray()
        val staged = buildList {
            for (index in 0 until sessions.length()) {
                add((sessions.optJSONObject(index) ?: error("history epoch pending session is invalid")).toEpochStagedSession(hostId))
            }
        }
        val previous = if (version >= 2) pendingObject.optJSONObject("previous")?.toEpochIndex(hostId) else null
        val phase = pendingObject.optString("phase")
            .takeIf { it.isNotBlank() }
            ?.let { rawPhase -> HistoryEpochPendingPhase.entries.firstOrNull { it.name == rawPhase } }
            ?: HistoryEpochPendingPhase.READY
        return HistoryEpochMetadata(
            activeEpoch = activeEpoch,
            fallback = fallback,
            pending = HistoryEpochPending(
                epoch = epoch,
                token = token,
                previous = previous,
                sessions = staged,
                ready = pendingObject.optBoolean("ready", false),
                phase = phase,
            ),
        )
    }

    private fun HistoryEpochIndex.toEpochJson(): JSONObject = JSONObject()
        .put(
            "pages",
            JSONArray().apply {
                pages.forEach { pageSet ->
                    put(
                        JSONObject()
                            .put("sessionId", pageSet.sessionId)
                            .apply { pageSet.historyEpoch?.let { put("historyEpoch", it) } }
                            .put("pages", JSONArray().apply { pageSet.pages.forEach { put(it.toEpochJson()) } }),
                    )
                }
            },
        )
        .put("syncStates", JSONArray().apply { syncStates.forEach { put(it.toEpochJsonWithSessionId()) } })

    private fun JSONObject.toEpochIndex(hostId: String): HistoryEpochIndex {
        val pageSets = optJSONArray("pages") ?: JSONArray()
        val pages = buildList {
            for (index in 0 until pageSets.length()) {
                val pageSet = pageSets.optJSONObject(index) ?: error("history epoch page set is invalid")
                val sessionId = pageSet.optString("sessionId").takeIf { it.isNotBlank() }
                    ?: error("history epoch page set session id is invalid")
                val rows = pageSet.optJSONArray("pages") ?: error("history epoch page set rows are invalid")
                add(
                    HistoryEpochPageSet(
                        sessionId = sessionId,
                        historyEpoch = pageSet.optString("historyEpoch").takeIf { it.isNotBlank() },
                        pages = buildList {
                            for (pageIndex in 0 until rows.length()) {
                                add(
                                    (rows.optJSONObject(pageIndex) ?: error("history epoch page row is invalid"))
                                        .toEpochEntity(hostId, sessionId),
                                )
                            }
                        },
                    ),
                )
            }
        }
        val stateValues = optJSONArray("syncStates") ?: JSONArray()
        val states = buildList {
            for (index in 0 until stateValues.length()) {
                val state = stateValues.optJSONObject(index) ?: error("history epoch sync state is invalid")
                val sessionId = state.optString("sessionId").takeIf { it.isNotBlank() }
                    ?: error("history epoch sync session id is invalid")
                add(state.toEpochSyncState(hostId, sessionId))
            }
        }
        return HistoryEpochIndex(pages, states)
    }

    private fun HistoryEpochStagedSession.toEpochJson(): JSONObject = JSONObject()
        .put("sessionId", sessionId)
        .put("pages", JSONArray().apply { pages.forEach { put(it.toEpochJson()) } })
        .put("syncState", syncState.toEpochJson())
        .apply { sourceIdentity?.let { put("sourceIdentity", it) } }

    private fun JSONObject.toEpochStagedSession(hostId: String): HistoryEpochStagedSession {
        val sessionId = optString("sessionId").takeIf { it.isNotBlank() }
            ?: error("history epoch pending session id is invalid")
        val pages = optJSONArray("pages") ?: error("history epoch pending pages are invalid")
        val rows = buildList {
            for (pageIndex in 0 until pages.length()) {
                add(
                    (pages.optJSONObject(pageIndex) ?: error("history epoch pending page is invalid"))
                        .toEpochEntity(hostId, sessionId),
                )
            }
        }
        val state = optJSONObject("syncState")?.toEpochSyncState(hostId, sessionId)
            ?: error("history epoch pending sync state is invalid")
        return HistoryEpochStagedSession(
            sessionId = sessionId,
            pages = rows,
            syncState = state,
            sourceIdentity = optString("sourceIdentity").takeIf { it.isNotBlank() },
        )
    }

    private fun DshHistoryPageEntity.toEpochJson(): JSONObject = JSONObject()
        .put("pageKey", pageKey)
        .put("beforeSeq", beforeSeq ?: JSONObject.NULL)
        .put("hasMore", hasMore)
        .put("entriesRef", entriesRef)
        .put("projectionsRef", projectionsRef ?: JSONObject.NULL)
        .put("fetchedAt", fetchedAt)

    private fun JSONObject.toEpochEntity(hostId: String, sessionId: String): DshHistoryPageEntity = DshHistoryPageEntity(
        hostId = hostId,
        sessionId = sessionId,
        pageKey = optString("pageKey").takeIf { it.isNotBlank() } ?: error("history epoch page key is invalid"),
        beforeSeq = (opt("beforeSeq").takeUnless { it == JSONObject.NULL } as? Number)?.toLong(),
        hasMore = optBoolean("hasMore", false),
        entriesRef = optString("entriesRef").takeIf { it.isNotBlank() } ?: error("history epoch entries ref is invalid"),
        projectionsRef = opt("projectionsRef").takeUnless { it == JSONObject.NULL } as? String,
        fetchedAt = optLong("fetchedAt", 0L),
    )

    private fun DshSessionSyncStateEntity.toEpochJson(): JSONObject = JSONObject()
        .put("lastAppliedSeq", lastAppliedSeq)
        .put("lastKnownServerSeq", lastKnownServerSeq)
        .put("oldestCachedSeq", oldestCachedSeq ?: JSONObject.NULL)
        .put("historyComplete", historyComplete)
        .put("generation", generation)
        .put("snapshotId", snapshotId ?: JSONObject.NULL)
        .put("baselineSeq", baselineSeq)
        .put("baselineEstablished", baselineEstablished)
        .put("lastNotifiedSeq", lastNotifiedSeq)
        .put("lastNotifiedKind", lastNotifiedKind ?: JSONObject.NULL)
        .put("updatedAt", updatedAt)

    private fun DshSessionSyncStateEntity.toEpochJsonWithSessionId(): JSONObject = toEpochJson()
        .put("sessionId", sessionId)

    private fun JSONObject.toEpochSyncState(hostId: String, sessionId: String): DshSessionSyncStateEntity = DshSessionSyncStateEntity(
        hostId = hostId,
        sessionId = sessionId,
        lastAppliedSeq = optLong("lastAppliedSeq", -1L),
        lastKnownServerSeq = optLong("lastKnownServerSeq", -1L),
        oldestCachedSeq = (opt("oldestCachedSeq").takeUnless { it == JSONObject.NULL } as? Number)?.toLong(),
        historyComplete = optBoolean("historyComplete", false),
        generation = optLong("generation", 0L),
        snapshotId = opt("snapshotId").takeUnless { it == JSONObject.NULL } as? String,
        baselineSeq = optLong("baselineSeq", -1L),
        baselineEstablished = optBoolean("baselineEstablished", false),
        lastNotifiedSeq = optLong("lastNotifiedSeq", -1L),
        lastNotifiedKind = opt("lastNotifiedKind").takeUnless { it == JSONObject.NULL } as? String,
        updatedAt = optLong("updatedAt", 0L),
    )

    private suspend fun readHistoryPreviewPayloadLocked(
        hostId: String,
        sessionId: String,
        onStage: ((HistoryPreviewReadMetric) -> Unit)? = null,
    ): ByteArray? {
        val authorityStartedAt = onStage?.let { System.nanoTime() }
        val authority = historyEpochReadAuthorityLocked(hostId)
        authorityStartedAt?.let { startedAt ->
            recordPreviewReadStage(onStage, HistoryPreviewReadPhase.AUTHORITY, startedAt)
        }
        // When the encrypted manifest is temporarily unreadable, a committed Room marker pins
        // this process to its target epoch. Never open a legacy preview merely because the
        // manifest could not be decrypted at that instant.
        readHistoryPreviewPayloadForEpochLocked(hostId, sessionId, authority.activeEpoch)?.let { return it }
        // A cold session has no active new-epoch cursor or Room index. Its older preview may be
        // rendered as a real-body fallback only; no caller can infer a new cursor from it.
        val fallback = authority.fallback
        val fallbackPages = fallback?.pages?.firstOrNull { it.sessionId == sessionId }
        if (fallbackPages != null && database.dshHistoryPageDao().getForSession(hostId, sessionId).isEmpty()) {
            return readHistoryPreviewPayloadForEpochLocked(hostId, sessionId, fallbackPages.historyEpoch ?: fallback.epoch)
        }
        return null
    }

    private fun readHistoryPreviewPayloadForEpochLocked(
        hostId: String,
        sessionId: String,
        historyEpoch: String,
    ): ByteArray? {
        val reference = previewBlobStore.namedReference(
            hostId,
            HISTORY_PREVIEW_KIND,
            historyPreviewName(hostId, sessionId, historyEpoch),
        )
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
                withLocalHistoryPageWriteLock(owner.hostId, owner.sessionId, rejected = false) {
                    prepareHistoryPreviewLocked(owner)
                }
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
        val historyEpoch = currentWritableHistoryEpochLocked(owner.hostId)
            ?: error("history epoch replacement is pending")
        val previous = readHistoryRepairStagingLocked(owner)
        if (
            previous != null &&
            previous.expectedRevision == expectedRevision &&
            previous.historyEpoch == historyEpoch
        ) {
            return@withHistoryPageLock previous
        }
        previous?.let { deleteHistoryRepairStagingLocked(it) }
        val staging = DshHistoryRepairStaging(
            owner = owner,
            expectedRevision = expectedRevision,
            attemptId = UUID.randomUUID().toString(),
            historyEpoch = historyEpoch,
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
        require(historyEpochWriteAllowedLocked(staging.owner.hostId, current.historyEpoch)) {
            "history repair epoch changed"
        }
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
        if (!historyEpochWriteAllowedLocked(staging.owner.hostId, staging.historyEpoch)) {
            return@withHistoryPageLock DshHistoryRepairCommit.Stale
        }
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

    suspend fun saveRecoveryHistoryPage(
        page: DshHistoryPage,
        expectedHistoryEpoch: String? = null,
    ): Boolean {
        require(parseRecoveryHistoryPageKey(page.pageKey) != null) {
            "recovery page key must encode its next cursor"
        }
        return saveHistoryPage(page, expectedHistoryEpoch)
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
        expectedHistoryEpoch: String? = null,
    ): DshRecoveredHistoryCommit {
        val owner = canonicalPages.firstOrNull() ?: return DshRecoveredHistoryCommit.Stale
        val hostId = owner.hostId
        val sessionId = owner.sessionId
        return withHistoryPageWriteLock(
            hostId,
            sessionId,
            expectedHistoryEpoch,
            rejected = DshRecoveredHistoryCommit.Stale,
        ) {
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
                    return@withHistoryPageWriteLock DshRecoveredHistoryCommit.Stale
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
        expectedHistoryEpoch: String? = null,
    ): Boolean {
        val owner = pages.firstOrNull() ?: return false
        return withHistoryPageWriteLock(owner.hostId, owner.sessionId, expectedHistoryEpoch, rejected = false) {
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
        val rows = historyPageRowsForReadLocked(hostId, sessionId)
        val page = rows.firstOrNull { it.pageKey == pageKey }
            ?.let(::decodeHistoryPageRow)
            ?: return@withHistoryPageLock null
        DshHistoryPageSnapshot(
            page = page,
            headers = rows.map { row -> row.toHistoryPageHeader() }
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

    private suspend fun getHistoryPageLocked(hostId: String, sessionId: String, pageKey: String): DshHistoryPage? = activeHistoryPageRow(hostId, sessionId, pageKey)
        ?: fallbackHistoryPageRowForReadLocked(hostId, sessionId, pageKey)
            ?.let(::decodeHistoryPageRow)

    private suspend fun activeHistoryPageRow(hostId: String, sessionId: String, pageKey: String): DshHistoryPage? = database.dshHistoryPageDao()
        .get(hostId, sessionId, pageKey)
        ?.let(::decodeHistoryPageRow)

    /**
     * Exposes a cold pre-migration page only as a body read. It is deliberately absent from
     * [hasHistoryPage], cursor selection, and sync state, so it can never seed a new epoch delta.
     */
    private suspend fun fallbackHistoryPageRowForReadLocked(
        hostId: String,
        sessionId: String,
        pageKey: String,
    ): DshHistoryPageEntity? = historyEpochReadAuthorityLocked(hostId).fallback
        ?.pages
        ?.firstOrNull { it.sessionId == sessionId }
        ?.pages
        ?.firstOrNull { it.pageKey == pageKey }

    private suspend fun historyPageRowsForReadLocked(hostId: String, sessionId: String): List<DshHistoryPageEntity> {
        val activeRows = database.dshHistoryPageDao().getForSession(hostId, sessionId)
        return activeRows.ifEmpty {
            historyEpochReadAuthorityLocked(hostId).fallback
                ?.pages
                ?.firstOrNull { it.sessionId == sessionId }
                ?.pages
                .orEmpty()
        }
    }

    suspend fun listHistoryPages(hostId: String, sessionId: String): List<DshHistoryPage> = withHistoryPageLock(hostId, sessionId) {
        historyPageRowsForReadLocked(hostId, sessionId)
            .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
            .mapNotNull(::decodeHistoryPageRow)
    }

    /** Returns only Room metadata and never opens or decrypts history/projection blobs. */
    suspend fun listHistoryPageHeaders(hostId: String, sessionId: String): List<DshHistoryPageHeader> = withHistoryPageLock(hostId, sessionId) {
        val activeHeaders = database.dshHistoryPageDao().getHeadersForSession(hostId, sessionId)
        activeHeaders.ifEmpty {
            historyPageRowsForReadLocked(hostId, sessionId).map { row -> row.toHistoryPageHeader() }
        }
            .filterNot { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }
    }

    private fun DshHistoryPageEntity.toHistoryPageHeader(): DshHistoryPageHeader = DshHistoryPageHeader(
        hostId = hostId,
        sessionId = sessionId,
        pageKey = pageKey,
        beforeSeq = beforeSeq,
        hasMore = hasMore,
        fetchedAt = fetchedAt,
    )

    private suspend fun prepareHistoryPreviewLocked(owner: DshHistoryOwner): Boolean {
        val allRows = database.dshHistoryPageDao().getForSession(owner.hostId, owner.sessionId)
        // A recovery spool owns its own atomic commit and must not be compacted out from under it.
        if (allRows.any { it.pageKey.startsWith(RECOVERY_HISTORY_PAGE_PREFIX) }) return false
        val rows = allRows
        if (rows.isEmpty()) return false
        val previewSource = previewSourceRows(rows)
        val sourceVersion = historyPreviewSourceVersion(previewSource)
        val sourcePages = previewSource.map { row -> readBoundedPreviewSourcePage(row) }
        val existingPreview = readHistoryPreviewLocked(owner.hostId, owner.sessionId)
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
        val historyEpoch = activeHistoryEpochForPreview(hostId)
        previewBlobStore.writeNamed(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId, historyEpoch), payload)
        check(readHistoryPreviewLocked(hostId, sessionId)?.sourceVersion == expectedSourceVersion) {
            "history preview atomic replacement did not verify"
        }
    }

    private suspend fun restoreHistoryPreviewLocked(hostId: String, sessionId: String, previous: ByteArray?) {
        val historyEpoch = activeHistoryEpochForPreview(hostId)
        if (previous == null) {
            previewBlobStore.delete(
                hostId,
                previewBlobStore.namedReference(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId, historyEpoch)),
            )
        } else {
            previewBlobStore.writeNamed(hostId, HISTORY_PREVIEW_KIND, historyPreviewName(hostId, sessionId, historyEpoch), previous)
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

    private suspend fun writeHistoryPreviewLocked(hostId: String, sessionId: String): Boolean {
        val historyEpoch = currentWritableHistoryEpochLocked(hostId) ?: return false
        return writeHistoryEpochPreviewLocked(
            hostId = hostId,
            sessionId = sessionId,
            historyEpoch = historyEpoch,
            rows = canonicalHistoryRows(hostId, sessionId),
        )
    }

    private suspend fun writeHistoryEpochPreviewLocked(
        hostId: String,
        sessionId: String,
        historyEpoch: String,
        rows: List<DshHistoryPageEntity>,
    ): Boolean = try {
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
            previewBlobStore.writeNamed(
                hostId,
                HISTORY_PREVIEW_KIND,
                historyPreviewName(hostId, sessionId, historyEpoch),
                payload,
            )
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

    // The preview representation can change without migrating authoritative history. An older
    // readable preview remains a fallback, but preparation must rebuild its truncated references.
    private fun historyPreviewSourceVersion(rows: List<DshHistoryPageEntity>): String = "tool-ref-v2:" + historySourceVersion(rows)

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

    private fun historyPreviewName(hostId: String, sessionId: String, historyEpoch: String): String {
        // Preserve the old legacy filename so genuine v0/v2 bodies remain available offline.
        val material = if (historyEpoch == LEGACY_HISTORY_EPOCH) {
            "$hostId\u0000$sessionId"
        } else {
            "$hostId\u0000$sessionId\u0000$historyEpoch"
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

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

    suspend fun getDraft(hostId: String, sessionId: String): DshSessionDraft? = withContext(ioDispatcher) {
        val row = database.dshSessionDraftDao().get(hostId, sessionId) ?: return@withContext null
        val payload = blobStore.read(hostId, row.payloadRef)?.toString(Charsets.UTF_8) ?: return@withContext null
        runCatching { decodeDraft(row.hostId, row.sessionId, row.updatedAt, payload) }.getOrNull()
    }

    suspend fun saveDraft(draft: DshSessionDraft): Unit = withContext(ioDispatcher) {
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

    suspend fun deleteDraft(hostId: String, sessionId: String): Unit = withContext(ioDispatcher) {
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

    suspend fun getSyncState(hostId: String, sessionId: String): DshSessionSyncState? {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        return withHistoryPageLock(hostId, sessionId) {
            database.dshSessionSyncStateDao().get(hostId, sessionId)?.toModel()
        }
    }

    suspend fun listSyncStates(hostId: String): List<DshSessionSyncState> {
        ensureHistoryEpochJournalRecovered(hostId)
        return withAllHistoryPageLocks(hostId) {
            database.dshSessionSyncStateDao().getForHost(hostId)
                .filterNot(::isHistoryEpochMarker)
                .map { it.toModel() }
        }
    }

    suspend fun saveSyncState(
        state: DshSessionSyncState,
        expectedHistoryEpoch: String? = null,
    ): Boolean {
        require(state.hostId.isNotBlank()) { "hostId must not be blank" }
        require(state.sessionId.isNotBlank()) { "sessionId must not be blank" }
        return withHistoryPageWriteLock(
            state.hostId,
            state.sessionId,
            expectedHistoryEpoch,
            rejected = false,
        ) {
            database.dshSessionSyncStateDao().upsert(state.toEntity())
            true
        }
    }

    suspend fun saveSyncStates(
        states: List<DshSessionSyncState>,
        expectedHistoryEpochs: Map<String, String> = emptyMap(),
    ): Boolean {
        if (states.isEmpty()) return true
        states.forEach {
            require(it.hostId.isNotBlank()) { "hostId must not be blank" }
            require(it.sessionId.isNotBlank()) { "sessionId must not be blank" }
        }
        for (hostId in states.mapTo(linkedSetOf()) { it.hostId }) {
            ensureHistoryEpochJournalRecovered(hostId)
        }
        return withHistoryPageLocksForHosts(states.map { it.hostId }) {
            if (
                states.asSequence().map { it.hostId }.distinct().any { hostId ->
                    !historyEpochWriteAllowedLocked(hostId, expectedHistoryEpochs[hostId])
                }
            ) {
                return@withHistoryPageLocksForHosts false
            }
            database.dshSessionSyncStateDao().upsertAll(states.map { it.toEntity() })
            true
        }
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
        withAllHistoryPageLocks(hostId) {
            historyEpochRecoveryGate.invalidate(hostId)
            blobStore.invalidateNamedDecoded(hostId, HISTORY_EPOCH_METADATA_KIND, HISTORY_EPOCH_METADATA_NAME)
            historyEpochFailClosedEpochs.remove(hostId)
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
        const val LEGACY_HISTORY_EPOCH = "legacy"
        const val HISTORY_EPOCH_METADATA_KIND = "history-epoch-state"
        const val HISTORY_EPOCH_METADATA_NAME = "active"
        const val HISTORY_EPOCH_METADATA_VERSION = 3
        const val HISTORY_EPOCH_MARKER_SESSION_ID = ""
        const val HISTORY_EPOCH_MARKER_VERSION = Long.MIN_VALUE + 17L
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
                val child = value.opt(key)
                val compact = if (key in HISTORY_PREVIEW_DETAIL_REFERENCE_FIELDS && child is JSONObject) {
                    // References are addresses, not prose: truncating their strings or dropping
                    // version/field/epoch makes an otherwise visible tool card impossible to open.
                    JSONObject().apply {
                        listOf("seq", "version", "field", "historyEpoch").forEach { field ->
                            if (child.has(field)) put(field, child.opt(field))
                        }
                    }
                } else {
                    compactHistoryPreviewValue(child, textLimit, depth + 1)
                }
                put(key, compact)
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
    .put("historyEpoch", staging.historyEpoch)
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
    val historyEpoch = root.optString("historyEpoch").takeIf { it.isNotBlank() } ?: "legacy"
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
    return DshHistoryRepairStaging(
        owner = owner,
        expectedRevision = revision,
        attemptId = attemptId,
        pages = stagedPages,
        historyEpoch = historyEpoch,
    )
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
private val HISTORY_PREVIEW_DETAIL_REFERENCE_FIELDS = setOf("detailRef", "detailsRef")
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
