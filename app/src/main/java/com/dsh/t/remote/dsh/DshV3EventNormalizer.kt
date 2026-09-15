/*
 * DSH T-remote: v3 session-sync event normalizer.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.DshTextBodyLoadResult
import com.dsh.t.remote.data.DshTextBodyStore
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.DshSessionSyncV3Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts one v3 event into the existing native event shape. Text/reasoning detail refs are
 * hydrated page-by-page; tool-call/result detail refs intentionally remain lazy for the UI card.
 *
 */
class DshV3EventNormalizer(
    private val delegate: DshMobileApi,
    private val bodyStore: DshTextBodyStore? = null,
) {
    suspend fun toHistoryEntry(event: DshSessionSyncV3Event): DshHistoryEntry = try {
        val body = event.bodyJson?.let { raw ->
            runCatching { JSONObject(raw) }.getOrElse { throw DshV3ConversionException("invalid event body") }
        }
        if (body != null && event.historyEpoch != null) {
            bindDetailRefsToHistoryEpoch(body, event.historyEpoch)
        }
        val nativeBody = if (body == null || isLazyToolEventType(event.type)) {
            body
        } else {
            val allowCachedBody = event.type in CACHEABLE_TEXT_EVENT_TYPES && !isCompactionCheckpoint(body)
            hydrateTextDetails(
                body,
                delegate,
                DshSessionRef(delegate.hostId, event.sessionId),
                skipToolContent = false,
                bodyStore = bodyStore,
                allowCachedBody = allowCachedBody,
                historyEpoch = event.historyEpoch,
            )
        }
        DshSessionSyncV3Event(
            sessionId = event.sessionId,
            seq = event.seq,
            time = event.time,
            type = event.type,
            bodyJson = nativeBody?.toString(),
            historyEpoch = event.historyEpoch,
            historyEpochMode = event.historyEpochMode,
        ).toHistoryEntry()
    } catch (error: DshV3ConversionException) {
        throw error
    } catch (error: MobileSyncReadException) {
        throw error
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw DshV3ConversionException("invalid mobile-session-sync-v3 event", error)
    }
}

private suspend fun hydrateTextDetails(
    source: JSONObject,
    api: DshMobileApi,
    session: DshSessionRef,
    skipToolContent: Boolean,
    bodyStore: DshTextBodyStore?,
    allowCachedBody: Boolean,
    historyEpoch: String?,
): JSONObject {
    val result = JSONObject(source.toString())
    val objectType = result.optString("type").lowercase()
    val detailRef = parseDetailsRef(result, historyEpoch)
    val insideTool = skipToolContent || isToolContentNode(result, objectType, detailRef)
    // `safeDetailText` is also used for approval reasons, todo content, and command text. Those
    // objects intentionally have no `type`; a detailRef is the authoritative marker that the
    // preview is incomplete. Never substitute the preview when the complete page can be fetched.
    if (!insideTool) {
        detailRef?.let { ref ->
            if (allowCachedBody && isDisplayableTextNode(result)) {
                if (bodyStore == null) {
                    // A typed large body must not silently fall back to unbounded in-memory
                    // hydration when encrypted storage is unavailable.
                    val first = fetchDetailPage(api, session, ref, offset = 0)
                    if (first.hasMore) {
                        throw DshV3ConversionException("large typed text requires encrypted body storage")
                    }
                    first.totalBytes?.let { total ->
                        require(total == first.text.toByteArray(Charsets.UTF_8).size) {
                            "detail response total size mismatch"
                        }
                    }
                    result.put("text", first.text)
                    removeRemoteDetailMarker(result)
                } else {
                    when (
                        val loaded = bodyStore.loadOrStore(
                            session = session,
                            ref = ref,
                            loadFirst = { fetchDetailPage(api, session, ref, offset = 0) },
                            loadNext = { offset -> fetchDetailPage(api, session, ref, offset) },
                        )
                    ) {
                        is DshTextBodyLoadResult.Cached -> {
                            val preview = when {
                                result.has("preview") && !result.isNull("preview") -> result.optString("preview")
                                result.has("text") && !result.isNull("text") -> result.optString("text")
                                else -> ""
                            }
                            result.put("text", preview)
                            result.put("cachedTextBody", loaded.body.toJson())
                            removeRemoteDetailMarker(result)
                        }

                        is DshTextBodyLoadResult.Inline -> {
                            result.put("text", loaded.text)
                            removeRemoteDetailMarker(result)
                        }
                    }
                }
            } else {
                // Approval/Goal/task and other non-cacheable projection detail objects remain on
                // the legacy full-hydrate path. Their oversized variants are intentionally not
                // yet covered by bounded body storage.
                val text = fetchCompleteDetail(api, session, ref)
                result.put("text", text)
                removeRemoteDetailMarker(result)
            }
        }
    }
    val keys = result.keys().asSequence().toList()
    keys.forEach { key ->
        when (val value = result.opt(key)) {
            is JSONObject -> result.put(key, hydrateTextDetails(value, api, session, insideTool, bodyStore, allowCachedBody, historyEpoch))
            is JSONArray -> result.put(key, hydrateTextArray(value, api, session, insideTool, bodyStore, allowCachedBody, historyEpoch))
        }
    }
    return result
}

private suspend fun hydrateTextArray(
    source: JSONArray,
    api: DshMobileApi,
    session: DshSessionRef,
    skipToolContent: Boolean,
    bodyStore: DshTextBodyStore?,
    allowCachedBody: Boolean,
    historyEpoch: String?,
): JSONArray = JSONArray().apply {
    for (index in 0 until source.length()) {
        when (val value = source.opt(index)) {
            is JSONObject -> put(hydrateTextDetails(value, api, session, skipToolContent, bodyStore, allowCachedBody, historyEpoch))
            is JSONArray -> put(hydrateTextArray(value, api, session, skipToolContent, bodyStore, allowCachedBody, historyEpoch))
            else -> put(value)
        }
    }
}

private suspend fun fetchCompleteDetail(
    api: DshMobileApi,
    session: DshSessionRef,
    ref: DshDetailsRef,
): String {
    val output = StringBuilder()
    var offset = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val chunk = fetchDetailPage(api, session, ref, offset)
        output.append(chunk.text)
        if (!chunk.hasMore) {
            chunk.totalBytes?.let { total ->
                require(total == output.toString().toByteArray(Charsets.UTF_8).size) {
                    "detail response total size mismatch"
                }
            }
            return output.toString()
        }
        val next = chunk.nextOffset ?: (offset + chunk.text.toByteArray(Charsets.UTF_8).size)
        require(next > offset) { "detail response did not advance" }
        offset = next
    }
}

private suspend fun fetchDetailPage(
    api: DshMobileApi,
    session: DshSessionRef,
    ref: DshDetailsRef,
    offset: Int,
): DshSessionSyncV3DetailChunk {
    val result = api.sessionSyncV3Details(session, ref, offset, MAX_DETAIL_CHUNK_BYTES)
    val chunk = when (result) {
        is DshApiResult.Success -> result.value
        is DshApiResult.Failure -> throw MobileSyncReadException(result.error)
    }
    require(chunk.sessionId == session.sessionId) { "detail response session mismatch" }
    require(chunk.ref == ref) { "detail response reference mismatch" }
    require(chunk.offset == offset) { "detail response offset mismatch" }
    val byteCount = chunk.text.toByteArray(Charsets.UTF_8).size
    require(byteCount <= MAX_DETAIL_CHUNK_BYTES) { "detail response exceeds 64 KiB" }
    chunk.nextOffset?.let { next ->
        require(next.toLong() == offset.toLong() + byteCount) { "detail response nextOffset mismatch" }
    }
    chunk.totalBytes?.let { total ->
        require(total >= byteCount) { "detail response totalBytes mismatch" }
    }
    return chunk
}

private fun removeRemoteDetailMarker(value: JSONObject) {
    value.remove("preview")
    value.remove("totalBytes")
    value.remove("detailRef")
    value.remove("detailsRef")
}

private fun isDisplayableTextNode(value: JSONObject): Boolean {
    val type = value.optString("type").lowercase()
    return type in DISPLAYABLE_TEXT_TYPES
}

private fun isCompactionCheckpoint(value: JSONObject): Boolean {
    val source = value.optJSONObject("message")?.optJSONObject("source") ?: value.optJSONObject("source")
    return source?.let { it.optString("kind") == "plugin" && it.optString("plugin") == "compact" } == true
}

private fun parseDetailsRef(value: JSONObject, inheritedHistoryEpoch: String?): DshDetailsRef? {
    val ref = value.optJSONObject("detailRef") ?: value.optJSONObject("detailsRef") ?: return null
    val seq = ref.optLong("seq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
    val version = ref.optInt("version", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    val field = ref.optString("field").takeIf { it.isNotBlank() }
    val declaredHistoryEpoch = ref.opt("historyEpoch")?.takeUnless { it == JSONObject.NULL } as? String
    if (ref.has("historyEpoch") && declaredHistoryEpoch.isNullOrBlank()) return null
    if (declaredHistoryEpoch != null && inheritedHistoryEpoch != null && declaredHistoryEpoch != inheritedHistoryEpoch) return null
    val historyEpoch = declaredHistoryEpoch ?: inheritedHistoryEpoch
    return if (seq == null || version == null) {
        null
    } else {
        runCatching {
            DshDetailsRef(seq, version, field, historyEpoch)
        }.getOrNull()
    }
}

private fun bindDetailRefsToHistoryEpoch(value: Any?, historyEpoch: String) {
    when (value) {
        is JSONObject -> {
            sequenceOf("detailRef", "detailsRef").forEach { key ->
                val ref = value.optJSONObject(key) ?: return@forEach
                val declared = ref.opt("historyEpoch")?.takeUnless { it == JSONObject.NULL }
                if (declared != null && (declared !is String || declared.isBlank() || declared != historyEpoch)) {
                    throw DshV3ConversionException("detail history epoch mismatch")
                }
                ref.put("historyEpoch", historyEpoch)
            }
            value.keys().asSequence().toList().forEach { key -> bindDetailRefsToHistoryEpoch(value.opt(key), historyEpoch) }
        }

        is JSONArray -> (0 until value.length()).forEach { index -> bindDetailRefsToHistoryEpoch(value.opt(index), historyEpoch) }
    }
}

private fun isToolContentNode(value: JSONObject, type: String, ref: DshDetailsRef?): Boolean = type in TOOL_CONTENT_TYPES || type.startsWith("tool-call-") || type.startsWith("tool_call_") ||
    type.startsWith("tool-result-") || type.startsWith("tool_result_") ||
    isToolDetailField(ref?.field) ||
    (ref != null && (value.has("toolCallId") || value.has("tool_call_id") || value.has("callId") || value.has("call_id")))

/**
 * Tool references are deliberately retained as addresses. The field is useful for distinguishing
 * an arguments/result ref from a normal message body ref when the server omits a type on a wrapper.
 */
private fun isToolDetailField(field: String?): Boolean {
    val normalized = field?.lowercase() ?: return false
    return normalized == "tool.call" || normalized.startsWith("tool.call.") ||
        normalized == "tool.result" || normalized.startsWith("tool.result.") ||
        normalized.contains("tool-call-delta") || normalized.contains("tool_call_delta") ||
        normalized.matches(Regex("message\\.content\\.\\d+\\.arguments"))
}

private fun isLazyToolEventType(type: String): Boolean {
    val normalized = type.lowercase()
    return normalized in LAZY_DETAIL_EVENT_TYPES || normalized.startsWith("tool/") ||
        normalized.startsWith("tool-") || normalized.startsWith("tool_")
}

class DshV3ConversionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

private val TOOL_CONTENT_TYPES = setOf(
    "tool-call",
    "tool-result",
    "tool_call",
    "tool_result",
    "tool-call-delta",
    "tool-result-delta",
    "tool_call_delta",
    "tool_result_delta",
)
private val LAZY_DETAIL_EVENT_TYPES = setOf("tool/call", "tool/result")
private val CACHEABLE_TEXT_EVENT_TYPES = setOf("user/message", "assistant/message", "assistant/chunk")
private val DISPLAYABLE_TEXT_TYPES = setOf(
    "text",
    "text-delta",
    "text_delta",
    "reasoning",
    "reasoning-delta",
    "reasoning_delta",
    "output_text",
    "output-text",
    "output_text_delta",
    "output-text-delta",
    "input_text",
    "input-text",
)
private const val MAX_DETAIL_CHUNK_BYTES = 64 * 1024
