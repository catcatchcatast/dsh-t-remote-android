package com.labteto.dshmobile.ui.screens.main

import com.labteto.dshmobile.connection.WorkStepDisplay
import com.labteto.dshmobile.core.session.AssistantMessageNode
import com.labteto.dshmobile.core.session.ChatBlock
import com.labteto.dshmobile.core.session.ToolCallNode
import com.labteto.dshmobile.core.session.ToolResultNode
import com.labteto.dshmobile.core.session.TurnStartNode
import com.labteto.dshmobile.core.session.UserMessageNode
import com.labteto.dshmobile.testing.assertEquals
import com.labteto.dshmobile.testing.assertFalse
import com.labteto.dshmobile.testing.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test

class WorkScrollBoxTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun userMsg(seq: Long, text: String) = TranscriptRow.Message(
        UserMessageNode(seq = seq, messageId = "u$seq", blocks = listOf(ChatBlock("text", text)), sourceKind = "user"),
    )

    private fun assistantText(seq: Long, text: String) = TranscriptRow.Message(
        AssistantMessageNode(seq = seq, messageId = "a$seq", turn = 1, step = 1, blocks = listOf(ChatBlock("text", text))),
    )

    private fun reasoningOnly(seq: Long) = TranscriptRow.Message(
        AssistantMessageNode(seq = seq, messageId = "r$seq", turn = 1, step = 1, blocks = listOf(ChatBlock("reasoning", "thinking..."))),
    )

    private fun singleTool(seq: Long) = TranscriptRow.Tools(
        calls = listOf(ToolCallNode(seq = seq, callId = "c$seq", name = "bash", arguments = """{"command":"ls"}""", turn = 1, step = 1)),
        grouped = false,
    )

    private fun a2uiRow(seq: Long, id: String = "s1") = TranscriptRow.A2ui(
        payload = A2uiSurfacePayload(
            key = "inline-$id-$seq",
            seq = seq,
            callId = "call-$id",
            turn = 1,
            title = "Interactive Card",
            placement = A2uiPlacement.Inline,
            surfaceIds = listOf(id),
            messages = JsonArray(emptyList()),
        ),
        autoExpand = true,
    )

    @Test
    fun `coalesces two or more consecutive work rows between text outputs into one WorkWindow`() {
        val input = listOf(
            userMsg(1, "run checks"),
            reasoningOnly(2),
            singleTool(3),
            singleTool(4),
            assistantText(5, "first summary"),
            singleTool(6),
            singleTool(7),
            assistantText(8, "final answer"),
        )
        val out = coalesceWorkWindows(input)
        assertEquals(5, out.size)
        assertTrue(out[0] is TranscriptRow.Message)
        assertTrue(out[1] is TranscriptRow.WorkWindow)
        assertEquals(3, (out[1] as TranscriptRow.WorkWindow).rows.size)
        assertTrue(out[2] is TranscriptRow.Message)
        assertTrue(out[3] is TranscriptRow.WorkWindow)
        assertEquals(2, (out[3] as TranscriptRow.WorkWindow).rows.size)
        assertTrue(out[4] is TranscriptRow.Message)
    }

    @Test
    fun `leaves a single isolated work row unwrapped`() {
        val input = listOf(
            userMsg(1, "check"),
            singleTool(2),
            assistantText(3, "done"),
        )
        val out = coalesceWorkWindows(input)
        assertEquals(3, out.size)
        assertTrue(out[1] is TranscriptRow.Tools)
    }

    @Test
    fun `never absorbs A2UI rows and splits work windows cleanly around them`() {
        val input = listOf(
            userMsg(1, "show dashboard"),
            singleTool(2),
            singleTool(3),
            a2uiRow(4, "dash"),
            singleTool(5),
            singleTool(6),
            assistantText(7, "ready"),
        )
        val out = coalesceWorkWindows(input)
        assertEquals(5, out.size)
        assertTrue(out[1] is TranscriptRow.WorkWindow)
        assertEquals(2, (out[1] as TranscriptRow.WorkWindow).rows.size)
        assertTrue("A2UI row must remain top-level and untouched", out[2] is TranscriptRow.A2ui)
        assertTrue(out[3] is TranscriptRow.WorkWindow)
        assertEquals(2, (out[3] as TranscriptRow.WorkWindow).rows.size)
        assertFalse(isWorkWindowMember(out[2]))
    }

    @Test
    fun `full transcriptRows pipeline keeps inline A2UI top-level in Verbose mode and live Detailed turns`() {
        val meta = json.parseToJsonElement(
            """{"kind":"dsh-a2ui","version":1,"title":"Decision Card","placement":"inline","surfaceIds":["s1"],"messages":[{"beginRendering":{"surfaceId":"s1","root":"root"}}]}""",
        ) as JsonObject
        val nodes = listOf(
            TurnStartNode(seq = 1, turn = 1),
            UserMessageNode(seq = 2, messageId = "u1", blocks = listOf(ChatBlock("text", "inspect")), sourceKind = "user"),
            ToolCallNode(seq = 3, callId = "c1", name = "bash", arguments = "{}", turn = 1, step = 1),
            ToolResultNode(seq = 4, callId = "c1", content = JsonPrimitive("ok"), isError = false, turn = 1, step = 1),
            ToolCallNode(seq = 5, callId = "c2", name = "a2ui_render", arguments = "{}", turn = 1, step = 2),
            ToolResultNode(seq = 6, callId = "c2", content = JsonPrimitive("rendered"), isError = false, turn = 1, step = 2, meta = meta),
            ToolCallNode(seq = 7, callId = "c3", name = "bash", arguments = "{}", turn = 1, step = 3),
            ToolResultNode(seq = 8, callId = "c3", content = JsonPrimitive("ok"), isError = false, turn = 1, step = 3),
            ToolCallNode(seq = 9, callId = "c4", name = "bash", arguments = "{}", turn = 1, step = 4),
            ToolResultNode(seq = 10, callId = "c4", content = JsonPrimitive("ok"), isError = false, turn = 1, step = 4),
            AssistantMessageNode(seq = 11, messageId = "a1", turn = 1, step = 5, blocks = listOf(ChatBlock("text", "done"))),
        )
        // Verbose mode: ungrouped & unfolded -> 2 WorkWindows split around the top-level A2UI row.
        val verboseRows = transcriptRows(nodes, running = false, policy = workStepPolicyFor(WorkStepDisplay.Verbose))
        val topLevelA2ui = verboseRows.filterIsInstance<TranscriptRow.A2ui>()
        assertEquals(1, topLevelA2ui.size)
        assertEquals("Decision Card", topLevelA2ui.first().payload.title)
        val windows = verboseRows.filterIsInstance<TranscriptRow.WorkWindow>()
        assertEquals(2, windows.size)
        windows.forEach { window ->
            assertTrue(
                "WorkWindow must never contain TranscriptRow.A2ui",
                window.rows.none { it is TranscriptRow.A2ui },
            )
        }

        // Live Detailed turn: ungrouped live steps also keep A2UI top-level and split WorkWindows around it.
        val liveRows = transcriptRows(nodes.dropLast(1), running = true, policy = workStepPolicyFor(WorkStepDisplay.Detailed))
        assertEquals(1, liveRows.filterIsInstance<TranscriptRow.A2ui>().size)
        assertEquals(2, liveRows.filterIsInstance<TranscriptRow.WorkWindow>().size)
    }
}
