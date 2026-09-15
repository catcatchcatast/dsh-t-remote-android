package com.dsh.t.remote.ui

import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.DshHistoryPage
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.DshModelOption
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.model.HostRpcRef
import com.dsh.t.remote.runtime.NativeHostRuntimeSnapshot
import com.dsh.t.remote.runtime.PendingInteraction
import com.dsh.t.remote.runtime.PendingInteractionKind
import com.dsh.t.remote.ui.conversation.ConversationBodyPart
import com.dsh.t.remote.ui.conversation.ConversationHistoryParser
import com.dsh.t.remote.ui.conversation.ConversationItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DshHomeViewModelTest {
    @Test
    fun modelSelectionMetadataDoesNotBecomeAnUnsupportedChatCard() {
        val items = com.dsh.t.remote.ui.conversation.ConversationHistoryParser.parse(
            listOf(
                DshHistoryEntry(eventJson = """{"seq":7,"type":"model/selection","body":{"provider":"openai","model":"gpt-5.6-sol"}}""", viewJson = null),
                DshHistoryEntry(eventJson = """{"seq":8,"type":"plugin/unknown","body":{}}""", viewJson = null),
            ),
        )
        assertEquals(listOf(7L, 8L), items.map { it.seq })
        assertTrue(items[0] is com.dsh.t.remote.ui.conversation.ConversationItem.SystemSummary)
        assertFalse(isConversationItemVisible(items[0]))
        assertTrue(items[1] is com.dsh.t.remote.ui.conversation.ConversationItem.UnknownEvent)
        assertTrue(isConversationItemVisible(items[1]))
    }

    @Test
    fun boundedCachedHistoryWindowLoadsThreeRoundsButCapsLongSingleRoundAndDeduplicates() {
        val latest = (800L..999L).map(::assistantEntry)
        val older = listOf(
            (700L..850L).map(::assistantEntry),
            (500L..700L).map(::assistantEntry),
            (300L..500L).map(::assistantEntry),
        )

        val bounded = boundedCachedHistoryEntries(
            latestEntries = latest,
            olderPages = older,
            minimumRounds = 3,
            maxEntries = 64,
            maxOlderPages = 2,
        )

        assertEquals(64, bounded.size)
        assertEquals(
            bounded.size,
            bounded.mapNotNull { runCatching { org.json.JSONObject(it.eventJson).getLong("seq") }.getOrNull() }
                .distinct()
                .size,
        )
        assertEquals(
            (936L..999L).toList(),
            bounded.mapNotNull { runCatching { org.json.JSONObject(it.eventJson).getLong("seq") }.getOrNull() },
        )
    }

    @Test
    fun hydratedHistoryWindowKeepsThreeRoundsPastDenseToolTail() {
        val latest = (1_000L..1_699L).map(::toolEntry)
        val olderPages = listOf(
            listOf(userEntry(900)) + (901L..999L).map(::toolEntry),
            listOf(userEntry(700)) + (701L..799L).map(::toolEntry),
            listOf(userEntry(500)) + (501L..599L).map(::toolEntry),
        )

        val hydrated = hydratedCachedHistoryEntries(latest, olderPages)
        val userSequences = hydrated.mapNotNull { entry ->
            runCatching {
                org.json.JSONObject(entry.eventJson)
                    .takeIf { it.optString("type") == "user/message" }
                    ?.getLong("seq")
            }.getOrNull()
        }

        assertTrue(hydrated.size > 640)
        assertEquals(listOf(500L, 700L, 900L), userSequences)
        assertEquals(500L, hydrated.first().serverSeqForTest())
        assertEquals(1_699L, hydrated.last().serverSeqForTest())
    }

    @Test
    fun cachedBodyReferencesIgnoreToolDetailsAndDeduplicateNarrativeBodies() {
        val narrativeBody = DshCachedTextBody(
            ref = DshDetailsRef(seq = 11L, version = 1, field = "message.content"),
            chunkCount = 2,
            totalBytes = 8,
        )
        val toolBodyRef = DshDetailsRef(seq = 12L, version = 1, field = "tool.call.arguments")
        val items = listOf(
            ConversationItem.UserMessage(
                key = "user",
                eventType = "user/message",
                seq = 11L,
                text = "preview",
                bodyParts = listOf(ConversationBodyPart("preview", narrativeBody)),
            ),
            ConversationItem.AssistantMessage(
                key = "assistant",
                eventType = "assistant/message",
                seq = 12L,
                text = "preview",
                bodyParts = listOf(ConversationBodyPart("preview", narrativeBody)),
            ),
            ConversationItem.Reasoning(
                key = "reasoning",
                eventType = "assistant/reasoning",
                seq = 13L,
                text = "thinking",
                bodyParts = listOf(ConversationBodyPart("thinking", narrativeBody)),
            ),
            ConversationItem.ToolCall(
                key = "tool",
                eventType = "tool/call",
                seq = 14L,
                toolName = "shell",
                status = "completed",
                detailRef = toolBodyRef,
            ),
        )

        assertEquals(listOf(narrativeBody), cachedBodyReferencesForHistoryItems(items))
    }

    @Test
    fun localThreeRoundBodiesNeedCurrentEpochAndEveryBodyComplete() {
        val ref = DshSessionRef(HostId("host-a"), "session-a")
        assertTrue(
            shouldRecordLocalThreeRoundBodies(
                requestedRef = ref,
                requestedLoadEpoch = 4L,
                selectedRef = ref,
                activeLoadEpoch = 4L,
                bodyCount = 2,
                completeBodyCount = 2,
            ),
        )
        assertTrue(
            shouldRecordLocalThreeRoundBodies(
                requestedRef = ref,
                requestedLoadEpoch = 4L,
                selectedRef = ref,
                activeLoadEpoch = 4L,
                bodyCount = 0,
                completeBodyCount = 0,
            ),
        )
        assertFalse(
            shouldRecordLocalThreeRoundBodies(
                requestedRef = ref,
                requestedLoadEpoch = 3L,
                selectedRef = ref,
                activeLoadEpoch = 4L,
                bodyCount = 2,
                completeBodyCount = 2,
            ),
        )
        assertFalse(
            shouldRecordLocalThreeRoundBodies(
                requestedRef = ref,
                requestedLoadEpoch = 4L,
                selectedRef = ref,
                activeLoadEpoch = 4L,
                bodyCount = 2,
                completeBodyCount = 1,
            ),
        )
    }

    @Test
    fun inlineOnlyThreeRoundWindowIsReadyWithoutBodyReferences() {
        val ref = DshSessionRef(HostId("host-a"), "session-a")
        val window = hydratedCachedHistoryEntries(
            latestEntries = listOf(inlineUserEntry(30L), assistantEntry(31L)),
            olderPages = listOf(
                listOf(inlineUserEntry(20L), assistantEntry(21L)),
                listOf(inlineUserEntry(10L), assistantEntry(11L)),
            ),
        )
        val projected = ConversationHistoryParser.parse(window)

        assertEquals(3, ConversationHistoryParser.userRoundCount(window))
        assertTrue(cachedBodyReferencesForHistoryItems(projected).isEmpty())
        assertTrue(
            shouldRecordLocalThreeRoundBodies(
                requestedRef = ref,
                requestedLoadEpoch = 4L,
                selectedRef = ref,
                activeLoadEpoch = 4L,
                bodyCount = 0,
                completeBodyCount = 0,
            ),
        )
    }

    @Test
    fun historyRefreshCoalescer_keepsOneInFlightRoundAndMergesTargetAfterCompletion() = runTest {
        val key = HistoryRefreshKey(DshSessionRef(HostId("host-a"), "session-a"), generation = 3L)
        val otherKey = HistoryRefreshKey(DshSessionRef(HostId("host-a"), "session-a"), generation = 4L)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Pair<HistoryRefreshKey, Long>>()
        val coalescer = HistoryRefreshCoalescer(this, refresh = { callbackKey, request ->
            calls += callbackKey to request.targetSeq
            if (callbackKey == key) started.complete(Unit)
            release.await()
        })

        coalescer.request(key, targetSeq = 10L)
        started.await()
        coalescer.request(key, targetSeq = 11L)
        coalescer.request(otherKey, targetSeq = 99L)
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf(10L, 11L), calls.filter { it.first == key }.map { it.second })
        assertEquals(listOf(99L), calls.filter { it.first == otherKey }.map { it.second })
        coalescer.cancelAll()
    }

    @Test
    fun historyRefreshCoalescer_restartsWhenRequestArrivesBeforeFinallyCleanup() = runTest {
        val key = HistoryRefreshKey(DshSessionRef(HostId("host-a"), "session-a"), generation = 3L)
        val idle = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val calls = mutableListOf<Long>()
        val coalescer = HistoryRefreshCoalescer(
            scope = this,
            refresh = { _, request -> calls += request.targetSeq },
            beforeIdleCleanup = {
                idle.complete(Unit)
                releaseCleanup.await()
            },
        )

        coalescer.request(key, targetSeq = 10L)
        idle.await()
        coalescer.request(key, targetSeq = 11L)
        releaseCleanup.complete(Unit)
        runCurrent()

        assertEquals(listOf(10L, 11L), calls)
        coalescer.cancelAll()
    }

    @Test
    fun historyRefreshCoalescerRetainsConsumedTargetWhenOlderPagePreemptsRepair() = runTest {
        val key = HistoryRefreshKey(DshSessionRef(HostId("host-a"), "session-a"), 3L)
        val firstRead = CompletableDeferred<Unit>()
        val paging = CompletableDeferred<Unit>()
        var currentLoad: Job? = null
        var reads = 0
        var covered = -1L
        lateinit var coalescer: HistoryRefreshCoalescer
        coalescer = HistoryRefreshCoalescer(this, refresh = { callbackKey, request ->
            currentLoad?.join()
            if (covered < request.targetSeq) {
                val repair = launch {
                    reads++
                    if (reads == 1) firstRead.await()
                    covered = request.targetSeq
                }
                currentLoad = repair
                repair.join()
                if (repair.isCancelled && currentCoroutineContext().isActive) {
                    coalescer.request(callbackKey, request.targetSeq, request.force)
                }
            }
        })
        coalescer.request(key, 10L)
        runCurrent()
        val interruptedRepair = requireNotNull(currentLoad)
        currentLoad = launch { paging.await() }
        interruptedRepair.cancel()
        runCurrent()
        assertEquals(1, reads)
        assertEquals(-1L, covered)
        paging.complete(Unit)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(10L, covered)
        coalescer.cancelAll()
    }

    @Test
    fun deduplicateCachedHistoryEntries_doesNotBuildConversationProjector() {
        val entries = listOf(
            assistantEntry(3),
            assistantEntry(1),
            assistantEntry(3),
            userEntry(2),
        )

        assertEquals(listOf(1L, 2L, 3L), deduplicateCachedHistoryEntries(entries).mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun historyTargetCoverage_requiresLocalContiguousSequenceRun() {
        assertTrue(hasContiguousHistoryTarget(listOf(assistantEntry(10), assistantEntry(11)), targetSeq = 11L))
        assertFalse(hasContiguousHistoryTarget(listOf(assistantEntry(10), assistantEntry(12)), targetSeq = 12L))
        assertTrue(
            hasContiguousHistoryTarget(
                listOf(assistantEntry(10), assistantEntry(11), assistantEntry(99)),
                targetSeq = 11L,
            ),
        )
        assertFalse(
            hasContiguousHistoryTarget(
                listOf(DshHistoryEntry(eventJson = "{\"type\":\"assistant/message\"}", viewJson = null)),
                targetSeq = -1L,
            ),
        )
    }

    @Test
    fun boundedCachedHistoryWindowKeepsAtLeastThreeUserRoundsAcrossOverlappingPages() {
        val latest = listOf(userEntry(9), assistantEntry(10))
        val older = listOf(
            listOf(userEntry(7), assistantEntry(8), userEntry(9)),
            listOf(userEntry(1), assistantEntry(2), userEntry(3), assistantEntry(4)),
        )

        val bounded = boundedCachedHistoryEntries(
            latestEntries = latest,
            olderPages = older,
            minimumRounds = 3,
            maxEntries = 32,
            maxOlderPages = 3,
        )

        assertTrue(com.dsh.t.remote.ui.conversation.ConversationHistoryParser.userRoundCount(bounded) >= 3)
        assertEquals(
            listOf(1L, 2L, 3L, 4L, 7L, 8L, 9L, 10L),
            bounded.mapNotNull { runCatching { org.json.JSONObject(it.eventJson).getLong("seq") }.getOrNull() },
        )
    }

    @Test
    fun boundedCachedHistoryWindowKeepsLegacyRoundsAndUnknownEntriesSafe() {
        val malformed = DshHistoryEntry("not-json", "legacy-view")
        val olderCopy = DshHistoryEntry(
            eventJson = "{\"seq\":10,\"type\":\"user/message\",\"data\":{\"content\":\"older-copy\"}}",
            viewJson = null,
        )
        val bounded = boundedCachedHistoryEntries(
            latestEntries = listOf(
                DshHistoryEntry("{\"seq\":10,\"type\":\"message/user\"}", null),
                assistantEntry(11),
            ),
            olderPages = listOf(
                listOf(
                    DshHistoryEntry("{\"seq\":8,\"type\":\"client/user-message\"}", null),
                    malformed,
                    olderCopy,
                ),
                listOf(userEntry(1)),
            ),
            minimumRounds = 3,
            maxEntries = 8,
            maxOlderPages = 3,
        )

        assertEquals(listOf(1L, 8L, 10L, 11L), bounded.mapNotNull { it.serverSeqForTest() })
        assertTrue(bounded.contains(malformed))
        assertTrue(bounded.single { it.serverSeqForTest() == 10L }.eventJson.contains("older-copy"))
    }

    @Test
    fun cachedHistoryRoundMetadataMatchesParserTypeFallback() {
        val latest = listOf(DshHistoryEntry("""{"seq":3,"type":23,"kind":"user/message"}""", null))
        val bounded = boundedCachedHistoryEntries(
            latestEntries = latest,
            olderPages = listOf(listOf(userEntry(2)), listOf(userEntry(1)), listOf(userEntry(0))),
        )
        assertEquals(listOf(1L, 2L, 3L), bounded.mapNotNull { it.serverSeqForTest() })
        assertEquals(3, com.dsh.t.remote.ui.conversation.ConversationHistoryParser.userRoundCount(bounded))
    }

    @Test
    fun hydrationReplacesAnOlderPreviewToolFromTheAlreadyLoadedTail() {
        val originalTool = DshHistoryEntry(
            """{"seq":1,"type":"tool/call","data":{"callId":"one","name":"luna_quick","detailRef":{"seq":1,"version":2,"field":"tool.call.arguments","historyEpoch":"current-epoch"}}}""",
            null,
        )
        val stalePreviewTool = DshHistoryEntry(
            """{"seq":1,"type":"tool/call","data":{"callId":"one","name":"luna_quick","detailRef":{"seq":1}}}""",
            null,
        )
        val latest = listOf(originalTool, userEntry(2), assistantEntry(3), userEntry(4), assistantEntry(5), userEntry(6), assistantEntry(7))
        val hydrated = hydratedCachedHistoryEntries(latest, emptyList())
        val accumulator = com.dsh.t.remote.ui.conversation.ConversationHistoryAccumulator().apply {
            append(hydrated)
            // This is the production first-frame replacement order: full local window first,
            // then any already-visible entries, including old compact cache representations.
            append(listOf(stalePreviewTool))
        }
        val tool = accumulator.items().filterIsInstance<ConversationItem.ToolCall>().single()
        assertEquals(DshDetailsRef(1, 2, "tool.call.arguments", "current-epoch"), tool.detailRef)
        assertEquals((1L..7L).toList(), accumulator.historyEntries().mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun hydratedHistoryWindowDoesNotCountInjectedUserMessagesAsRounds() {
        val hydrated = hydratedCachedHistoryEntries(
            latestEntries = listOf(
                sourcedUserEntry(8L, "USER", "body.message"),
                sourcedUserEntry(9L, "agent-instructions", "data.message"),
                sourcedUserEntry(10L, "plugin", "message"),
                sourcedUserEntry(11L, "skill-catalog", "source"),
            ),
            olderPages = listOf(
                listOf(sourcedUserEntry(6L, "user", "data.message"), assistantEntry(7L)),
                listOf(sourcedUserEntry(5L, "user", "data.source")),
            ),
        )

        assertEquals((5L..11L).toList(), hydrated.mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun hydratedHistoryWindowKeepsInjectedEventsBetweenThreeRealUserRounds() {
        val hydrated = hydratedCachedHistoryEntries(
            latestEntries = listOf(
                sourcedUserEntry(1L, "user", "body.message"),
                sourcedUserEntry(2L, "plugin", "data.message"),
                sourcedUserEntry(3L, "UsEr", "source"),
                sourcedUserEntry(4L, "skill-catalog", "data.source"),
                sourcedUserEntry(5L, "USER", "message"),
                sourcedUserEntry(6L, "agent-instructions", "body.message"),
                sourcedUserEntry(7L, "", "data.message"),
            ),
            olderPages = listOf(listOf(sourcedUserEntry(0L, "user", "data.message"))),
        )

        assertEquals((1L..7L).toList(), hydrated.mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun hydratedHistoryWindowKeepsLegacyUserEventsWithoutSourceAsRounds() {
        val hydrated = hydratedCachedHistoryEntries(
            latestEntries = listOf(userEntry(1L), userEntry(2L), userEntry(3L)),
            olderPages = listOf(listOf(userEntry(0L))),
        )

        assertEquals(listOf(1L, 2L, 3L), hydrated.mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun hydratedHistoryWindowDoesNotCountUnknownOrEmptySourceKinds() {
        val hydrated = hydratedCachedHistoryEntries(
            latestEntries = listOf(
                sourcedUserEntry(2L, "unknown-kind", "data.message"),
                sourcedUserEntry(3L, "", "data.message"),
                sourcedUserEntry(4L, "user", "data.message"),
            ),
            olderPages = listOf(
                listOf(sourcedUserEntry(1L, "user", "data.message")),
                listOf(sourcedUserEntry(0L, "user", "data.message")),
            ),
        )

        assertEquals((0L..4L).toList(), hydrated.mapNotNull { it.serverSeqForTest() })
    }

    @Test
    fun cachedHistoryPreviewDecodesTheFixedSizeLatestSegmentWithoutOlderPages() {
        val preview = decodeCachedHistoryEntries(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                entriesJson =
                    """[{"event":"{\"seq\":899,\"type\":\"assistant/message\",\"data\":{\"content\":\"older\"}}","view":null},{"event":"{\"seq\":900,\"type\":\"assistant/message\",\"data\":{\"content\":\"tail\"}}","view":null}]""",
            ),
            tailLimit = 1,
        )

        assertEquals(1, preview.size)
        assertTrue(preview.single().eventJson.contains("\"seq\":900"))
    }

    private fun userEntry(seq: Long) = DshHistoryEntry(
        eventJson = "{\"seq\":$seq,\"type\":\"user/message\"}",
        viewJson = null,
    )

    private fun sourcedUserEntry(seq: Long, sourceKind: String, envelope: String): DshHistoryEntry {
        val source = "\"source\":{\"kind\":\"$sourceKind\"}"
        val eventJson = when (envelope) {
            "body.message" -> """{"seq":$seq,"type":"user/message","body":{"message":{$source}}}"""
            "data.message" -> """{"seq":$seq,"type":"user/message","data":{"message":{$source}}}"""
            "data.source" -> """{"seq":$seq,"type":"user/message","data":{$source}}"""
            "message" -> """{"seq":$seq,"type":"user/message","message":{$source}}"""
            "source" -> """{"seq":$seq,"type":"user/message",$source}"""
            else -> error("unknown source envelope: $envelope")
        }
        return DshHistoryEntry(eventJson = eventJson, viewJson = null)
    }

    private fun inlineUserEntry(seq: Long) = DshHistoryEntry(
        eventJson = "{\"seq\":$seq,\"type\":\"user/message\",\"data\":{\"content\":\"prompt-$seq\"}}",
        viewJson = null,
    )

    private fun assistantEntry(seq: Long) = DshHistoryEntry(
        eventJson = "{\"seq\":$seq,\"type\":\"assistant/message\",\"data\":{\"content\":\"message-$seq\"}}",
        viewJson = null,
    )

    private fun toolEntry(seq: Long) = DshHistoryEntry(
        eventJson = "{\"seq\":$seq,\"type\":\"tool/result\",\"data\":{\"content\":\"tool-$seq\"}}",
        viewJson = null,
    )

    private fun DshHistoryEntry.serverSeqForTest(): Long? = runCatching { org.json.JSONObject(eventJson).getLong("seq") }.getOrNull()

    @Test
    fun projectedUiStatesIgnoreUnrelatedHighFrequencyChanges() {
        val base = DshHomeUiState(searchQuery = "before")
        val conversationChanged = base.copy(
            conversation = listOf(
                ConversationItem.UserMessage(
                    key = "message-1",
                    eventType = "user/message",
                    seq = 1L,
                    text = "hello",
                ),
            ),
        )
        val searchChanged = base.copy(searchQuery = "after")

        assertEquals(base.toSessionTreeUiState(), conversationChanged.toSessionTreeUiState())
        assertEquals(base.toConversationUiState(), searchChanged.toConversationUiState())
        assertEquals(base.toTerminalSummaryUiState(), conversationChanged.toTerminalSummaryUiState())
    }

    @Test
    fun conversationProjectionExposesOnlyTheApprovalCurrentlyBeingSent() {
        val sending = HostRpcRef(HostId("host-a"), "approval-1")
        val state = DshHomeUiState(respondingInteractionRefs = setOf(sending))

        assertEquals(setOf(sending), state.toConversationUiState().respondingInteractionRefs)
    }

    @Test
    fun hostResolutionClearsOnlyTheMatchingInteractionSpinner() {
        val host = HostId("host-a")
        val resolved = HostRpcRef(host, "resolved")
        val active = HostRpcRef(host, "active")
        val pending = PendingInteraction(
            ref = active,
            session = DshSessionRef(host, "session"),
            kind = PendingInteractionKind.QUESTION,
            title = "Question",
            detail = null,
            payloadJson = "{}",
        )

        assertEquals(
            setOf(active),
            reconcileRespondingInteractionRefs(setOf(resolved, active), listOf(pending)),
        )
    }

    @Test
    fun approvalOfflineFeedbackNamesTheHostAndNeverClaimsItWasSent() {
        assertEquals(
            "Remote Linux 正在重连，操作尚未发送，请稍后重试",
            interactionResponseUnavailableMessage("Remote Linux", HostConnectionPhase.RECONNECTING),
        )
        assertEquals(
            "Remote Linux 当前离线，操作尚未发送，请先重连",
            interactionResponseUnavailableMessage("Remote Linux", HostConnectionPhase.ERROR),
        )
        assertEquals(null, interactionResponseUnavailableMessage("Remote Linux", HostConnectionPhase.ONLINE))
    }

    @Test
    fun toolFileTargetIsDisplayedRelativeToTheCurrentWorkspace() {
        assertEquals(
            "components/uart/collector.c",
            compactToolTarget(
                "/home/user/Desktop/project/components/uart/collector.c",
                "/home/user/Desktop/project",
            ),
        )
        assertEquals("needle", compactToolTarget("needle", "/home/user/Desktop/project"))
    }

    @Test
    fun delayedDraftRestoreDoesNotOverwriteTypingStartedDuringLoad() {
        assertEquals(
            "new typing",
            restoredDraftText(
                currentText = "new typing",
                cachedText = "old cached draft",
                requestedAtRevision = 4L,
                currentRevision = 5L,
            ),
        )
        assertEquals(
            "old cached draft",
            restoredDraftText(
                currentText = "",
                cachedText = "old cached draft",
                requestedAtRevision = 4L,
                currentRevision = 4L,
            ),
        )
    }

    @Test
    fun terminalExpansion_togglesOneHostWithoutChangingOthers() {
        assertEquals(setOf(1L, 2L), toggleTerminalHostExpansion(setOf(1L), 2L))
        assertEquals(setOf(2L), toggleTerminalHostExpansion(setOf(1L, 2L), 1L))
    }

    @Test
    fun terminalExpansion_removesHostsThatNoLongerHaveAReattachablePty() {
        assertEquals(setOf(2L), reconcileTerminalHostExpansion(setOf(1L, 2L), setOf(2L, 3L)))
    }

    @Test
    fun modelChange_usesTargetDefaultInsteadOfCarryingEffortAcrossProviders() {
        val current = DshModelSelection("openai-codex", "gpt-5.6", "high")
        val target = DshModelOption(
            provider = "deepseek",
            providerName = "DeepSeek",
            model = "deepseek-chat",
            modelName = "DeepSeek Chat",
            reasoningEfforts = listOf("off", "high"),
            defaultReasoningEffort = "off",
        )

        assertEquals(
            DshModelSelection("deepseek", "deepseek-chat", "off"),
            selectionForModelChange(current, target),
        )
    }

    @Test
    fun modelChange_preservesExplicitEffortOnlyForSameRoute() {
        val current = DshModelSelection("openai-codex", "gpt-5.6", "high")
        val target = DshModelOption(
            provider = "openai-codex",
            providerName = "OpenAI Codex",
            model = "gpt-5.6",
            modelName = "GPT-5.6",
            reasoningEfforts = listOf("medium", "high"),
            defaultReasoningEffort = "medium",
        )

        assertEquals(current, selectionForModelChange(current, target))
    }

    @Test
    fun modelChange_updatesOnlyAfterServerConfirmsTheRequestedRoute() {
        val requested = DshModelSelection("deepseek", "deepseek-chat", "off")

        assertTrue(isConfirmedModelSelection(requested, requested))
        assertFalse(
            isConfirmedModelSelection(
                requested,
                DshModelSelection("openai-codex", "gpt-5.6", "high"),
            ),
        )
    }

    @Test
    fun newSessionShowsHostDefaultModelBeforeSessionModelsReturns() {
        val runtime = NativeHostRuntimeSnapshot(
            hostId = HostId("remote"),
            description = DshHostDescription(
                version = "test",
                cwd = "/workspace",
                provider = "deepseek",
                model = "deepseek-chat",
                attachedSessions = 0,
                home = "/home/user",
                canOpenPath = true,
            ),
        )

        assertEquals(
            DshModelSelection("deepseek", "deepseek-chat", null),
            runtime.defaultModelSelection(),
        )
    }

    @Test
    fun existingSessionShowsProjectedModelBeforeSessionModelsReturns() {
        val summary = DshSessionSummary(
            ref = DshSessionRef(HostId("remote"), "session-1"),
            updatedAt = 1L,
            running = false,
            blank = false,
            parentSessionId = null,
            origin = null,
            cwd = "/workspace",
            agentPreset = "standard",
            rawJson = """{"sessionId":"session-1","projections":{"values":{"contextTimeline":{"provider":"deepseek-official","model":"deepseek-v4-flash"}}}}""",
        )

        assertEquals(
            DshModelSelection("deepseek-official", "deepseek-v4-flash", null),
            summary.projectedModelSelection(),
        )
    }

    @Test
    fun untouchedBlankSessionDoesNotRequestMeaninglessHistory() {
        assertFalse(shouldLoadInitialSessionHistory(blank = true, hasRetainedHistory = false))
        assertTrue(shouldLoadInitialSessionHistory(blank = true, hasRetainedHistory = true))
        assertTrue(shouldLoadInitialSessionHistory(blank = false, hasRetainedHistory = false))
    }

    @Test
    fun authoritativeReconnectRunsBlankCleanupEvenWhenCachedDirectoryIsUnchanged() {
        assertTrue(
            shouldScheduleAuthoritativeBlankCleanup(
                dataChanged = false,
                lastProcessedGeneration = null,
                currentGeneration = 7L,
            ),
        )
        assertFalse(
            shouldScheduleAuthoritativeBlankCleanup(
                dataChanged = false,
                lastProcessedGeneration = 7L,
                currentGeneration = 7L,
            ),
        )
        assertTrue(
            shouldScheduleAuthoritativeBlankCleanup(
                dataChanged = true,
                lastProcessedGeneration = 7L,
                currentGeneration = 7L,
            ),
        )
    }

    @Test
    fun renderEntry_readsNestedDataForKnownMessageEvents() {
        val rendered = ConversationHistoryParser.parse(
            listOf(
                DshHistoryEntry(
                    eventJson = """{"type":"assistant/message","data":{"content":"ANDROID_NATIVE_OK"}}""",
                    viewJson = null,
                ),
            ),
        ).single() as ConversationItem.AssistantMessage

        assertEquals("ANDROID_NATIVE_OK", rendered.text)
    }

    @Test
    fun renderEntry_doesNotExposeUnknownEventPayload() {
        val rendered = ConversationHistoryParser.parse(
            listOf(
                DshHistoryEntry(
                    eventJson = """{"type":"plugin/private-event","data":{"content":"secret payload"}}""",
                    viewJson = null,
                ),
            ),
        ).single() as ConversationItem.UnknownEvent

        assertEquals("Unsupported event", rendered.summary)
    }

    @Test
    fun sessionProjection_readsPlanContextAndStatsFromHostValues() {
        val projection = parseSessionProjection(
            """{"values":{"plan":{"active":false,"pending":true},"permissions":{"options":[{"value":"read-only","name":"read-only"},{"value":"workspace-write","name":"workspace-write"},{"value":"danger-full-access","name":"danger-full-access"}],"currentValue":"read-only"},"contextPressure":{"pressureTokens":32000,"projectedTokens":35000,"contextWindow":128000},"sessionStats":{"turns":6,"steps":10,"llmMs":50400,"toolMs":2000},"todos":[{"content":"Inspect logs","status":"completed"},{"content":"Fix Android UI","status":"in_progress"},{"content":"Run device tests","status":"pending"}]}}""",
        )

        assertTrue(projection.plan.available)
        assertFalse(projection.plan.active)
        assertTrue(projection.plan.pending)
        assertTrue(projection.plan.effectiveActive)
        assertEquals(32_000L, projection.contextPressure?.pressureTokens)
        assertEquals(128_000L, projection.contextPressure?.contextWindow)
        assertEquals(6L, projection.sessionStats?.turns)
        assertEquals(10L, projection.sessionStats?.steps)
        assertEquals("read-only", projection.permissionPreset)
        assertEquals(
            listOf("read-only", "workspace-write", "danger-full-access"),
            projection.permissionOptions,
        )
        assertEquals(
            listOf("COMPLETED", "IN_PROGRESS", "PENDING"),
            projection.todos.map { it.status.name },
        )
        assertEquals("Fix Android UI", projection.todos[1].content)
    }

    @Test
    fun sessionProjection_keepsAbsentCapabilitiesUnavailable() {
        val projection = parseSessionProjection("""{"values":{"imageLimits":{}}}""")

        assertFalse(projection.plan.available)
        assertFalse(projection.plan.effectiveActive)
        assertEquals(null, projection.contextPressure)
        assertEquals(null, projection.sessionStats)
    }

    @Test
    fun sessionProjection_reducesTodoEventsInServerOrder() {
        val withTodos = reduceSessionProjection(
            SessionProjectionUi(),
            DshHistoryEntry(
                eventJson = """{"seq":10,"type":"todo/write","data":{"todos":[{"content":"Inspect logs","status":"completed"},{"content":"Fix live projection","status":"in_progress"},{"content":"Run device tests","status":"pending"}]}}""",
                viewJson = null,
            ),
        )

        assertEquals(
            listOf("COMPLETED", "IN_PROGRESS", "PENDING"),
            withTodos.todos.map { it.status.name },
        )
        assertEquals("Fix live projection", withTodos.todos[1].content)

        val cleared = reduceSessionProjection(
            withTodos,
            DshHistoryEntry(
                eventJson = """{"seq":11,"type":"turn/start","data":{"turn":2}}""",
                viewJson = null,
            ),
        )

        assertTrue(cleared.todos.isEmpty())
    }

    @Test
    fun sessionProjection_reducesPermissionConfirmationInServerOrder() {
        val projection = reduceSessionProjection(
            SessionProjectionUi(permissionPreset = "workspace-write"),
            DshHistoryEntry(
                eventJson = """{"seq":12,"type":"permission/preset","data":{"preset":"read-only"}}""",
                viewJson = null,
            ),
        )

        assertEquals("read-only", projection.permissionPreset)
    }

    @Test
    fun sessionProjection_tracksOnlyTheAuthoritativeOpenTurn() {
        val started = reduceSessionProjection(
            SessionProjectionUi(),
            DshHistoryEntry(
                eventJson = """{"seq":11,"time":1700000000123,"type":"turn/start","data":{"turn":2}}""",
                viewJson = null,
            ),
        )

        assertEquals(DshRunningTurnUi(turn = 2L, startedAtMillis = 1_700_000_000_123L), started.runningTurn)

        val unrelatedEnd = reduceSessionProjection(
            started,
            DshHistoryEntry(
                eventJson = """{"seq":12,"time":1700000000223,"type":"turn/end","data":{"turn":1}}""",
                viewJson = null,
            ),
        )
        assertEquals(started.runningTurn, unrelatedEnd.runningTurn)

        val ended = reduceSessionProjection(
            unrelatedEnd,
            DshHistoryEntry(
                eventJson = """{"seq":13,"time":1700000000323,"type":"turn/end","data":{"turn":2}}""",
                viewJson = null,
            ),
        )
        assertEquals(null, ended.runningTurn)
    }

    @Test
    fun historyRebuildRestoresRunningTurnWithoutReplayingOtherProjections() {
        val base = SessionProjectionUi(
            todos = listOf(
                com.dsh.t.remote.ui.conversation.ConversationTodoItem(
                    content = "Keep current projection",
                    status = com.dsh.t.remote.ui.conversation.ConversationTodoStatus.IN_PROGRESS,
                ),
            ),
        )
        val restored = base.withRunningTurnFrom(
            listOf(
                DshHistoryEntry(
                    eventJson = """{"seq":21,"time":1700000000123,"type":"turn/start","data":{"turn":3}}""",
                    viewJson = null,
                ),
            ),
        )

        assertEquals(base.todos, restored.todos)
        assertEquals(DshRunningTurnUi(turn = 3L, startedAtMillis = 1_700_000_000_123L), restored.runningTurn)
    }

    @Test
    fun visualDraftSendRequiresCurrentSupportedPolicyFingerprint() {
        val ref = DshSessionRef(HostId("host-a"), "session-a")
        val generation = 7L
        val limits = DshImageLimitsUi(
            maxImageBytes = 1_024,
            maxImagesPerMessage = 2,
            maxMessageImageBytes = 2_048,
            maxImagePixels = 10_000,
            maxImageDimension = 100,
            mediaTypes = setOf("image/png"),
        )
        val policy = DshImageIntakeUi(
            mode = "auto-fit",
            modelAcceptsImages = true,
            acceptedMediaTypes = setOf("image/png"),
            sourceMaxMessageBytes = 4_096,
            sourceMaxDimension = 1_000,
            target = limits,
            policyFingerprint = "current-policy",
        )
        val image = PendingImageUi(
            reference = "encrypted-ref",
            mediaType = "image/png",
            name = null,
            bytes = byteArrayOf(1, 2, 3),
            width = 10,
            height = 10,
            policyFingerprint = "current-policy",
        )
        val ready = DshHomeUiState(
            selectedSession = ref,
            runtimes = mapOf(ref.hostId to NativeHostRuntimeSnapshot(ref.hostId, generation = generation)),
            pendingImages = listOf(image),
            imageIntake = policy,
            imageIntakeStatus = DshImageIntakeStatus.SUPPORTED,
            imageIntakeGeneration = generation,
        )

        assertEquals(null, ready.validatePendingVisualImagesForSend())
        assertTrue(ready.copy(imageIntakeStatus = DshImageIntakeStatus.LOADING).validatePendingVisualImagesForSend() != null)
        assertTrue(
            ready.copy(pendingImages = listOf(image.copy(policyFingerprint = "old-policy")))
                .validatePendingVisualImagesForSend() != null,
        )
        assertTrue(
            ready.copy(imageIntakeGeneration = generation - 1)
                .validatePendingVisualImagesForSend() != null,
        )
        assertTrue(
            ready.copy(
                imageIntake = null,
                imageIntakeStatus = DshImageIntakeStatus.LEGACY,
                imageIntakeGeneration = generation,
                imageLimits = limits.copy(mediaTypes = emptySet()),
                pendingImages = listOf(image.copy(policyFingerprint = null)),
            ).validatePendingVisualImagesForSend() != null,
        )
    }
}
