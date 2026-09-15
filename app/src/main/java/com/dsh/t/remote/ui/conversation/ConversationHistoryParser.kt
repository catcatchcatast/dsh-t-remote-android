package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionHistory
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stateless conversion from host history entries to safe native conversation items. Large v3
 * tool bodies stay lossless through detail refs rather than an inline truncation.
 * ; history:
 */
object ConversationHistoryParser {
    /**
     * Parses a page or a complete history. Entries are ordered by sequence when the server
     * supplies one, while entries without a sequence retain their input order.
     */
    fun parse(entries: List<DshHistoryEntry>): List<ConversationItem> = ConversationHistoryAccumulator().apply { append(entries) }.items()

    /** True only for a completed assistant answer, never for reasoning or stream control chunks. */
    fun isFinalAssistantMessage(entry: DshHistoryEntry): Boolean = ParsedEvent.from(entry)?.isAssistantMessage == true

    /** True only for a durable turn/end error marker. */
    fun isFailure(entry: DshHistoryEntry): Boolean = runCatching {
        val event = JSONObject(entry.eventJson)
        event.optString("type") == "turn/end" &&
            event.optJSONObject("data")?.optJSONObject("reason")?.optString("kind") == "error"
    }.getOrDefault(false)

    /** A visible initial suffix is useful only after it covers the requested user/assistant rounds. */
    fun hasAtLeastUserRounds(entries: Iterable<DshHistoryEntry>, minimumRounds: Int): Boolean {
        if (minimumRounds <= 0) return true
        var rounds = 0
        for (entry in entries) {
            if (ParsedEvent.from(entry)?.isUserMessage == true && ++rounds >= minimumRounds) return true
        }
        return false
    }

    fun userRoundCount(entries: Iterable<DshHistoryEntry>): Int = entries.count { entry ->
        ParsedEvent.from(entry)?.isUserMessage == true
    }
}

/**
 * Reconstructs the strict server-ordered suffix after [acknowledgedSeq] from one or more
 * overlapping `session.history` pages. A null result means the core history pages cannot prove a
 * continuous sequence and must not be projected optimistically.
 */
internal fun contiguousHistoryEntriesAfter(
    acknowledgedSeq: Long,
    entries: Iterable<DshHistoryEntry>,
): List<DshHistoryEntry>? {
    val bySequence = sortedMapOf<Long, DshHistoryEntry>()
    for (entry in entries) {
        val seq = runCatching {
            JSONObject(entry.eventJson).optLong("seq", Long.MIN_VALUE)
                .takeIf { it != Long.MIN_VALUE }
        }.getOrNull() ?: return null
        if (seq > acknowledgedSeq) bySequence.putIfAbsent(seq, entry)
    }

    var expected = acknowledgedSeq + 1L
    for ((seq, _) in bySequence) {
        if (seq != expected) return null
        expected += 1L
    }
    return bySequence.values.toList()
}

/** Result of applying one live event against the server-owned monotonic session sequence. */
sealed interface LiveAppendResult {
    data class Applied(val seq: Long) : LiveAppendResult

    data class Duplicate(val seq: Long) : LiveAppendResult

    data class Gap(
        val expectedSeq: Long,
        val receivedSeq: Long,
    ) : LiveAppendResult

    data object MissingSequence : LiveAppendResult
}

/**
 * Incrementally merges history pages. A sequence number is the event identity; duplicate pages
 * are ignored before projection so reconnects cannot duplicate a message or tool card.
 */
class ConversationHistoryAccumulator {
    private data class StoredEntry(
        val entry: DshHistoryEntry,
        val event: ParsedEvent,
    )

    private val entries = LinkedHashMap<String, StoredEntry>()
    private var nextInputOrder = 0
    private var projector = ConversationProjector()
    private var lastProjectedEvent: ParsedEvent? = null

    /** Whether the most recently merged page reports older entries still available. */
    var hasMore: Boolean = false
        private set

    fun append(entries: Iterable<DshHistoryEntry>) {
        val appended = mutableListOf<ParsedEvent>()
        entries.forEach { entry ->
            val parsed = ParsedEvent.from(entry, nextInputOrder) ?: return@forEach
            if (store(entry, parsed)) {
                nextInputOrder += 1
                appended += parsed
            }
        }
        if (appended.isEmpty()) return

        var previous = lastProjectedEvent
        val remainsOrdered = appended.all { parsed ->
            val ordered = previous == null || EVENT_ORDER.compare(previous, parsed) <= 0
            previous = parsed
            ordered
        }
        if (remainsOrdered) {
            projector.appendAll(appended)
            lastProjectedEvent = appended.last()
        } else {
            rebuildProjection()
        }
    }

    /**
     * Applies a live event only when it is the next sequence acknowledged by both Host and client.
     * A gap is deliberately not projected; the caller must fetch the missing delta first.
     */
    fun appendLive(entry: DshHistoryEntry): LiveAppendResult {
        val parsed = ParsedEvent.from(entry, nextInputOrder) ?: return LiveAppendResult.MissingSequence
        val seq = parsed.seq ?: return LiveAppendResult.MissingSequence
        val identity = "seq:$seq"
        if (entries.containsKey(identity) || seq <= (lastSeq() ?: Long.MIN_VALUE)) {
            return LiveAppendResult.Duplicate(seq)
        }
        val previous = lastSeq()
        if (previous != null && seq != previous + 1L) {
            return LiveAppendResult.Gap(previous + 1L, seq)
        }
        check(store(entry, parsed))
        nextInputOrder += 1
        projectImmediately(parsed)
        return LiveAppendResult.Applied(seq)
    }

    fun appendPage(page: DshSessionHistory) {
        append(page.entries)
        hasMore = page.hasMore
    }

    /**
     * Returns the cached projection. Appending an in-order live event only parses and merges that
     * event; existing message objects remain cached instead of rebuilding the complete history.
     */
    fun items(): List<ConversationItem> = projector.items()

    fun isNotEmpty(): Boolean = entries.isNotEmpty()

    /** Raw de-duplicated entries, ordered exactly like the native projection, for encrypted cache. */
    fun historyEntries(): List<DshHistoryEntry> = entries.values
        .sortedWith { left, right -> EVENT_ORDER.compare(left.event, right.event) }
        .map { it.entry }

    /** Last sequence durably represented by this local projection/cache. */
    fun lastSeq(): Long? = entries.values.maxOfOrNull { it.event.seq ?: Long.MIN_VALUE }
        ?.takeUnless { it == Long.MIN_VALUE }

    /** First server sequence represented by the current cache/projection. */
    fun firstSeq(): Long? = entries.values.minOfOrNull { it.event.seq ?: Long.MAX_VALUE }
        ?.takeUnless { it == Long.MAX_VALUE }

    /**
     * True when the cached event set contains the server-owned start of the timeline.
     * A non-empty suffix must not be treated as complete merely because its last sequence
     * matches the current watermark; doing so permanently hides all earlier turns.
     */
    fun hasServerBaseline(): Boolean = entries.values.any { it.event.seq == 0L }

    /** Cursor for loading the next older page, when the server says one exists. */
    fun nextBeforeSeq(): Long? = if (hasMore) {
        entries.values
            .mapNotNull { it.event.seq }
            .minOrNull()
    } else {
        null
    }

    fun clear() {
        entries.clear()
        hasMore = false
        nextInputOrder = 0
        projector = ConversationProjector()
        lastProjectedEvent = null
    }

    private fun rebuildProjection() {
        val ordered = entries.values.map { it.event }.sortedWith(EVENT_ORDER)
        projector = ConversationProjector().apply { appendAll(ordered) }
        lastProjectedEvent = ordered.lastOrNull()
    }

    private fun store(entry: DshHistoryEntry, parsed: ParsedEvent): Boolean {
        val identity = parsed.seq?.let { "seq:$it" } ?: "raw:${entry.eventJson}\u0000${entry.viewJson.orEmpty()}"
        if (entries.containsKey(identity)) return false
        entries[identity] = StoredEntry(entry, parsed)

        return true
    }

    private fun projectImmediately(parsed: ParsedEvent) {
        val previous = lastProjectedEvent
        if (previous == null || EVENT_ORDER.compare(previous, parsed) <= 0) {
            projector.append(parsed)
            lastProjectedEvent = parsed
        } else {
            rebuildProjection()
        }
    }

    private companion object {
        val EVENT_ORDER: Comparator<ParsedEvent> = compareBy<ParsedEvent> { it.seq == null }
            .thenBy { it.seq ?: Long.MAX_VALUE }
            .thenBy { it.inputOrder }
    }
}

private class ConversationProjector {
    private val result = mutableListOf<ConversationItem>()
    private val mergeIndexes = mutableMapOf<String, Int>()
    private val toolIndexes = mutableMapOf<String, Int>()
    private val compactionSummaries = mutableMapOf<String, ParsedEvent>()
    private var anonymousChunkIndex: Int? = null
    private var streamedReasoningIndex: Int? = null
    private var snapshot: List<ConversationItem> = emptyList()

    fun items(): List<ConversationItem> = snapshot

    fun append(event: ParsedEvent) {
        appendEvent(event)
        publishSnapshot()
    }

    fun appendAll(events: Iterable<ParsedEvent>) {
        var appended = false
        events.forEach { event ->
            appendEvent(event)
            appended = true
        }
        if (appended) publishSnapshot()
    }

    private fun appendEvent(event: ParsedEvent) {
        if (
            !event.isAssistantChunk && !event.isAssistantMessage &&
            !event.isAssistantControl && !event.isAssistantReasoning
        ) {
            anonymousChunkIndex = null
        }
        when {
            event.isAssistantReasoningChunk -> {
                val existingIndex = streamedReasoningIndex
                val current = existingIndex?.let(result::getOrNull) as? ConversationItem.Reasoning
                if (existingIndex != null && current != null) {
                    result[existingIndex] = current.copy(
                        text = joinChunkText(current.text, event.streamReasoningText.orEmpty()),
                        bodyParts = mergeBodyParts(current.bodyParts, current.text, event.reasoningParts, event.streamReasoningText.orEmpty()),
                    )
                } else {
                    result += ConversationItem.Reasoning(
                        key = "${event.itemKey}:reasoning",
                        eventType = "assistant/reasoning",
                        seq = event.seq,
                        text = event.streamReasoningText.orEmpty().removeSurrounding("**").trim(),
                        bodyParts = event.reasoningParts,
                    )
                    streamedReasoningIndex = result.lastIndex
                }
            }

            event.isAssistantChunk -> {
                val mergeKey = event.messageId?.let { "message:$it" }
                    ?: "anonymous-chunk"
                val existingIndex = event.messageId?.let { mergeIndexes["message:$it"] } ?: anonymousChunkIndex
                if (existingIndex != null && result.getOrNull(existingIndex) is ConversationItem.AssistantMessage) {
                    val current = result[existingIndex] as ConversationItem.AssistantMessage
                    result[existingIndex] = current.copy(
                        text = joinChunkText(current.text, event.text),
                        bodyParts = mergeBodyParts(current.bodyParts, current.text, event.bodyParts, event.text),
                        images = current.images + event.images,
                        lastSeq = maxSeq(current.lastSeq, event.seq),
                    )
                } else {
                    mergeIndexes[mergeKey] = result.size
                    result += ConversationItem.AssistantMessage(
                        key = event.itemKey,
                        eventType = event.type,
                        seq = event.seq,
                        text = event.text,
                        images = event.images,
                        lastSeq = event.seq,
                        isStreamingChunk = true,
                        messageId = event.messageId,
                        bodyParts = event.bodyParts,
                    )
                    if (event.messageId == null) anonymousChunkIndex = result.lastIndex
                }
            }

            event.isAssistantReasoning -> {
                upsertFinalReasoning(event)
                streamedReasoningIndex = null
            }

            event.isAssistantControl -> Unit

            event.isAssistantMessage -> {
                upsertFinalReasoning(event)
                val messageKey = event.messageId?.let { "message:$it" }
                val existingIndex = messageKey?.let { mergeIndexes[it] } ?: anonymousChunkIndex
                if (existingIndex != null && result.getOrNull(existingIndex) is ConversationItem.AssistantMessage) {
                    val current = result[existingIndex] as ConversationItem.AssistantMessage
                    // A final message replaces the incremental text instead of duplicating it.
                    result[existingIndex] = current.copy(
                        eventType = event.type,
                        text = if (event.bodyParts.isNotEmpty()) event.text else event.text.ifBlank { current.text },
                        bodyParts = if (event.bodyParts.isNotEmpty() || event.text.isNotBlank()) event.bodyParts else current.bodyParts,
                        images = if (event.images.isEmpty()) current.images else event.images,
                        lastSeq = maxSeq(current.lastSeq, event.seq),
                        isStreamingChunk = false,
                    )
                } else {
                    event.messageId?.let { mergeIndexes["message:$it"] = result.size }
                    result += ConversationItem.AssistantMessage(
                        key = event.itemKey,
                        eventType = event.type,
                        seq = event.seq,
                        text = event.text,
                        images = event.images,
                        lastSeq = event.seq,
                        isStreamingChunk = false,
                        messageId = event.messageId,
                        bodyParts = event.bodyParts,
                    )
                }
                anonymousChunkIndex = null
                streamedReasoningIndex = null
            }

            // Compaction lifecycle and prune events are log/projection inputs. DSH Web exposes
            // exactly one row only when an automatic checkpoint has actually landed.
            event.isCompactionSummary -> event.compactionId?.let { compactionSummaries[it] = event }

            event.isCompactionLifecycle || event.isCompactionPrune -> Unit

            event.isCompactionCheckpoint -> {
                val compactionId = checkNotNull(event.compactionId)
                val summary = compactionSummaries[compactionId]
                result += ConversationItem.Compaction(
                    key = "compaction:$compactionId",
                    seq = event.seq,
                    compactionId = compactionId,
                    summary = summary?.compactionSummary,
                    shadowedItemCount = summary?.compactionShadowedItemCount,
                    shadowedTokenCount = summary?.compactionShadowedTokenCount,
                )
            }

            event.isUserMessage -> result += ConversationItem.UserMessage(
                key = event.itemKey,
                eventType = event.type,
                seq = event.seq,
                text = event.text,
                images = event.images,
                bodyParts = event.bodyParts,
            )

            event.isToolResult -> {
                val existingIndex = event.callId?.let(toolIndexes::get)
                val current = existingIndex?.let(result::getOrNull) as? ConversationItem.ToolCall
                if (existingIndex != null && current != null) {
                    result[existingIndex] = current.copy(
                        status = event.toolResultStatus(),
                        detail = event.text.takeIf(String::isNotBlank) ?: current.detail,
                        failureKind = event.toolFailureKind,
                        detailRef = event.toolDetailsRef ?: current.detailRef,
                        detailLoaded = event.toolDetailsRef == null && event.text.isNotBlank(),
                    )
                }
            }

            // todo/write is durable projection input, not a transcript row. The latest whole
            // list is rendered above the composer from session projections, matching DSH Web.
            event.isTodoSnapshot -> Unit

            event.isTool -> {
                val index = result.size
                result += ConversationItem.ToolCall(
                    key = event.itemKey,
                    eventType = event.type,
                    seq = event.seq,
                    toolName = event.toolName ?: event.type.substringAfterLast('/').ifBlank { "tool" },
                    status = event.status ?: "unknown",
                    summary = event.toolSummary,
                    callId = event.callId,
                    detailRef = event.toolDetailsRef,
                    detailLoaded = event.toolDetailsRef == null && event.text.isNotBlank(),
                )
                event.callId?.let { toolIndexes[it] = index }
            }

            event.isSubAgent -> result += ConversationItem.SubAgentCard(
                key = event.itemKey,
                eventType = event.type,
                seq = event.seq,
                agentId = event.agentId ?: "unknown-agent",
                name = event.agentName ?: "sub-agent",
                status = event.status ?: "unknown",
                summary = event.safeSummary,
                sessionId = event.childSessionId,
            )

            event.isTurnFailure -> result += ConversationItem.Failure(
                key = event.itemKey,
                eventType = event.type,
                seq = event.seq,
                code = event.failureCode,
                summary = event.failureSummary ?: GENERIC_TURN_FAILURE,
            )

            event.isSystemOrDiagnostic -> result += ConversationItem.SystemSummary(
                key = event.itemKey,
                eventType = event.type,
                seq = event.seq,
                summary = event.safeSummary ?: event.type,
            )

            else -> result += ConversationItem.UnknownEvent(
                key = event.itemKey,
                eventType = event.type,
                seq = event.seq,
            )
        }
    }

    private fun publishSnapshot() {
        snapshot = result.toList()
    }

    private fun upsertFinalReasoning(event: ParsedEvent) {
        val reasoning = event.reasoningText.orEmpty()
        if (reasoning.isBlank() && event.reasoningParts.isEmpty()) return
        val existingReasoningIndex = streamedReasoningIndex.takeIf { index ->
            val item = index?.let(result::getOrNull) as? ConversationItem.Reasoning
            item?.seq != null && item.seq in event.sourceEventSeqs
        }
        if (existingReasoningIndex != null) {
            val current = result[existingReasoningIndex] as ConversationItem.Reasoning
            result[existingReasoningIndex] = current.copy(
                text = reasoning.removeSurrounding("**").trim(),
                bodyParts = event.reasoningParts,
            )
            return
        }

        val textIndex = anonymousChunkIndex.takeIf { index ->
            val item = index?.let(result::getOrNull) as? ConversationItem.AssistantMessage
            item?.seq != null && item.seq in event.sourceEventSeqs
        }
        val item = ConversationItem.Reasoning(
            key = "${event.itemKey}:reasoning",
            eventType = "assistant/reasoning",
            seq = event.seq,
            text = reasoning.removeSurrounding("**").trim(),
            bodyParts = event.reasoningParts,
        )
        if (textIndex == null) {
            result += item
        } else {
            result.add(textIndex, item)
            anonymousChunkIndex = textIndex + 1
        }
    }

    private fun joinChunkText(previous: String, next: String): String = when {
        previous.isBlank() -> next
        next.isBlank() -> previous
        else -> previous + next
    }

    private fun maxSeq(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        else -> maxOf(a, b)
    }
}

private data class ParsedEvent(
    val type: String,
    val seq: Long?,
    val inputOrder: Int,
    val itemKey: String,
    val messageId: String?,
    val text: String,
    val bodyParts: List<ConversationBodyPart>,
    val reasoningParts: List<ConversationBodyPart>,
    val images: List<ConversationImageReference>,
    val toolName: String?,
    val status: String?,
    val safeSummary: String?,
    val toolSummary: String?,
    val toolDetailsRef: DshDetailsRef?,
    val callId: String?,
    val agentId: String?,
    val agentName: String?,
    val childSessionId: String?,
    val reasoningText: String?,
    val streamChunkKind: String?,
    val streamReasoningText: String?,
    val sourceEventSeqs: Set<Long>,
    val failureCode: String?,
    val failureSummary: String?,
    val toolFailureKind: ToolFailureKind?,
    val compactionId: String?,
    val compactionSummary: String?,
    val compactionShadowedItemCount: Int?,
    val compactionShadowedTokenCount: Long?,
) {
    val normalizedType: String = type.lowercase()
    private val isAssistantStreamEnvelope: Boolean = normalizedType == "assistant/chunk" ||
        (normalizedType.contains("assistant") && normalizedType.endsWith("/delta"))
    private val isAssistantAttemptSettlement: Boolean = normalizedType == "assistant/attempt"
    val isAssistantChunk: Boolean = isAssistantStreamEnvelope && streamChunkKind.isTextStreamChunk()
    val isAssistantReasoningChunk: Boolean = isAssistantStreamEnvelope &&
        streamChunkKind == "reasoning-delta" && (!streamReasoningText.isNullOrBlank() || reasoningParts.isNotEmpty())
    val isAssistantReasoning: Boolean = !isAssistantAttemptSettlement && !isAssistantChunk &&
        (reasoningText != null || reasoningParts.isNotEmpty()) && text.isBlank() && bodyParts.isEmpty() && images.isEmpty()

    // `assistant/attempt` settles an official transient stream but deliberately does not carry
    // a surface message. Keep its durable sequence in the accumulator without rendering an
    // unsupported transcript row; AssistantStreamOverlay observes that same entry separately.
    val isAssistantControl: Boolean = isAssistantAttemptSettlement ||
        (isAssistantStreamEnvelope && !isAssistantChunk) ||
        (normalizedType == "assistant/message" && reasoningText == null && reasoningParts.isEmpty() && text.isBlank() && bodyParts.isEmpty() && images.isEmpty())
    val isAssistantMessage: Boolean = !isAssistantAttemptSettlement && !isAssistantChunk && normalizedType.contains("assistant") &&
        (text.isNotBlank() || bodyParts.isNotEmpty() || images.isNotEmpty())
    val isUserMessage: Boolean = normalizedType == "user/message" ||
        normalizedType == "message/user" || normalizedType.endsWith("/user-message")
    val isTool: Boolean = normalizedType.startsWith("tool/") ||
        normalizedType.contains("tool") || normalizedType.startsWith("function/")
    val isToolResult: Boolean = normalizedType == "tool/result" ||
        (normalizedType.contains("tool") && normalizedType.endsWith("/result"))
    val isTodoSnapshot: Boolean = normalizedType == "todo/write"
    val isCompactionSummary: Boolean = normalizedType == "compaction/summary"
    val isCompactionPrune: Boolean = normalizedType == "compaction/prune"
    val isCompactionLifecycle: Boolean = normalizedType == "compaction/start" ||
        normalizedType == "compaction/end"
    val isCompactionCheckpoint: Boolean = normalizedType == "user/message" && compactionId != null
    val isSubAgent: Boolean = normalizedType.contains("subagent") || normalizedType.contains("sub-agent") ||
        normalizedType.contains("child-agent")
    val isTurnFailure: Boolean = normalizedType == "turn/end" && failureSummary != null
    val isSystemOrDiagnostic: Boolean = normalizedType.startsWith("system/") ||
        normalizedType.startsWith("diagnostic/") || normalizedType.startsWith("turn/") ||
        normalizedType.startsWith("step/") || normalizedType.startsWith("session/") ||
        normalizedType in KNOWN_DSH_ACTIVITY_EVENTS || normalizedType in KNOWN_DSH_METADATA_EVENTS

    companion object {
        fun from(entry: DshHistoryEntry, inputOrder: Int = 0): ParsedEvent? {
            val root = runCatching { JSONObject(entry.eventJson) }.getOrNull() ?: return null
            val type = firstString(root, "type", "eventType", "kind") ?: "event"
            // v3 events carry the converter-owned allow-listed payload in `body`; v2 keeps
            // `data`/`message`. Never inspect arbitrary unknown root fields as tool output.
            val data = root.optJSONObject("body") ?: root.optJSONObject("data") ?: root.optJSONObject("message") ?: root
            val normalizedType = type.lowercase()
            val streamChunkKind = firstString(data.optJSONObject("chunk"), "type", "kind")?.lowercase()
            val streamChunk = data.optJSONObject("chunk")
            val isAssistantStreamEnvelope = normalizedType == "assistant/chunk" ||
                (normalizedType.contains("assistant") && normalizedType.endsWith("/delta"))
            val assistantContent = if (normalizedType.contains("assistant")) extractAssistantContent(data) else null
            val textAndImages = when {
                isAssistantStreamEnvelope && streamChunkKind.isTextStreamChunk() ->
                    extractStreamingContent(root, data)

                isAssistantStreamEnvelope -> ExtractedContent("", emptyList())

                assistantContent != null -> assistantContent.finalContent

                else -> extractContent(root, data)
            }
            val seq = firstLong(root, "seq", "sequence", "eventSeq")
                ?: firstLong(data, "seq", "sequence", "eventSeq")
                ?: entry.viewJson?.let { view -> runCatching { JSONObject(view) }.getOrNull() }
                    ?.let { firstLong(it, "seq", "sequence", "eventSeq") }
            val messageId = firstString(root, "messageId", "message_id", "assistantMessageId")
                ?: firstString(data, "messageId", "message_id", "assistantMessageId")
            val id = firstString(root, "id") ?: firstString(data, "id")
            val itemKey = messageId?.let { "message:$it" }
                ?: seq?.let { "seq:$it" }
                ?: id?.let { "event:$it" }
                ?: "event:$inputOrder"
            val status = firstString(data, "status", "state")
            val toolName = firstString(data, "toolName", "tool", "name")
            val safeSummary = (
                if (normalizedType == "approval/decided") {
                    firstString(data, "outcome", "decision", "status")
                } else {
                    firstString(data, "summary", "reason", "message", "text", "error")
                }
                )
                ?.let(::cleanSummary)
            val toolSummary = (
                firstString(data, "summary", "reason", "statusMessage")
                    ?: toolDescription(toolName, data)
                )?.let(::cleanSummary)
            val toolDetailsRef = if (normalizedType.contains("tool") || normalizedType.startsWith("function/")) {
                parseToolDetailsRef(root, data)
            } else {
                parseDetailsRef(root, data)
            }
            val message = data.optJSONObject("message")
            val messageSource = message?.optJSONObject("source")
            val replacement = root.optJSONObject("surfaceOp")?.optString("op") == "replace"
            val checkpointCompactionId = if (
                normalizedType == "user/message" && replacement &&
                messageSource?.optString("kind") == "plugin" &&
                messageSource.optString("plugin") == "compact"
            ) {
                firstString(messageSource, "compactionId")
            } else {
                null
            }
            val lifecycleCompactionId = if (normalizedType.startsWith("compaction/")) {
                firstString(data, "compactionId")
            } else {
                null
            }
            val nestedToolCallId = message?.optJSONArray("content")?.let(::firstToolCallId)
            val failure = if (normalizedType == "turn/end") extractTurnFailure(data) else null
            val toolFailureKind = if (normalizedType == "tool/result") {
                parseDeclaredToolFailure(firstString(data, "failureKind", "failure", "errorKind"))
                    ?: extractToolResultFailure(message, textAndImages.text)
            } else {
                null
            }
            return ParsedEvent(
                type = type,
                seq = seq,
                inputOrder = inputOrder,
                itemKey = itemKey,
                messageId = messageId,
                text = textAndImages.text,
                bodyParts = extractCachedBodyParts(data, reasoning = false),
                reasoningParts = extractCachedBodyParts(data, reasoning = true),
                images = textAndImages.images,
                toolName = toolName,
                status = status?.let(::cleanSummary),
                safeSummary = safeSummary,
                toolSummary = toolSummary,
                toolDetailsRef = toolDetailsRef,
                callId = firstString(root, "callId", "call_id")
                    ?: firstString(data, "callId", "call_id")
                    ?: firstString(messageSource, "callId", "call_id")
                    ?: nestedToolCallId,
                agentId = firstString(root, "agentId", "agent_id") ?: firstString(data, "agentId", "agent_id"),
                agentName = firstString(root, "agentName", "agent_name", "name")
                    ?: firstString(data, "agentName", "agent_name", "name"),
                // `sessionId` on the event envelope identifies the parent conversation. Only
                // explicit child fields may win before the legacy payload-level session fallback.
                childSessionId = firstString(root, "childSessionId", "child_session_id")
                    ?: firstString(data, "childSessionId", "child_session_id")
                    ?: data.takeUnless { it === root }?.let { firstString(it, "sessionId", "session_id") },
                reasoningText = assistantContent?.reasoningText,
                streamChunkKind = streamChunkKind,
                streamReasoningText = if (streamChunkKind == "reasoning-delta") {
                    firstString(streamChunk, "text", "delta")
                } else {
                    null
                },
                sourceEventSeqs = root.optJSONArray("sourceEventSeqs").toLongSet(),
                failureCode = failure?.code,
                failureSummary = failure?.summary,
                toolFailureKind = toolFailureKind,
                compactionId = checkpointCompactionId ?: lifecycleCompactionId,
                compactionSummary = if (normalizedType == "compaction/summary") {
                    extractTextContent(data.optJSONArray("summary"))
                } else {
                    null
                },
                compactionShadowedItemCount = if (normalizedType == "compaction/summary") {
                    data.optJSONArray("shadowedSeqs")?.length()
                } else {
                    null
                },
                compactionShadowedTokenCount = if (normalizedType == "compaction/summary") {
                    firstLong(data, "shadowedTokenCount")
                } else {
                    null
                },
            )
        }
    }
}

private fun extractToolResultFailure(message: JSONObject?, text: String): ToolFailureKind? {
    val content = message?.optJSONArray("content")
    val isError = message?.optBoolean("isError", false) == true || content?.containsErroredToolResult() == true
    if (!isError) return null
    val normalized = text.lowercase()
    return when {
        normalized.contains("approval") &&
            (normalized.contains("cancelled") || normalized.contains("canceled")) ->
            ToolFailureKind.APPROVAL_CANCELLED

        normalized.contains("approval") &&
            (normalized.contains("rejected") || normalized.contains("denied")) ->
            ToolFailureKind.APPROVAL_REJECTED

        else -> ToolFailureKind.OTHER
    }
}

private fun JSONArray.containsErroredToolResult(): Boolean {
    for (index in 0 until length()) {
        val item = optJSONObject(index) ?: continue
        val kind = firstString(item, "type", "kind")?.lowercase()
        if ((kind == "tool-result" || kind == "tool_result") && item.optBoolean("isError", false)) {
            return true
        }
    }
    return false
}

private data class SanitizedTurnFailure(
    val code: String?,
    val summary: String,
)

private fun extractTurnFailure(data: JSONObject): SanitizedTurnFailure? {
    val reason = data.optJSONObject("reason") ?: return null
    if (!reason.optString("kind").equals("error", ignoreCase = true)) return null
    val error = reason.optJSONObject("error") ?: reason.optJSONObject("failure")
    val code = firstString(error, "code")
        ?.uppercase()
        ?.takeIf { it.matches(Regex("[A-Z0-9_-]{1,80}")) }
    val summary = when (code) {
        "MISSING_CREDENTIAL" -> "当前主机未配置所选模型的凭据"
        "INVALID_CREDENTIAL", "AUTHENTICATION_ERROR", "UNAUTHORIZED" -> "所选模型的凭据无效"
        "RATE_LIMIT", "RATE_LIMITED" -> "所选模型请求过于频繁，请稍后重试"
        "MODEL_NOT_FOUND", "UNKNOWN_MODEL" -> "当前主机无法使用所选模型"
        "CONTEXT_LENGTH_EXCEEDED" -> "会话上下文超过所选模型的限制"
        else -> GENERIC_TURN_FAILURE
    }
    return SanitizedTurnFailure(code, summary)
}

private fun JSONArray?.toLongSet(): Set<Long> {
    if (this == null) return emptySet()
    return buildSet {
        for (index in 0 until length()) {
            val value = optLong(index, Long.MIN_VALUE)
            if (value != Long.MIN_VALUE) add(value)
        }
    }
}

private fun String?.isTextStreamChunk(): Boolean = this == null || this == "delta" ||
    (contains("text") && contains("delta"))

private fun mergeBodyParts(
    previous: List<ConversationBodyPart>,
    previousText: String,
    next: List<ConversationBodyPart>,
    nextText: String,
): List<ConversationBodyPart> = if (previous.isEmpty() && next.isEmpty()) {
    emptyList()
} else {
    previous.ifEmpty { previousText.takeIf(String::isNotEmpty)?.let { listOf(ConversationBodyPart(it)) }.orEmpty() } +
        next.ifEmpty { nextText.takeIf(String::isNotEmpty)?.let { listOf(ConversationBodyPart(it)) }.orEmpty() }
}

/** Keeps inline and disk-backed text in their source block order without reading any body file. */
private fun extractCachedBodyParts(data: JSONObject, reasoning: Boolean): List<ConversationBodyPart> {
    val parts = mutableListOf<ConversationBodyPart>()
    fun visit(value: Any?, inheritedReasoning: Boolean = false) {
        when (value) {
            is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index), inheritedReasoning)

            is String -> if (inheritedReasoning == reasoning && value.isNotEmpty()) parts += ConversationBodyPart(value)

            is JSONObject -> {
                val kind = value.optString("type").lowercase()
                if (kind in setOf("tool-call", "tool-result", "tool_call", "tool_result", "image", "image_url", "input_image")) return
                val isReasoning = inheritedReasoning || kind == "reasoning" || kind == "reasoning-delta"
                val cached = value.optJSONObject("cachedTextBody")?.let { com.dsh.t.remote.model.DshCachedTextBody.fromJson(it) }
                if (cached != null) {
                    if (isReasoning == reasoning) parts += ConversationBodyPart(value.optString("text"), cached)
                    return
                }
                visit(value.opt("text") ?: value.opt("delta") ?: value.opt("content") ?: value.opt("message") ?: value.opt("chunk"), isReasoning)
            }
        }
    }
    visit(data.optJSONObject("message")?.opt("content") ?: data.opt("content") ?: data.opt("chunk") ?: data)
    return parts.takeIf { result -> result.any { it.cachedBody != null } }.orEmpty()
}

private data class ExtractedAssistantContent(
    val reasoningText: String?,
    val finalContent: ExtractedContent,
)

/** Splits typed assistant content blocks so private reasoning never leaks into the final answer. */
private fun extractAssistantContent(data: JSONObject): ExtractedAssistantContent? {
    val message = data.optJSONObject("message") ?: data
    val content = message.optJSONArray("content") ?: return null
    val reasoningTexts = mutableListOf<String>()
    val finalTexts = mutableListOf<String>()
    val images = mutableListOf<ConversationImageReference>()
    var sawTypedBlock = false

    for (index in 0 until content.length()) {
        val value = content.opt(index)
        val item = value as? JSONObject
        val kind = firstString(item, "type", "kind")?.lowercase()
        when (kind) {
            "reasoning" -> {
                sawTypedBlock = true
                collectContent(item, reasoningTexts, mutableListOf())
            }

            "text", "output_text" -> {
                sawTypedBlock = true
                collectContent(item, finalTexts, images)
            }

            "image", "input_image", "image_url" -> {
                sawTypedBlock = true
                item?.let(::parseImage)?.let(images::add)
            }

            "tool-call", "tool_call", "tool-result", "tool_result" -> sawTypedBlock = true

            else -> collectContent(value, finalTexts, images)
        }
    }
    if (!sawTypedBlock && reasoningTexts.isEmpty()) return null
    return ExtractedAssistantContent(
        reasoningText = reasoningTexts.distinct().joinToString("").let(::cleanMessage).takeIf(String::isNotBlank),
        finalContent = ExtractedContent(
            text = finalTexts.distinct().joinToString("").let(::cleanMessage),
            images = images.distinct(),
        ),
    )
}

private data class ExtractedContent(
    val text: String,
    val images: List<ConversationImageReference>,
)

private fun extractContent(root: JSONObject, data: JSONObject): ExtractedContent {
    val candidates = sequenceOf(
        root.opt("text"),
        root.opt("delta"),
        data.opt("text"),
        data.opt("delta"),
        data.opt("content"),
        data.opt("message"),
    )
    val texts = mutableListOf<String>()
    val images = mutableListOf<ConversationImageReference>()
    candidates.forEach { value -> collectContent(value, texts, images) }
    return ExtractedContent(
        text = texts.distinct().joinToString(separator = "").let(::cleanMessage),
        images = images.distinct(),
    )
}

private fun extractStreamingContent(root: JSONObject, data: JSONObject): ExtractedContent {
    val candidates = sequenceOf(
        root.opt("chunk"),
        data.opt("chunk"),
        root.opt("text"),
        root.opt("delta"),
        data.opt("text"),
        data.opt("delta"),
        data.opt("content"),
        data.opt("message"),
    )
    val texts = mutableListOf<String>()
    val images = mutableListOf<ConversationImageReference>()
    candidates.forEach { value -> collectStreamingContent(value, texts, images) }
    return ExtractedContent(
        text = texts.distinct().joinToString(separator = "").normalizeStreamingText(),
        images = images.distinct(),
    )
}

private fun collectStreamingContent(
    value: Any?,
    texts: MutableList<String>,
    images: MutableList<ConversationImageReference>,
) {
    when (value) {
        is String -> if (value.isNotEmpty()) texts += value

        is JSONArray -> for (index in 0 until value.length()) collectStreamingContent(value.opt(index), texts, images)

        is JSONObject -> {
            val kind = firstString(value, "type", "kind")?.lowercase()
            if (kind == "image" || kind == "input_image" || kind == "image_url") {
                parseImage(value)?.let(images::add)
                return
            }
            sequenceOf(
                value.opt("chunk"),
                value.opt("text"),
                value.opt("delta"),
                value.opt("content"),
                value.opt("message"),
            ).forEach { child -> if (child !== value) collectStreamingContent(child, texts, images) }
        }
    }
}

private fun collectContent(value: Any?, texts: MutableList<String>, images: MutableList<ConversationImageReference>) {
    when (value) {
        is String -> if (value.isNotBlank()) texts += value

        is JSONArray -> for (index in 0 until value.length()) collectContent(value.opt(index), texts, images)

        is JSONObject -> {
            val kind = firstString(value, "type", "kind")?.lowercase()
            if (kind == "image" || kind == "input_image" || kind == "image_url") {
                parseImage(value)?.let(images::add)
                return
            }
            val nested = sequenceOf(value.opt("text"), value.opt("delta"), value.opt("content"), value.opt("message"))
            nested.forEach { child -> if (child !== value) collectContent(child, texts, images) }
        }
    }
}

private fun extractTextContent(value: Any?): String? {
    val texts = mutableListOf<String>()
    collectContent(value, texts, mutableListOf())
    return texts.joinToString(separator = "").let(::cleanMessage).takeIf(String::isNotBlank)
}

private fun parseImage(value: JSONObject): ConversationImageReference? {
    val nested = value.optJSONObject("image_url")
    val mediaType = firstString(value, "mediaType", "mimeType", "media_type")
        ?: firstString(nested, "mediaType", "mimeType", "media_type")
        ?: "application/octet-stream"
    val uri = firstString(value, "uri", "url", "ref", "reference")
        ?: firstString(nested, "uri", "url", "ref", "reference")
    val name = firstString(value, "name", "fileName", "filename")
    return ConversationImageReference(mediaType = mediaType, uri = uri, name = name)
}

private fun toolDescription(toolName: String?, data: JSONObject): String? {
    val arguments = when (val value = data.opt("arguments")) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }
    return when (toolName?.lowercase()) {
        "read", "web_fetch" -> firstString(arguments, "path", "file_path", "url")

        "grep", "glob", "web_search" -> firstString(arguments, "query", "pattern", "url")
            ?: arguments?.optJSONArray("queries")?.firstNonBlankString()

        "write", "edit" -> firstString(arguments, "path", "file_path")

        else -> firstString(arguments, "description", "summary", "reason")
    }
}

/** Maps the v3 allow-listed failure category without retaining the remote error payload. */
private fun parseDeclaredToolFailure(value: String?): ToolFailureKind? {
    val normalized = value?.lowercase() ?: return null
    return when {
        normalized.contains("cancel") -> ToolFailureKind.APPROVAL_CANCELLED
        normalized.contains("reject") || normalized.contains("den") -> ToolFailureKind.APPROVAL_REJECTED
        normalized.isBlank() -> null
        else -> ToolFailureKind.OTHER
    }
}

private fun parseDetailsRef(root: JSONObject, data: JSONObject): DshDetailsRef? {
    val ref = root.optJSONObject("detailRef")
        ?: root.optJSONObject("detailsRef")
        ?: data.optJSONObject("detailRef")
        ?: data.optJSONObject("detailsRef")
        ?: return null
    val seq = when (val value = ref.opt("seq")) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    } ?: return null
    val version = when (val value = ref.opt("version")) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    } ?: return null
    val field = ref.optString("field").takeIf { it.isNotBlank() }
    val historyEpoch = ref.opt("historyEpoch")?.takeUnless { it == JSONObject.NULL } as? String
    if (ref.has("historyEpoch") && historyEpoch.isNullOrBlank()) return null
    return runCatching { DshDetailsRef(seq = seq, version = version, field = field, historyEpoch = historyEpoch) }.getOrNull()
}

/**
 * Tool results can carry their ref on a nested `message.content` block. Keep that address so a
 * collapsed card can still open the bounded detail endpoint after normalizing the safe envelope.
 */
private fun parseToolDetailsRef(root: JSONObject, data: JSONObject): DshDetailsRef? {
    parseDetailsRef(root, data)?.let { return it }
    return findNestedToolDetailsRef(data)
}

private fun findNestedToolDetailsRef(value: Any?): DshDetailsRef? = when (value) {
    is JSONArray -> {
        for (index in 0 until value.length()) {
            findNestedToolDetailsRef(value.opt(index))?.let { return it }
        }
        null
    }

    is JSONObject -> {
        val type = firstString(value, "type", "kind")?.lowercase()
        val direct = parseDetailsRef(value, value)
        if (direct != null && (isToolContentType(type) || value.has("toolCallId") || value.has("tool_call_id") || isToolDetailField(direct.field))) {
            direct
        } else {
            sequenceOf(
                value.opt("message"),
                value.opt("content"),
                value.opt("chunk"),
                value.opt("delta"),
                value.opt("arguments"),
                value.opt("result"),
                value.opt("output"),
            ).firstNotNullOfOrNull(::findNestedToolDetailsRef)
        }
    }

    else -> null
}

private fun isToolContentType(type: String?): Boolean {
    if (type == null) return false
    return type in setOf(
        "tool-call",
        "tool-result",
        "tool_call",
        "tool_result",
        "tool-call-delta",
        "tool-result-delta",
        "tool_call_delta",
        "tool_result_delta",
    ) || type.startsWith("tool-call-") || type.startsWith("tool-result-") ||
        type.startsWith("tool_call_") || type.startsWith("tool_result_")
}

private fun isToolDetailField(field: String?): Boolean {
    val normalized = field?.lowercase() ?: return false
    return normalized == "tool.call" || normalized.startsWith("tool.call.") ||
        normalized == "tool.result" || normalized.startsWith("tool.result.") ||
        normalized.contains("tool-call-delta") || normalized.contains("tool_call_delta") ||
        normalized.matches(Regex("message\\.content\\.\\d+\\.arguments"))
}

private fun ParsedEvent.toolResultStatus(): String = if (toolFailureKind != null) "failed" else status ?: "completed"

private fun JSONArray.firstNonBlankString(): String? {
    for (index in 0 until length()) {
        optString(index).takeIf(String::isNotBlank)?.let { return it }
    }
    return null
}

private fun firstToolCallId(content: JSONArray): String? {
    for (index in 0 until content.length()) {
        val item = content.optJSONObject(index) ?: continue
        firstString(item, "toolCallId", "callId", "call_id", "id")?.let { return it }
    }
    return null
}

private fun firstString(json: JSONObject?, vararg keys: String): String? {
    if (json == null) return null
    keys.forEach { key ->
        val value = json.opt(key)
        if (value is String && value.isNotBlank()) return value
    }
    return null
}

private fun firstLong(json: JSONObject?, vararg keys: String): Long? {
    if (json == null) return null
    keys.forEach { key ->
        when (val value = json.opt(key)) {
            is Number -> return value.toLong()
            is String -> value.toLongOrNull()?.let { return it }
        }
    }
    return null
}

private fun cleanSummary(value: String): String = value
    .replace(Regex("[\\r\\n]+"), " ")
    .trim()
    .take(MAX_SUMMARY_CHARS)

private fun cleanMessage(value: String): String = value
    .replace("\r\n", "\n")
    .replace('\r', '\n')
    .trim()
    .take(MAX_MESSAGE_CHARS)

private fun String.normalizeStreamingText(): String = replace("\r\n", "\n").replace('\r', '\n').take(MAX_MESSAGE_CHARS)

private const val MAX_SUMMARY_CHARS = 480
private const val MAX_MESSAGE_CHARS = 64_000
private const val GENERIC_TURN_FAILURE = "会话执行失败，请查看主机状态后重试"

/**
 * Durable, non-message DSH events provided by the core and bundled plugins. They are understood
 * by the native client even when the conversation surface later chooses to hide metadata-only
 * rows. Third-party event types remain [ConversationItem.UnknownEvent] so incompatibilities are
 * never silently swallowed.
 */
private val KNOWN_DSH_ACTIVITY_EVENTS = setOf(
    "approval/asked",
    "approval/decided",
    "command/run",
    "command/done",
    "compaction/start",
    "compaction/end",
    "compaction/prune",
    "compaction/summary",
    "feedback/record",
    "goal/change",
    "hook/invoked",
    "hook/result",
    "llm/retry",
    "llm/retry-started",
    "schedule/change",
    "team/member",
    "team/task",
    "web/deepseek-search-llm-request",
)

private val KNOWN_DSH_METADATA_EVENTS = setOf(
    "model/selection",
    "agent-preset/selected",
    "agent/inbox/spliced",
    "approval/policy",
    "permission/preset",
    "plan/mode",
    "request/context",
    "request/header",
    "sandbox/mode",
    "session/end-seed",
    "session/title",
    "session/title-llm-request",
)
