/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CachedConversationBodyTest {
    @Test
    fun mixedInlineAndCachedBlocksKeepTheirOriginalPosition() {
        val body = DshCachedTextBody(DshDetailsRef(4, 1, "message.content.1"), 3, 130_000)
        val items = ConversationHistoryParser.parse(
            listOf(
                message(
                    "user/message",
                    4,
                    JSONArray()
                        .put(block("text", "before"))
                        .put(block("text", "preview", body))
                        .put(block("text", "after")),
                ),
            ),
        )
        val user = items.single() as ConversationItem.UserMessage
        assertEquals(listOf("before", "preview", "after"), user.bodyParts.map { it.text })
        assertEquals(5, narrativePageCount(user.bodyParts))
        assertEquals("before", narrativePage(user.bodyParts, 0).part.text)
        assertEquals(body, narrativePage(user.bodyParts, 2).part.cachedBody)
        assertEquals(1, narrativePage(user.bodyParts, 2).chunkIndex)
        assertEquals("after", narrativePage(user.bodyParts, 4).part.text)
    }

    @Test
    fun cachedReasoningDoesNotLeakIntoFinalText() {
        val reasoning = DshCachedTextBody(DshDetailsRef(5, 1, "message.content.0"), 2, 70_000)
        val answer = DshCachedTextBody(DshDetailsRef(5, 1, "message.content.1"), 3, 140_000)
        val items = ConversationHistoryParser.parse(
            listOf(
                message(
                    "assistant/message",
                    5,
                    JSONArray()
                        .put(block("reasoning", "", reasoning))
                        .put(block("text", "", answer)),
                ),
            ),
        )
        val thought = items.filterIsInstance<ConversationItem.Reasoning>().single()
        val final = items.filterIsInstance<ConversationItem.AssistantMessage>().single()
        assertEquals(reasoning, thought.bodyParts.single().cachedBody)
        assertEquals(answer, final.bodyParts.single().cachedBody)
        assertEquals("", final.text)
    }

    @Test
    fun finalCachedMessageReplacesItsStreamingDraft() {
        val body = DshCachedTextBody(DshDetailsRef(7, 1, "message.content.0"), 2, 75_000)
        val chunk = DshHistoryEntry(
            JSONObject().put("type", "assistant/chunk").put("seq", 6)
                .put("data", JSONObject().put("messageId", "m").put("chunk", block("text-delta", "draft"))).toString(),
            viewJson = null,
        )
        val final = message("assistant/message", 7, JSONArray().put(block("text", "", body)), "m")
        val item = ConversationHistoryParser.parse(listOf(chunk, final)).filterIsInstance<ConversationItem.AssistantMessage>().single()
        assertEquals("", item.text)
        assertEquals(body, item.bodyParts.single().cachedBody)
        assertTrue(!item.isStreamingChunk)
    }

    @Test
    fun oldInlineMessageKeepsItsExistingPresentation() {
        val item = ConversationHistoryParser.parse(listOf(message("assistant/message", 1, JSONArray().put(block("text", "ordinary text")))))
            .filterIsInstance<ConversationItem.AssistantMessage>().single()
        assertEquals("ordinary text", item.text)
        assertTrue(item.bodyParts.isEmpty())
    }

    private fun block(type: String, text: String, body: DshCachedTextBody? = null) = JSONObject()
        .put("type", type).put("text", text).apply { body?.let { put("cachedTextBody", it.toJson()) } }

    private fun message(type: String, seq: Long, content: JSONArray, messageId: String? = null): DshHistoryEntry = DshHistoryEntry(
        JSONObject().put("type", type).put("seq", seq).put(
            "data",
            JSONObject()
                .put("messageId", messageId).put("message", JSONObject().put("content", content)),
        ).toString(),
        viewJson = null,
    )
}
