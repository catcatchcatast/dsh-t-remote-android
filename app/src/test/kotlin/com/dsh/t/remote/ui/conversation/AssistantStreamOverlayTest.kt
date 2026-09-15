package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshAssistantStreamChunk
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshAssistantStreamOutcome
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AssistantStreamOverlayTest {
    @Test
    fun liveTextIsVisibleBeforeSettlementWithoutDurableHistoryOrCursorSideEffects() {
        val overlay = startedOverlay()
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.Chunk(
                    revision = 2,
                    attemptId = ATTEMPT,
                    index = 0,
                    time = 100,
                    chunk = DshAssistantStreamChunk.Text(blockIndex = 0, text = "live answer"),
                ),
            ),
        )
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.Chunk(
                    revision = 3,
                    attemptId = ATTEMPT,
                    index = 1,
                    time = 101,
                    chunk = DshAssistantStreamChunk.Reasoning(blockIndex = 0, text = "thinking"),
                ),
            ),
        )
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.Chunk(
                    revision = 4,
                    attemptId = ATTEMPT,
                    index = 2,
                    time = 102,
                    chunk = DshAssistantStreamChunk.ToolSummary(toolName = "read", summary = "Reading file"),
                ),
            ),
        )

        val items = overlay.visibleItems()
        assertEquals("live answer", items.filterIsInstance<ConversationItem.AssistantMessage>().single().text)
        assertEquals("thinking", items.filterIsInstance<ConversationItem.Reasoning>().single().text)
        val tool = items.filterIsInstance<ConversationItem.ToolCall>().single()
        assertEquals("read", tool.toolName)
        assertEquals("Reading file", tool.summary)
        assertNull(tool.detail)
        assertTrue(items.all { it.seq == null })

        // The overlay intentionally feeds the parser from a local list. The normal durable
        // accumulator, its server watermark, and all callers that route notifications stay empty.
        val durable = ConversationHistoryAccumulator()
        assertTrue(durable.historyEntries().isEmpty())
        assertNull(durable.lastSeq())
        assertEquals(items, overlay.mergeInto(durable.items()))
    }

    @Test
    fun endBeforeDurableSettlementKeepsOverlayThenReplacesItAtDurablePosition() {
        val overlay = startedOverlayWithText()
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.End(
                    revision = 3,
                    attemptId = ATTEMPT,
                    index = 1,
                    outcome = DshAssistantStreamOutcome.Committed("assistant/message", SETTLEMENT_SEQ),
                ),
            ),
        )
        assertTrue(overlay.hasVisibleAttempt)

        val durableEntry = settlementEntry()
        val durableItems = ConversationHistoryParser.parse(listOf(durableEntry))
        assertTrue(overlay.acceptDurable(durableEntry))
        assertFalse(overlay.hasVisibleAttempt)
        val merged = overlay.mergeInto(durableItems)

        assertEquals(1, merged.filterIsInstance<ConversationItem.AssistantMessage>().size)
        assertEquals("durable answer", merged.filterIsInstance<ConversationItem.AssistantMessage>().single().text)
        assertEquals(SETTLEMENT_SEQ, merged.single().seq)
    }

    @Test
    fun durableSettlementBeforeEndIsHiddenUntilEndThenReleasedWithoutDuplicate() {
        val overlay = startedOverlayWithText()
        val durableEntry = settlementEntry()
        val durableItems = ConversationHistoryParser.parse(listOf(durableEntry))

        assertTrue(overlay.acceptDurable(durableEntry))
        val staged = overlay.mergeInto(durableItems)
        assertEquals(1, staged.filterIsInstance<ConversationItem.AssistantMessage>().size)
        assertEquals("live answer", staged.filterIsInstance<ConversationItem.AssistantMessage>().single().text)
        assertTrue(overlay.hasVisibleAttempt)

        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.End(
                    revision = 3,
                    attemptId = ATTEMPT,
                    index = 1,
                    outcome = DshAssistantStreamOutcome.Committed("assistant/message", SETTLEMENT_SEQ),
                ),
            ),
        )
        assertFalse(overlay.hasVisibleAttempt)
        val released = overlay.mergeInto(durableItems)
        assertEquals(1, released.filterIsInstance<ConversationItem.AssistantMessage>().size)
        assertEquals("durable answer", released.filterIsInstance<ConversationItem.AssistantMessage>().single().text)
    }

    @Test
    fun assistantAttemptSettlementClearsTemporaryTextWithoutInventingMessage() {
        val overlay = startedOverlayWithText()
        val durableEntry = attemptSettlementEntry()
        val durableItems = ConversationHistoryParser.parse(listOf(durableEntry))

        assertTrue(overlay.acceptDurable(durableEntry))
        assertEquals("live answer", overlay.mergeInto(durableItems).filterIsInstance<ConversationItem.AssistantMessage>().single().text)
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.End(
                    revision = 3,
                    attemptId = ATTEMPT,
                    index = 1,
                    outcome = DshAssistantStreamOutcome.Committed("assistant/attempt", SETTLEMENT_SEQ),
                ),
            ),
        )

        assertFalse(overlay.hasVisibleAttempt)
        assertTrue(durableItems.isEmpty())
        assertTrue(overlay.mergeInto(durableItems).isEmpty())
    }

    @Test
    fun abandonedAttemptAndGenerationOrEpochSwitchClearTransientPresentation() {
        val overlay = startedOverlayWithText()
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.End(
                    revision = 3,
                    attemptId = ATTEMPT,
                    index = 1,
                    outcome = DshAssistantStreamOutcome.Abandoned,
                ),
            ),
        )
        assertFalse(overlay.hasVisibleAttempt)
        assertTrue(overlay.visibleItems().isEmpty())

        val ref = DshSessionRef(HostId("host"), "session")
        val slot = AssistantStreamPresentationSlot()
        val first = AssistantStreamPresentationKey(ref, generation = 7, historyEpoch = "epoch-a")
        val firstOverlay = slot.install(first)
        firstOverlay.replaceBaseline(DshAssistantStreamBaseline(revision = 0))
        assertTrue(
            firstOverlay.acceptFrame(
                DshAssistantStreamFrame.Start(1, ATTEMPT, startedAfterSeq = 5, turn = TURN, step = STEP),
            ),
        )
        val replacement = AssistantStreamPresentationKey(ref, generation = 8, historyEpoch = "epoch-b")
        assertTrue(slot.install(replacement).visibleItems().isEmpty())
        assertNull(slot.current(first))
        assertTrue(slot.current(replacement)?.visibleItems()?.isEmpty() == true)
    }

    private fun startedOverlay(): AssistantStreamOverlay = AssistantStreamOverlay().also { overlay ->
        overlay.replaceBaseline(DshAssistantStreamBaseline(revision = 0))
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.Start(
                    revision = 1,
                    attemptId = ATTEMPT,
                    startedAfterSeq = 10,
                    turn = TURN,
                    step = STEP,
                ),
            ),
        )
    }

    private fun startedOverlayWithText(): AssistantStreamOverlay = startedOverlay().also { overlay ->
        assertTrue(
            overlay.acceptFrame(
                DshAssistantStreamFrame.Chunk(
                    revision = 2,
                    attemptId = ATTEMPT,
                    index = 0,
                    time = 100,
                    chunk = DshAssistantStreamChunk.Text(blockIndex = 0, text = "live answer"),
                ),
            ),
        )
    }

    private fun settlementEntry(): DshHistoryEntry = DshHistoryEntry(
        eventJson = """{"seq":$SETTLEMENT_SEQ,"type":"assistant/message","surfaceOp":"append","data":{"turn":$TURN,"step":$STEP,"message":{"content":[{"type":"text","text":"durable answer"}]}}}""",
        viewJson = null,
    )

    private fun attemptSettlementEntry(): DshHistoryEntry = DshHistoryEntry(
        eventJson = """{"seq":$SETTLEMENT_SEQ,"type":"assistant/attempt","data":{"turn":$TURN,"step":$STEP}}""",
        viewJson = null,
    )

    private companion object {
        const val ATTEMPT = "attempt-1"
        const val TURN = 3L
        const val STEP = 1L
        const val SETTLEMENT_SEQ = 12L
    }
}
