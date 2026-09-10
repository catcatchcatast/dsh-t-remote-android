/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionSyncV3Event
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Covers v3 detail refs, full-body semantics, failure categories, and unknown-payload safety.
 *
 */
@RunWith(RobolectricTestRunner::class)
class ConversationV3ProjectionTest {
    @Test
    fun toolDetailRefRemainsAddressableAndFailureKindIsNotCollapsed() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"sessionId":"s","seq":5,"type":"tool/call","body":{"callId":"c-1","name":"shell","summary":"shell","detailRef":{"seq":5,"version":1,"field":"tool.call.arguments"}}}""",
                ),
                entry(
                    """{"sessionId":"s","seq":6,"type":"tool/result","body":{"callId":"c-1","failureKind":"approval-cancelled","detailRef":{"seq":6,"version":1,"field":"tool.result"}}}""",
                ),
            ),
        )

        val tool = items.single() as ConversationItem.ToolCall
        assertEquals("failed", tool.status)
        assertEquals(ToolFailureKind.APPROVAL_CANCELLED, tool.failureKind)
        assertEquals(DshDetailsRef(6, 1, "tool.result"), tool.detailRef)
        assertFalse(tool.detailLoaded)
        assertEquals("shell", tool.summary)
    }

    @Test
    fun embeddedToolResultRefRemainsAddressableAfterProjection() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":5,"type":"tool/call","data":{"callId":"c-1","name":"shell","summary":"shell"}}""",
                ),
                entry(
                    """{"seq":6,"type":"tool/result","data":{"message":{"content":[{"type":"tool-result","toolCallId":"c-1","detailRef":{"seq":6,"version":1,"field":"message.content.0.content"}}]}}}""",
                ),
            ),
        )

        val tool = items.single() as ConversationItem.ToolCall
        assertEquals("c-1", tool.callId)
        assertEquals(DshDetailsRef(6, 1, "message.content.0.content"), tool.detailRef)
        assertFalse(tool.detailLoaded)
    }

    @Test
    fun unknownV3BodyDoesNotLeakPrivatePayloadIntoNativeProjection() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"sessionId":"s","seq":9,"type":"future/private","body":{"secret":"do-not-render","nested":{"token":"hidden"}}}""",
                ),
            ),
        )

        val unknown = items.single() as ConversationItem.UnknownEvent
        assertEquals("Unsupported event", unknown.summary)
        assertFalse(items.toString().contains("do-not-render"))
        assertFalse(items.toString().contains("hidden"))
    }

    @Test
    fun v3ApprovalAndToolBodiesRestoreV2DataAndViewSemantics() {
        val approval = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 10,
            type = "approval/asked",
            bodyJson = """{"approvalId":"approval-1","toolName":"shell"}""",
        ).toHistoryEntry()
        val tool = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 11,
            type = "tool/call",
            bodyJson = """{"callId":"call-1","name":"shell","summary":{"title":"Run shell"},"detailRef":{"seq":11,"version":1,"field":"tool.call.arguments"}}""",
        ).toHistoryEntry()

        val approvalData = JSONObject(approval.eventJson).getJSONObject("data")
        val toolData = JSONObject(tool.eventJson).getJSONObject("data")
        assertEquals("approval-1", approvalData.getString("id"))
        assertEquals("Run shell", toolData.getString("summary"))
        assertEquals("call", JSONObject(tool.viewJson.orEmpty()).getString("for"))
        assertEquals(11L, toolData.getJSONObject("detailRef").getLong("seq"))
    }

    @Test
    fun v3CompactionSubagentAndGoalKeepNativeSafeFields() {
        val compaction = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 20,
            type = "compaction/summary",
            bodyJson = """{"compactionId":"c-1","summary":[{"type":"text","text":"Earlier"}],"shadowedSeqs":[1,2],"shadowedTokenCount":9,"secret":"drop"}""",
        ).toHistoryEntry()
        val subagent = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 21,
            type = "subagent/update",
            bodyJson = """{"agentId":"a-1","name":"worker","status":"running","summary":{"text":"checking"},"payload":"drop"}""",
        ).toHistoryEntry()
        val goal = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 22,
            type = "goal/change",
            bodyJson = """{"kind":"goal/change","goal":{"id":"g-1","status":"active","maxGoalRounds":8,"secret":"drop"},"payload":"drop"}""",
        ).toHistoryEntry()

        val compactionData = JSONObject(compaction.eventJson).getJSONObject("data")
        assertEquals("c-1", compactionData.getString("compactionId"))
        assertEquals("Earlier", compactionData.getJSONArray("summary").getJSONObject(0).getString("text"))
        assertFalse(compactionData.has("secret"))
        val checkpoint = DshSessionSyncV3Event(
            sessionId = "s",
            seq = 22,
            type = "user/message",
            bodyJson = """{"message":{"content":[{"type":"text","text":"checkpoint"}],"source":{"kind":"plugin","plugin":"compact","compactionId":"c-1"}}}""",
        ).toHistoryEntry()
        val compactItem = ConversationHistoryParser.parse(listOf(compaction, checkpoint)).single() as ConversationItem.Compaction
        assertEquals("c-1", compactItem.compactionId)
        assertEquals("Earlier", compactItem.summary)
        val subagentData = JSONObject(subagent.eventJson).getJSONObject("data")
        assertEquals("checking", subagentData.getString("summary"))
        assertFalse(subagentData.has("payload"))
        val goalData = JSONObject(goal.eventJson).getJSONObject("data").getJSONObject("goal")
        assertEquals(8, goalData.getInt("maxGoalRounds"))
        assertFalse(goalData.has("secret"))
    }

    private fun entry(json: String): DshHistoryEntry = DshHistoryEntry(json, null)
}
