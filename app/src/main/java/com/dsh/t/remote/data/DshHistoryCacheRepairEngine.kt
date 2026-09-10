package com.dsh.t.remote.data

import com.dsh.t.remote.model.DshHistoryEntry
import kotlinx.coroutines.CancellationException


/**
 * Network-facing state machine for repairing an already-cached history owner.
 *
 * The fetcher is deliberately supplied by the caller so this class has no dependency on
 * HostRuntimeRegistry or SessionSyncCoordinator. Every remote request happens outside the
 * repository's owner lock; only encrypted staging and the final CAS publication enter the store.
 */
internal class DshHistoryCacheRepairEngine(
    private val store: DshHistoryRepairStore,
    private val maxPages: Int = HISTORY_REPAIR_MAX_PAGES,
) {
    init {
        require(maxPages > 0) { "history repair page limit must be positive" }
    }

    suspend fun repair(
        owner: DshHistoryOwner,
        fetchPage: suspend (beforeSeq: Int?, maxMessages: Int) -> DshHistoryRepairPage,
        forceRepair: Boolean = false,
        forceIntegrityCheck: Boolean = false,
    ): DshHistoryRepairResult {
        val probe = store.inspectHistoryRepairOwner(owner, forceIntegrityCheck)
        when (probe.status) {
            DshHistoryRepairProbeStatus.NO_CACHED_OWNER -> return DshHistoryRepairResult.NoCachedOwner
            DshHistoryRepairProbeStatus.HEALTHY -> if (!forceRepair) return DshHistoryRepairResult.Healthy
            DshHistoryRepairProbeStatus.REPAIR_IN_PROGRESS -> if (!forceRepair) return DshHistoryRepairResult.RepairInProgress
            DshHistoryRepairProbeStatus.NEEDS_REPAIR -> Unit
        }
        val expectedRevision = probe.revision
            ?: return DshHistoryRepairResult.Failed(
                reasonCode = "repair_revision_missing",
                cause = IllegalStateException("repair probe did not provide a revision"),
            )
        val staging = try {
            store.beginHistoryRepair(owner, expectedRevision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return DshHistoryRepairResult.Failed("staging_begin_failed", error)
        }
        try {
            validateStaging(staging)
        } catch (error: UnsupportedHistoryRepairException) {
            return DshHistoryRepairResult.Failed("history_sparse_unsupported", error, staging)
        } catch (error: Throwable) {
            return DshHistoryRepairResult.Failed("staging_manifest_invalid", error, staging)
        }

        var current = staging
        var beforeSeq = current.pages.lastOrNull()?.takeIf { it.hasMore }?.firstSequence
        val seenCursors = current.pages.mapNotNullTo(linkedSetOf()) { it.requestedBeforeSeq }
        var previousBoundary: BoundaryEntry? = null
        if (current.pages.isEmpty()) seenCursors.clear()

        if (current.pages.lastOrNull()?.hasMore != false) {
            while (true) {
                if (current.pages.size >= maxPages) {
                    return DshHistoryRepairResult.Failed(
                        "history_page_limit",
                        IllegalStateException("history repair exceeded $maxPages pages"),
                        current,
                    )
                }
                val requestBefore = beforeSeq
                val cursor = try {
                    requestBefore?.let { toIntCursor(it) }
                } catch (error: Throwable) {
                    return DshHistoryRepairResult.Failed("history_cursor_out_of_range", error, current)
                }
                val page = try {
                    // Deliberately outside the repository lock: a slow Host must not block live
                    // history writes or readers for this owner or any other owner.
                    fetchPage(cursor, HISTORY_REPAIR_PAGE_SIZE)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    return DshHistoryRepairResult.NetworkFailure(error)
                }
                val validated = try {
                    validateFetchedPage(page, requestBefore, current.pages.lastOrNull(), previousBoundary)
                } catch (error: UnsupportedHistoryRepairException) {
                    return DshHistoryRepairResult.Failed("history_sparse_unsupported", error, current)
                } catch (error: Throwable) {
                    return DshHistoryRepairResult.Failed("history_page_invalid", error, current)
                }
                if (validated.nextBeforeSeq != null && !seenCursors.add(validated.nextBeforeSeq)) {
                    return DshHistoryRepairResult.Failed(
                        "history_cursor_stalled",
                        IllegalStateException("history repair cursor did not move toward the beginning"),
                        current,
                    )
                }
                current = try {
                    store.appendHistoryRepairPage(current, page)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    return DshHistoryRepairResult.Failed("staging_page_failed", error, current)
                }
                if (!page.hasMore) break
                beforeSeq = validated.nextBeforeSeq
                    ?: return DshHistoryRepairResult.Failed(
                        "history_cursor_missing",
                        IllegalStateException("non-terminal history page did not produce a cursor"),
                        current,
                    )
                previousBoundary = BoundaryEntry(validated.firstSequence, page.entries.first())
            }
        }

        val commit = try {
            store.commitAuthoritativeHistoryRepair(current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return DshHistoryRepairResult.Failed("repair_commit_failed", error, current)
        }
        return when (commit) {
            DshHistoryRepairCommit.Committed -> DshHistoryRepairResult.Repaired(
                pageCount = current.pages.size,
                eventCount = current.pages.sumOf(DshHistoryRepairStagedPage::entryCount),
            )

            DshHistoryRepairCommit.Stale -> DshHistoryRepairResult.Stale(current)
        }
    }

    private fun validateStaging(staging: DshHistoryRepairStaging) {
        require(staging.pages.size <= maxPages) { "staging manifest exceeds page limit" }
        staging.pages.forEachIndexed { index, page ->
            require(page.entryCount in 1..HISTORY_REPAIR_PAGE_SIZE) { "staging page entry count is invalid" }
            require(page.firstSequence >= 0L && page.lastSequence >= page.firstSequence) {
                "staging page sequence range is invalid"
            }
            if (page.lastSequence - page.firstSequence + 1L != page.entryCount.toLong()) {
                throw UnsupportedHistoryRepairException()
            }
            if (index == 0) {
                require(page.requestedBeforeSeq == null) { "first staging page has a cursor" }
            } else {
                val previous = staging.pages[index - 1]
                require(page.requestedBeforeSeq == previous.firstSequence) {
                    "staging cursors are not derived from the preceding page"
                }
                require(page.lastSequence <= previous.firstSequence) {
                    "staging pages are not ordered newest-first"
                }
                require(
                    page.lastSequence == previous.firstSequence ||
                        page.lastSequence + 1L == previous.firstSequence,
                ) {
                    throw UnsupportedHistoryRepairException()
                }
            }
        }
        staging.pages.zipWithNext().forEach { (page, next) ->
            if (page.hasMore) {
                require(next.requestedBeforeSeq == page.firstSequence) {
                    "a terminal staging page cannot be followed by another page"
                }
            } else {
                error("staging manifest contains pages after a terminal page")
            }
        }
        if (staging.pages.lastOrNull()?.hasMore == false && staging.pages.last().firstSequence != 0L) {
            throw UnsupportedHistoryRepairException()
        }
    }

    private fun validateFetchedPage(
        page: DshHistoryRepairPage,
        requestedBeforeSeq: Long?,
        previous: DshHistoryRepairStagedPage?,
        previousBoundary: BoundaryEntry?,
    ): ValidatedRepairPage {
        require(page.requestedBeforeSeq == requestedBeforeSeq) {
            "history response cursor does not match the request"
        }
        require(page.entries.isNotEmpty()) { "history response page is empty" }
        require(page.entries.size <= HISTORY_REPAIR_PAGE_SIZE) {
            "history response exceeds $HISTORY_REPAIR_PAGE_SIZE events"
        }
        val sequences = page.entries.map { entry ->
            historyEntrySequence(entry)
                ?: throw IllegalStateException("history response contains an unsequenced entry")
        }
        require(sequences.all { it >= 0L }) { "history response contains a negative sequence" }
        if (!sequences.zipWithNext().all { (left, right) -> right == left + 1L }) {
            throw UnsupportedHistoryRepairException()
        }
        val first = sequences.first()
        val last = sequences.last()
        if (requestedBeforeSeq != null) {
            // Some deployed history readers are inclusive at the page boundary. Equal boundary
            // entries are safe because the canonicalizer later accepts only identical duplicates.
            require(last <= requestedBeforeSeq) { "history response is not before its cursor" }
        }
        if (previous != null) {
            require(last <= previous.firstSequence) {
                "history response pages are not ordered toward the log origin"
            }
            if (last != previous.firstSequence && last + 1L != previous.firstSequence) {
                throw UnsupportedHistoryRepairException()
            }
        }
        if (previousBoundary != null && last == previousBoundary.sequence) {
            require(page.entries.last() == previousBoundary.entry) {
                "history sequence $last has conflicting boundary content"
            }
        }
        if (page.hasMore) require(first > 0L) { "history response claims more before sequence zero" }
        if (!page.hasMore && first != 0L) throw UnsupportedHistoryRepairException()
        if (!page.hasMore) {
            require(page.projectionsJson == null || page.projectionsJson.isNotBlank()) {
                "terminal history projection is malformed"
            }
        }
        return ValidatedRepairPage(
            nextBeforeSeq = first.takeIf { page.hasMore },
            firstSequence = first,
            lastSequence = last,
        )
    }

    private fun toIntCursor(value: Long): Int {
        require(value in 0L..Int.MAX_VALUE.toLong()) {
            "history cursor cannot be represented by the mobile API: $value"
        }
        return value.toInt()
    }

    private data class ValidatedRepairPage(
        val nextBeforeSeq: Long?,
        val firstSequence: Long,
        val lastSequence: Long,
    )

    private data class BoundaryEntry(
        val sequence: Long,
        val entry: DshHistoryEntry,
    )

    private class UnsupportedHistoryRepairException : IllegalStateException()
}
