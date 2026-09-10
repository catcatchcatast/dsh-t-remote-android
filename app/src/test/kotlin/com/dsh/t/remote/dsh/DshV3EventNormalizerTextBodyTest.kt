/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.AesGcmSensitiveBlobCodec
import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.data.DshTextBodyStore
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3Event
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory

/** Verifies bounded text normalization while preserving small inline bodies. */
@RunWith(RobolectricTestRunner::class)
class DshV3EventNormalizerTextBodyTest {
    private val host = HostId("host-a")
    private val session = DshSessionRef(host, "session-1")
    private val ref = DshDetailsRef(8, 1, "message.content")

    @Test
    fun largeTypedTextBecomesLocalPagedBody() = runBlocking {
        val root = tempRoot()
        val chunks = listOf("第一段：你好。", "第二段：世界。", "第三段：完成。")
        val total = chunks.joinToString("").toByteArray(Charsets.UTF_8).size
        val responses = chunks.mapIndexed { index, text ->
            val offset = chunks.take(index).joinToString("").toByteArray(Charsets.UTF_8).size
            detailResponse(
                text = text,
                offset = offset,
                nextOffset = offset + text.toByteArray(Charsets.UTF_8).size,
                totalBytes = total,
                done = index == chunks.lastIndex,
            )
        }
        try {
            val api = client(QueueHttpTransport(responses))
            val store = DshTextBodyStore(blobStore(root))
            val normalizer = DshV3EventNormalizer(api, store)
            val body = JSONObject()
                .put(
                    "message",
                    JSONObject().put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "text")
                                .put("preview", "小摘要")
                                .put("detailRef", ref.toJson()),
                        ),
                    ),
                )
            val entry = normalizer.toHistoryEntry(
                DshSessionSyncV3Event(
                    sessionId = session.sessionId,
                    seq = ref.seq,
                    type = "assistant/message",
                    bodyJson = body.toString(),
                ),
            )

            val content = JSONObject(entry.eventJson).getJSONObject("data")
                .getJSONObject("message").getJSONArray("content").getJSONObject(0)
            assertEquals("小摘要", content.getString("text"))
            assertFalse(content.has("preview"))
            assertFalse(content.has("detailRef"))
            assertFalse(content.has("totalBytes"))
            val cached = DshCachedTextBody.fromJson(content.getJSONObject("cachedTextBody"))
            requireNotNull(cached)
            assertEquals(1, cached.chunkCount)
            assertEquals(total, cached.totalBytes)
            assertEquals(chunks.joinToString(""), store.readChunk(session, cached, 0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun onePageTypedTextRemainsCompleteInlineText() = runBlocking {
        val root = tempRoot()
        val complete = "完整正文：你好世界"
        try {
            val transport = QueueHttpTransport(
                listOf(
                    detailResponse(
                        text = complete,
                        offset = 0,
                        nextOffset = complete.toByteArray(Charsets.UTF_8).size,
                        totalBytes = complete.toByteArray(Charsets.UTF_8).size,
                        done = true,
                    ),
                ),
            )
            val normalizer = DshV3EventNormalizer(client(transport), DshTextBodyStore(blobStore(root)))
            val content = JSONObject(
                normalizer.toHistoryEntry(
                    DshSessionSyncV3Event(
                        sessionId = session.sessionId,
                        seq = ref.seq,
                        type = "assistant/message",
                        bodyJson = JSONObject()
                            .put(
                                "message",
                                JSONObject().put(
                                    "content",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("type", "output_text")
                                            .put("preview", "preview")
                                            .put("detailRef", ref.toJson()),
                                    ),
                                ),
                            )
                            .toString(),
                    ),
                ).eventJson,
            ).getJSONObject("data").getJSONObject("message").getJSONArray("content").getJSONObject(0)
            assertEquals(complete, content.getString("text"))
            assertFalse(content.has("cachedTextBody"))
            assertFalse(content.has("detailRef"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun replayOfLargeTypedTextUsesLocalBodyWithoutHttp() = runBlocking {
        val root = tempRoot()
        val chunks = listOf("第一段：你好。", "第二段：完成。")
        val total = chunks.joinToString("").toByteArray(Charsets.UTF_8).size
        val responses = chunks.mapIndexed { index, text ->
            val offset = chunks.take(index).joinToString("").toByteArray(Charsets.UTF_8).size
            detailResponse(
                text = text,
                offset = offset,
                nextOffset = offset + text.toByteArray(Charsets.UTF_8).size,
                totalBytes = total,
                done = index == chunks.lastIndex,
            )
        }
        try {
            val store = DshTextBodyStore(blobStore(root))
            val event = DshSessionSyncV3Event(
                sessionId = session.sessionId,
                seq = ref.seq,
                type = "assistant/message",
                bodyJson = JSONObject()
                    .put(
                        "message",
                        JSONObject().put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "text-delta")
                                    .put("preview", "小摘要")
                                    .put("detailRef", ref.toJson()),
                            ),
                        ),
                    )
                    .toString(),
            )
            DshV3EventNormalizer(client(QueueHttpTransport(responses)), store)
                .toHistoryEntry(event)

            val replay = DshV3EventNormalizer(
                client(QueueHttpTransport(emptyList())),
                store,
            ).toHistoryEntry(event)
            val content = JSONObject(replay.eventJson)
                .getJSONObject("data")
                .getJSONObject("message")
                .getJSONArray("content")
                .getJSONObject(0)
            assertEquals("小摘要", content.getString("text"))
            assertTrue(content.has("cachedTextBody"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun toolCallDeltaArgumentsRefRemainsLazyDuringRecursiveHydration() = runBlocking {
        val toolRef = DshDetailsRef(20, 1, "chunk.tool-call-delta.arguments")
        val event = DshSessionSyncV3Event(
            sessionId = session.sessionId,
            seq = toolRef.seq,
            type = "assistant/chunk",
            bodyJson = JSONObject()
                .put(
                    "chunk",
                    JSONObject()
                        .put("type", "tool-call-delta")
                        .put("toolCallId", "call-1")
                        .put("arguments", JSONObject().put("detailRef", toolRef.toJson()).put("totalBytes", 128)),
                )
                .toString(),
        )

        val entry = DshV3EventNormalizer(
            client(QueueHttpTransport(emptyList())),
        ).toHistoryEntry(event)
        val arguments = JSONObject(entry.eventJson).getJSONObject("data")
            .getJSONObject("chunk").getJSONObject("arguments")
        assertEquals(toolRef.seq, arguments.getJSONObject("detailRef").getLong("seq"))
        assertEquals(toolRef.field, arguments.getJSONObject("detailRef").getString("field"))
        assertEquals(128, arguments.getInt("totalBytes"))
    }

    @Test
    fun embeddedToolResultRefRemainsLazyDuringMessageHydration() = runBlocking {
        val toolRef = DshDetailsRef(21, 1, "message.content.0.content")
        val event = DshSessionSyncV3Event(
            sessionId = session.sessionId,
            seq = toolRef.seq,
            type = "assistant/message",
            bodyJson = JSONObject()
                .put(
                    "message",
                    JSONObject().put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "tool-result")
                                .put("toolCallId", "call-1")
                                .put("detailRef", toolRef.toJson())
                                .put("totalBytes", 256),
                        ),
                    ),
                )
                .toString(),
        )

        val entry = DshV3EventNormalizer(
            client(QueueHttpTransport(emptyList())),
        ).toHistoryEntry(event)
        val result = JSONObject(entry.eventJson).getJSONObject("data")
            .getJSONObject("message").getJSONArray("content").getJSONObject(0)
        assertEquals(
            toolRef,
            DshDetailsRef(
                seq = result.getJSONObject("detailRef").getLong("seq"),
                version = result.getJSONObject("detailRef").getInt("version"),
                field = result.getJSONObject("detailRef").getString("field"),
            ),
        )
        assertEquals(256, result.getInt("totalBytes"))
    }

    @Test
    fun approvalReasonRefStillHydratesThroughLegacyCompletePath() = runBlocking {
        val approvalRef = DshDetailsRef(22, 1, "approval.reason")
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(
                    statusCode = 200,
                    body = JSONObject()
                        .put("sessionId", session.sessionId)
                        .put("seq", approvalRef.seq)
                        .put("version", approvalRef.version)
                        .put("field", approvalRef.field)
                        .put("offset", 0)
                        .put("done", true)
                        .put("totalBytes", 9)
                        .put("text", "请批准")
                        .toString(),
                ),
            ),
        )
        val entry = DshV3EventNormalizer(client(transport)).toHistoryEntry(
            DshSessionSyncV3Event(
                sessionId = session.sessionId,
                seq = approvalRef.seq,
                type = "approval/asked",
                bodyJson = JSONObject()
                    .put("approvalId", "approval-1")
                    .put("reason", JSONObject().put("preview", "短摘要").put("detailRef", approvalRef.toJson()))
                    .toString(),
            ),
        )

        val data = JSONObject(entry.eventJson).getJSONObject("data")
        assertEquals("approval-1", data.getString("id"))
        assertEquals("请批准", data.getString("reason"))
        assertTrue(transport.paths.single().contains("offset=0"))
    }

    private fun DshDetailsRef.toJson(): JSONObject = JSONObject()
        .put("seq", seq)
        .put("version", version)
        .put("field", field)

    private fun detailResponse(
        text: String,
        offset: Int,
        nextOffset: Int,
        totalBytes: Int,
        done: Boolean,
    ): HttpTransportResponse = HttpTransportResponse(
        statusCode = 200,
        body = JSONObject()
            .put("sessionId", session.sessionId)
            .put("seq", ref.seq)
            .put("version", ref.version)
            .put("field", ref.field)
            .put("offset", offset)
            .put("nextOffset", nextOffset)
            .put("totalBytes", totalBytes)
            .put("done", done)
            .put("text", text)
            .toString(),
    )

    private fun client(transport: HttpTransport): DshMobileApiClient = DshMobileApiClient(
        hostId = host,
        http = transport,
        sse = EmptySseTransport,
        parsingDispatcher = Dispatchers.Unconfined,
    )

    private fun blobStore(root: File): DshEncryptedBlobStore = DshEncryptedBlobStore(
        root,
        AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")),
    )

    private fun tempRoot(): File = createTempDirectory("dsh-normalizer-body-").toFile().also { it.deleteOnExit() }

    private class QueueHttpTransport(private val responses: List<HttpTransportResponse>) : HttpTransport {
        val paths = mutableListOf<String>()
        private var index = 0

        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            return responses[index++]
        }

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse = responses[index++]
    }

    private object EmptySseTransport : SseTransport {
        override fun open(path: String, headers: Map<String, String>): Flow<String> = flowOf()
    }
}
