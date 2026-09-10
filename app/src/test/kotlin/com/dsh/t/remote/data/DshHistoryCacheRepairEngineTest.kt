package com.dsh.t.remote.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dsh.t.remote.model.DshHistoryEntry
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config


@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DshHistoryCacheRepairEngineTest {
    private val owner = DshHistoryOwner("host-a", "session-a")

    @Test
    fun fetchesNewestFirstUntilTerminalAndUsesDerivedIntCursor() = runTest {
        val store = FakeRepairStore()
        val requested = mutableListOf<Int?>()
        val engine = DshHistoryCacheRepairEngine(store)

        val result = engine.repair(owner, fetchPage = { before, maxMessages ->
            assertThat(maxMessages).isEqualTo(HISTORY_REPAIR_PAGE_SIZE)
            requested += before
            when (before) {
                null -> DshHistoryRepairPage(null, hasMore = true, entries = entries(4L..7L))
                4 -> DshHistoryRepairPage(4L, hasMore = false, entries = entries(0L..3L))
                else -> error("unexpected cursor $before")
            }
        })

        assertThat(result).isEqualTo(DshHistoryRepairResult.Repaired(pageCount = 2, eventCount = 8))
        assertThat(requested).containsExactly(null, 4)
        assertThat(store.staging.pages.map { it.requestedBeforeSeq }).containsExactly(null, 4L)
    }

    @Test
    fun identicalBoundaryIsAllowedButSparseHistoryIsUnsupported() = runTest {
        val duplicateStore = FakeRepairStore()
        val duplicateResult = DshHistoryCacheRepairEngine(duplicateStore).repair(owner, fetchPage = { before, _ ->
            if (before == null) {
                DshHistoryRepairPage(null, hasMore = true, entries = entries(4L..7L))
            } else {
                DshHistoryRepairPage(before.toLong(), hasMore = false, entries = entries(0L..4L))
            }
        })
        assertThat(duplicateResult).isInstanceOf(DshHistoryRepairResult.Repaired::class.java)

        val conflictStore = FakeRepairStore()
        val conflictingEntries = entries(0L..4L).toMutableList().apply {
            this[lastIndex] = DshHistoryEntry(
                eventJson = "{\"seq\":4,\"type\":\"assistant/message\",\"data\":{\"content\":\"conflict\"}}",
                viewJson = null,
            )
        }
        val conflictResult = DshHistoryCacheRepairEngine(conflictStore).repair(owner, fetchPage = { before, _ ->
            if (before == null) {
                DshHistoryRepairPage(null, hasMore = true, entries = entries(4L..7L))
            } else {
                DshHistoryRepairPage(before.toLong(), hasMore = false, entries = conflictingEntries)
            }
        })
        assertThat(conflictResult).isInstanceOf(DshHistoryRepairResult.Failed::class.java)
        assertThat((conflictResult as DshHistoryRepairResult.Failed).reasonCode).isEqualTo("history_page_invalid")
        assertThat(conflictStore.commitCount).isZero()

        val inPageGapStore = FakeRepairStore()
        val inPageGapResult = DshHistoryCacheRepairEngine(inPageGapStore).repair(owner, fetchPage = { before, _ ->
            if (before == null) {
                DshHistoryRepairPage(null, hasMore = true, entries = entries(4L..7L))
            } else {
                DshHistoryRepairPage(
                    before.toLong(),
                    hasMore = false,
                    entries = listOf(entries(0L..0L).single(), entries(2L..2L).single()),
                )
            }
        })
        assertThat(inPageGapResult).isInstanceOf(DshHistoryRepairResult.Failed::class.java)
        assertThat((inPageGapResult as DshHistoryRepairResult.Failed).reasonCode)
            .isEqualTo("history_sparse_unsupported")
        assertThat(inPageGapStore.commitCount).isZero()

        val crossPageGapStore = FakeRepairStore()
        val crossPageGapResult = DshHistoryCacheRepairEngine(crossPageGapStore).repair(owner, fetchPage = { before, _ ->
            if (before == null) {
                DshHistoryRepairPage(null, hasMore = true, entries = entries(4L..7L))
            } else {
                DshHistoryRepairPage(before.toLong(), hasMore = false, entries = entries(0L..2L))
            }
        })
        assertThat(crossPageGapResult).isInstanceOf(DshHistoryRepairResult.Failed::class.java)
        assertThat((crossPageGapResult as DshHistoryRepairResult.Failed).reasonCode)
            .isEqualTo("history_sparse_unsupported")
        assertThat(crossPageGapStore.commitCount).isZero()

        val nonOriginTerminalStore = FakeRepairStore()
        val nonOriginTerminal = DshHistoryCacheRepairEngine(nonOriginTerminalStore).repair(owner, fetchPage = { before, _ ->
            assertThat(before).isNull()
            DshHistoryRepairPage(null, hasMore = false, entries = entries(4L..7L))
        })
        assertThat(nonOriginTerminal).isInstanceOf(DshHistoryRepairResult.Failed::class.java)
        assertThat((nonOriginTerminal as DshHistoryRepairResult.Failed).reasonCode)
            .isEqualTo("history_sparse_unsupported")
        assertThat(nonOriginTerminalStore.commitCount).isZero()
    }

    @Test
    fun forceRepairDoesNotDownloadAnUncachedOwnerAndCanRepairHealthyMetadata() = runTest {
        val missing = FakeRepairStore(status = DshHistoryRepairProbeStatus.NO_CACHED_OWNER)
        var fetched = false
        val noOwner = DshHistoryCacheRepairEngine(missing).repair(owner, fetchPage = { _, _ ->
            fetched = true
            error("must not fetch an uncached owner")
        }, forceRepair = true)
        assertThat(noOwner).isEqualTo(DshHistoryRepairResult.NoCachedOwner)
        assertThat(fetched).isFalse()

        val forced = FakeRepairStore(status = DshHistoryRepairProbeStatus.HEALTHY)
        val repaired = DshHistoryCacheRepairEngine(forced).repair(owner, fetchPage = { _, _ ->
            DshHistoryRepairPage(null, hasMore = false, entries = entries(0L..1L))
        }, forceRepair = true)
        assertThat(repaired).isEqualTo(DshHistoryRepairResult.Repaired(pageCount = 1, eventCount = 2))

        val activeLegacy = FakeRepairStore(status = DshHistoryRepairProbeStatus.REPAIR_IN_PROGRESS)
        assertThat(
            DshHistoryCacheRepairEngine(activeLegacy).repair(owner, fetchPage = { _, _ ->
                error("healthy legacy recovery must remain deferred by default")
            }),
        ).isEqualTo(DshHistoryRepairResult.RepairInProgress)
        val forcedLegacy = FakeRepairStore(status = DshHistoryRepairProbeStatus.REPAIR_IN_PROGRESS)
        val forcedLegacyResult = DshHistoryCacheRepairEngine(forcedLegacy).repair(owner, fetchPage = { _, _ ->
            DshHistoryRepairPage(null, hasMore = false, entries = entries(0L..1L))
        }, forceRepair = true)
        assertThat(forcedLegacyResult).isEqualTo(DshHistoryRepairResult.Repaired(pageCount = 1, eventCount = 2))
    }

    @Test
    fun cursorOverflowIsReportedWithoutCallingTheFetcherAgain() = runTest {
        val store = FakeRepairStore()
        var calls = 0
        val result = DshHistoryCacheRepairEngine(store).repair(owner, fetchPage = { before, _ ->
            calls++
            assertThat(before).isNull()
            DshHistoryRepairPage(null, hasMore = true, entries = entries((Int.MAX_VALUE.toLong() + 1L)..(Int.MAX_VALUE.toLong() + 1L)))
        })

        assertThat(result).isInstanceOf(DshHistoryRepairResult.Failed::class.java)
        assertThat((result as DshHistoryRepairResult.Failed).reasonCode).isEqualTo("history_cursor_out_of_range")
        assertThat(calls).isEqualTo(1)
        assertThat(store.commitCount).isZero()
    }

    private fun entries(range: LongRange): List<DshHistoryEntry> = range.map { sequence ->
        DshHistoryEntry(
            eventJson = "{\"seq\":$sequence,\"type\":\"assistant/message\"}",
            viewJson = null,
        )
    }

    private class FakeRepairStore(
        private val status: DshHistoryRepairProbeStatus = DshHistoryRepairProbeStatus.NEEDS_REPAIR,
    ) : DshHistoryRepairStore {
        private val owner = DshHistoryOwner("host-a", "session-a")
        var staging = DshHistoryRepairStaging(owner, "revision-a", "attempt-a")
        var commitCount = 0

        override suspend fun inspectHistoryRepairOwner(
            owner: DshHistoryOwner,
            forceIntegrityCheck: Boolean,
        ): DshHistoryRepairProbe = DshHistoryRepairProbe(owner, status, staging.expectedRevision)

        override suspend fun beginHistoryRepair(
            owner: DshHistoryOwner,
            expectedRevision: String,
        ): DshHistoryRepairStaging = staging

        override suspend fun appendHistoryRepairPage(
            staging: DshHistoryRepairStaging,
            page: DshHistoryRepairPage,
        ): DshHistoryRepairStaging {
            val sequences = page.entries.mapNotNull(::historyEntrySequence)
            this.staging = staging.copy(
                pages = staging.pages + DshHistoryRepairStagedPage(
                    requestedBeforeSeq = page.requestedBeforeSeq,
                    hasMore = page.hasMore,
                    entriesRef = "entries-${staging.pages.size}",
                    projectionsRef = null,
                    firstSequence = sequences.first(),
                    lastSequence = sequences.last(),
                    entryCount = sequences.size,
                ),
            )
            return this.staging
        }

        override suspend fun commitAuthoritativeHistoryRepair(
            staging: DshHistoryRepairStaging,
        ): DshHistoryRepairCommit {
            commitCount++
            return DshHistoryRepairCommit.Committed
        }
    }
}
