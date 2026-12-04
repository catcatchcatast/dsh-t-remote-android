package com.labteto.dshmobile.ui.screens.main

import com.labteto.dshmobile.connection.WorkStepDisplay
import com.labteto.dshmobile.core.session.AssistantMessageNode
import com.labteto.dshmobile.core.session.ChatBlock
import com.labteto.dshmobile.core.session.ToolCallNode
import com.labteto.dshmobile.core.session.ToolResultNode
import com.labteto.dshmobile.core.session.TurnStartNode
import com.labteto.dshmobile.core.session.UserMessageNode
import com.labteto.dshmobile.testing.assertEquals
import com.labteto.dshmobile.testing.assertNotNull
import com.labteto.dshmobile.testing.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test

class A2uiSurfaceTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun a2uiMeta(title: String, placement: String = "answer", surfaceId: String = "s1"): JsonObject =
        json.parseToJsonElement(
            """{"kind":"dsh-a2ui","version":1,"title":"$title","placement":"$placement","surfaceIds":["$surfaceId"],"messages":[{"beginRendering":{"surfaceId":"$surfaceId","root":"root"}}]}""",
        ) as JsonObject

    @Test
    fun `answer placement surfaces are promoted to turn tail instead of buried in process fold`() {
        val nodes = listOf(
            TurnStartNode(seq = 1, turn = 1),
            UserMessageNode(seq = 2, messageId = "u1", blocks = listOf(ChatBlock("text", "对比一下收益")), sourceKind = "user"),
            ToolCallNode(seq = 3, callId = "c1", name = "a2ui_render", arguments = "{}", turn = 1, step = 1),
            ToolResultNode(seq = 4, callId = "c1", content = JsonPrimitive("UI rendered"), isError = false, turn = 1, step = 1, meta = a2uiMeta("Track A 对比")),
            AssistantMessageNode(seq = 5, messageId = "a1", turn = 1, step = 2, blocks = listOf(ChatBlock("text", "最终结论如下"))),
        )

        // transcriptRows returns newest-first
        val rows = transcriptRows(nodes, running = false, policy = workStepPolicyFor(WorkStepDisplay.Standard))
        assertTrue("newest row must be the promoted A2UI turn-tail card", rows.first() is TranscriptRow.A2ui)
        val a2ui = rows.first() as TranscriptRow.A2ui
        assertEquals("Track A 对比", a2ui.payload.title)
        assertTrue("newest A2UI card auto-expands inline", a2ui.autoExpand)
        assertTrue("assistant reply immediately precedes A2UI card", (rows[1] as? TranscriptRow.Message)?.node is AssistantMessageNode)
    }

    @Test
    fun `only the newest two A2UI surfaces auto-expand while older ones default collapsed`() {
        val nodes = buildList {
            for (t in 1..3) {
                val base = t * 10L
                add(TurnStartNode(seq = base, turn = t))
                add(UserMessageNode(seq = base + 1, messageId = "u$t", blocks = listOf(ChatBlock("text", "turn $t")), sourceKind = "user"))
                add(ToolCallNode(seq = base + 2, callId = "c$t", name = "a2ui_render", arguments = "{}", turn = t, step = 1))
                add(ToolResultNode(seq = base + 3, callId = "c$t", content = JsonPrimitive("ok"), isError = false, turn = t, step = 1, meta = a2uiMeta("Card $t", surfaceId = "s$t")))
                add(AssistantMessageNode(seq = base + 4, messageId = "a$t", turn = t, step = 2, blocks = listOf(ChatBlock("text", "Reply $t"))))
            }
        }
        val a2uiRows = transcriptRows(nodes, running = false, policy = workStepPolicyFor(WorkStepDisplay.Standard))
            .filterIsInstance<TranscriptRow.A2ui>()
        assertEquals(3, a2uiRows.size)
        // Newest-first: index 0 (Card 3) and index 1 (Card 2) auto-expand; index 2 (Card 1) starts collapsed.
        assertEquals(listOf(true, true, false), a2uiRows.map { it.autoExpand })
    }

    @Test
    fun `dock surfaces are extracted by latestA2uiDock and omitted from transcript rows`() {
        val nodes = listOf(
            TurnStartNode(seq = 1, turn = 1),
            UserMessageNode(seq = 2, messageId = "u1", blocks = listOf(ChatBlock("text", "进度条")), sourceKind = "user"),
            ToolCallNode(seq = 3, callId = "c1", name = "a2ui_render", arguments = "{}", turn = 1, step = 1),
            ToolResultNode(seq = 4, callId = "c1", content = JsonPrimitive("ok"), isError = false, turn = 1, step = 1, meta = a2uiMeta("发布进度", placement = "dock")),
            AssistantMessageNode(seq = 5, messageId = "a1", turn = 1, step = 2, blocks = listOf(ChatBlock("text", "已固定"))),
        )
        val dock = latestA2uiDock(nodes)
        assertNotNull(dock)
        assertEquals("发布进度", dock!!.title)
        val a2uiInTranscript = transcriptRows(nodes, running = false, policy = workStepPolicyFor(WorkStepDisplay.Standard))
            .filterIsInstance<TranscriptRow.A2ui>()
        assertEquals(0, a2uiInTranscript.size)
    }

    @Test
    fun `parseA2uiActionLabel extracts action name from a2ui-action user messages`() {
        val label = parseA2uiActionLabel("[a2ui-action] surface=\"s1\" action=\"confirm_deploy\" component=\"btn1\"\n用户说明：同意")
        assertEquals("confirm_deploy", label)
        assertEquals(null, parseA2uiActionLabel("普通消息"))
    }
}
