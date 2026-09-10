package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshSessionSyncV3Event
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class V3SurfaceSourceTest {
    @Test
    fun finalReasoningReplacesOnlyItsAuthoritativeSource() {
        fun parse(sources: String) = ConversationHistoryParser.parse(
            listOf(
                DshSessionSyncV3Event("s", 17, type = "assistant/chunk", bodyJson = """{"chunk":{"type":"reasoning-delta","index":0,"text":"Planning"}}""").toHistoryEntry(),
                DshSessionSyncV3Event("s", 28, type = "assistant/message", bodyJson = """{"sourceEventSeqs":$sources,"surfaceOp":"append","message":{"content":[{"type":"reasoning","text":"Planning"}]}}""").toHistoryEntry(),
            ),
        )
        assertEquals(1, parse("[17]").filterIsInstance<ConversationItem.Reasoning>().size)
        assertEquals(2, parse("[8]").filterIsInstance<ConversationItem.Reasoning>().size)
    }

    @Test
    fun surfaceMetadataPreservesEmptyVersusAbsentAndReplaceRange() {
        for (type in listOf("user/message", "assistant/message", "tool/result")) {
            val entry = DshSessionSyncV3Event("s", 9, type = type, bodyJson = """{"message":{"content":[]},"sourceEventSeqs":[],"surfaceOp":{"op":"replace","start":1,"end":8}}""").toHistoryEntry()
            val json = JSONObject(entry.eventJson)
            assertEquals(0, json.getJSONArray("sourceEventSeqs").length())
            assertEquals(1, json.getJSONObject("surfaceOp").getInt("start"))
            assertEquals(8, json.getJSONObject("surfaceOp").getInt("end"))
            assertFalse(json.getJSONObject("data").has("sourceEventSeqs"))
        }
        val absent = DshSessionSyncV3Event("s", 9, type = "assistant/message", bodyJson = "{}").toHistoryEntry()
        assertFalse(JSONObject(absent.eventJson).has("sourceEventSeqs"))
    }
}
