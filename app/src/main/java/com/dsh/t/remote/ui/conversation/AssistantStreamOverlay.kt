package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshAssistantStreamAttempt
import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshAssistantStreamChunk
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshAssistantStreamOutcome
import com.dsh.t.remote.model.DshAssistantStreamTimedChunk
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionRef
import org.json.JSONObject

/** Exact runtime identity required before a cursorless assistant frame may affect a conversation. */
data class AssistantStreamPresentationKey(
    val ref: DshSessionRef,
    val generation: Long,
    val historyEpoch: String,
) {
    init {
        require(generation >= 0L) { "assistant-stream generation must not be negative" }
        require(historyEpoch.isNotBlank()) { "assistant-stream history epoch must not be blank" }
    }
}

/** Holds only the selected conversation's volatile presentation and fences session/generation/epoch changes. */
class AssistantStreamPresentationSlot {
    private data class Entry(
        val key: AssistantStreamPresentationKey,
        val overlay: AssistantStreamOverlay,
    )

    private var entry: Entry? = null

    fun install(key: AssistantStreamPresentationKey): AssistantStreamOverlay {
        val current = entry
        if (current == null || current.key != key) {
            entry = Entry(key, AssistantStreamOverlay())
        }
        return checkNotNull(entry).overlay
    }

    fun current(key: AssistantStreamPresentationKey): AssistantStreamOverlay? = entry
        ?.takeIf { it.key == key }
        ?.overlay

    fun installedKey(): AssistantStreamPresentationKey? = entry?.key

    fun clear() {
        entry = null
    }
}

/**
 * A pure in-memory fold for the official cursorless assistant stream. It synthesizes safe local
 * entries only for parsing; these entries never enter [ConversationHistoryAccumulator], a cache,
 * a cursor, or a notification path.
 */
class AssistantStreamOverlay {
    private data class Attempt(
        val attemptId: String,
        val startedAfterSeq: Long,
        val turn: Long,
        val step: Long,
        val nextIndex: Int,
        val stream: List<DshAssistantStreamTimedChunk>,
    ) {
        constructor(value: DshAssistantStreamAttempt) : this(
            attemptId = value.attemptId,
            startedAfterSeq = value.startedAfterSeq,
            turn = value.turn,
            step = value.step,
            nextIndex = value.nextIndex,
            stream = value.stream,
        )
    }

    private data class DurableSettlement(
        val seq: Long,
        val eventType: String,
        val turn: Long,
        val step: Long,
    )

    private data class PendingCommit(
        val attempt: Attempt,
        val outcome: DshAssistantStreamOutcome.Committed,
    )

    private var revision: Long? = null

    /** Kept through committed end until its durable row arrives, preventing a visible gap. */
    private var visibleAttempt: Attempt? = null
    private var pendingCommit: PendingCommit? = null

    /** A durable settlement is hidden only while its matching transient attempt is visible. */
    private var suppressedSettlement: DurableSettlement? = null

    val currentRevision: Long?
        get() = revision

    val hasVisibleAttempt: Boolean
        get() = visibleAttempt != null

    /** Adopts a compact history/reconnect snapshot unless it is older than the current revision. */
    fun replaceBaseline(baseline: DshAssistantStreamBaseline): Boolean {
        val currentRevision = revision
        if (currentRevision != null && baseline.revision < currentRevision) return false
        revision = baseline.revision
        visibleAttempt = baseline.activeAttempt?.let(::Attempt)
        pendingCommit = null
        suppressedSettlement = null
        return true
    }

    /** Applies one dense mux frame. A missing frame leaves the current safe snapshot unchanged. */
    fun acceptFrame(frame: DshAssistantStreamFrame): Boolean {
        if (frame is DshAssistantStreamFrame.Baseline) return replaceBaseline(frame.baseline)
        val currentRevision = revision ?: return false
        if (currentRevision == Long.MAX_VALUE || frame.revision != currentRevision + 1L) return false
        return when (frame) {
            is DshAssistantStreamFrame.Baseline -> error("baseline handled above")

            is DshAssistantStreamFrame.Start -> {
                if (visibleAttempt != null || pendingCommit != null) return false
                revision = frame.revision
                visibleAttempt = Attempt(
                    attemptId = frame.attemptId,
                    startedAfterSeq = frame.startedAfterSeq,
                    turn = frame.turn,
                    step = frame.step,
                    nextIndex = 0,
                    stream = emptyList(),
                )
                true
            }

            is DshAssistantStreamFrame.Chunk -> {
                val attempt = visibleAttempt ?: return false
                if (
                    pendingCommit != null ||
                    attempt.nextIndex == Int.MAX_VALUE ||
                    frame.attemptId != attempt.attemptId ||
                    frame.index != attempt.nextIndex
                ) {
                    return false
                }
                revision = frame.revision
                visibleAttempt = attempt.copy(
                    nextIndex = attempt.nextIndex + 1,
                    stream = attempt.stream + DshAssistantStreamTimedChunk(frame.time, frame.chunk),
                )
                true
            }

            is DshAssistantStreamFrame.End -> {
                val attempt = visibleAttempt ?: return false
                if (
                    pendingCommit != null ||
                    frame.attemptId != attempt.attemptId ||
                    frame.index != attempt.nextIndex
                ) {
                    return false
                }
                revision = frame.revision
                when (val outcome = frame.outcome) {
                    DshAssistantStreamOutcome.Abandoned -> clearPresentation()

                    is DshAssistantStreamOutcome.Committed -> {
                        val pending = suppressedSettlement
                        if (pending != null && pending.matches(outcome)) {
                            // The durable event was already stored at its real sequence. Releasing
                            // it now replaces the overlay at that original position without a copy.
                            clearPresentation()
                        } else {
                            suppressedSettlement = null
                            pendingCommit = PendingCommit(attempt, outcome)
                        }
                    }
                }
                true
            }
        }
    }

    /**
     * Stages a durable settlement while the matching attempt is visible, or releases a committed
     * overlay once that named durable event arrives after its end frame.
     */
    fun acceptDurable(entry: DshHistoryEntry): Boolean {
        val settlement = entry.toDurableSettlement() ?: return false
        val pending = pendingCommit
        if (pending != null) {
            if (!pending.attempt.matches(settlement) || !settlement.matches(pending.outcome)) return false
            clearPresentation()
            return true
        }

        val attempt = visibleAttempt ?: return false
        if (!attempt.matches(settlement)) return false
        if (suppressedSettlement == settlement) return false
        suppressedSettlement = settlement
        return true
    }

    /** Reconciles a history page that reached the UI before its live-stream baseline. */
    fun acceptDurables(entries: Iterable<DshHistoryEntry>): Boolean = entries.fold(false) { changed, entry ->
        acceptDurable(entry) || changed
    }

    /**
     * Uses the existing parser on an ephemeral list. The durable list is never mutated, and an
     * already-staged settlement is replaced in its original durable position.
     */
    fun mergeInto(durable: List<ConversationItem>): List<ConversationItem> {
        val transient = visibleItems()
        if (transient.isEmpty()) return durable
        val merged = durable.toMutableList()
        val suppressed = suppressedSettlement
        val insertion = if (suppressed != null) {
            val positions = merged.indices.filter { merged[it].seq == suppressed.seq }
            if (positions.isNotEmpty()) {
                val first = positions.first()
                positions.asReversed().forEach(merged::removeAt)
                first
            } else {
                insertionAfterStart(merged)
            }
        } else {
            insertionAfterStart(merged)
        }
        merged.addAll(insertion, transient)
        return merged
    }

    /** Exposed for focused tests and used only by [mergeInto]. */
    fun visibleItems(): List<ConversationItem> {
        val attempt = visibleAttempt ?: return emptyList()
        val entries = attempt.stream.mapIndexedNotNull { index, timed ->
            timed.toTransientEntry(attempt, index)
        }
        return ConversationHistoryParser.parse(entries)
    }

    private fun insertionAfterStart(items: List<ConversationItem>): Int {
        val attempt = visibleAttempt ?: return items.size
        return items.indexOfFirst { item ->
            val seq = item.seq
            seq != null && seq > attempt.startedAfterSeq
        }.takeIf { it >= 0 } ?: items.size
    }

    private fun clearPresentation() {
        visibleAttempt = null
        pendingCommit = null
        suppressedSettlement = null
    }

    private fun Attempt.matches(value: DurableSettlement): Boolean = value.seq > startedAfterSeq && value.turn == turn && value.step == step

    private fun DurableSettlement.matches(outcome: DshAssistantStreamOutcome.Committed): Boolean = seq == outcome.seq && eventType == outcome.eventType

    private fun DshHistoryEntry.toDurableSettlement(): DurableSettlement? = runCatching {
        val root = JSONObject(eventJson)
        val eventType = root.opt("type") as? String
            ?: return@runCatching null
        if (eventType !in DURABLE_SETTLEMENT_TYPES) return@runCatching null
        if (eventType == "assistant/message" && !root.hasAppendSurfaceOperation()) return@runCatching null
        val data = root.optJSONObject("data") ?: root.optJSONObject("body") ?: return@runCatching null
        DurableSettlement(
            seq = root.nonNegativeLong("seq") ?: return@runCatching null,
            eventType = eventType,
            turn = data.nonNegativeLong("turn") ?: return@runCatching null,
            step = data.nonNegativeLong("step") ?: return@runCatching null,
        )
    }.getOrNull()

    private fun JSONObject.hasAppendSurfaceOperation(): Boolean = when (val operation = opt("surfaceOp")) {
        is String -> operation == "append"
        is JSONObject -> operation.optString("op") == "append"
        else -> false
    }

    private fun JSONObject.nonNegativeLong(name: String): Long? {
        val value = opt(name) as? Number ?: return null
        val numeric = value.toDouble()
        val long = value.toLong()
        return long.takeIf { numeric.isFinite() && numeric == long.toDouble() && it >= 0L }
    }

    private fun DshAssistantStreamTimedChunk.toTransientEntry(
        attempt: Attempt,
        index: Int,
    ): DshHistoryEntry? {
        val identity = "assistant-stream:${attempt.attemptId}:$index"
        val event = JSONObject()
            .put("id", identity)
            .put("time", time)
        val data = when (val value = chunk) {
            is DshAssistantStreamChunk.Text -> {
                if (value.text.isBlank()) return null
                JSONObject().put(
                    "chunk",
                    JSONObject()
                        .put("type", "text-delta")
                        .put("text", value.text)
                        .also { block -> value.blockIndex?.let { block.put("index", it) } },
                )
            }

            is DshAssistantStreamChunk.Reasoning -> {
                if (value.text.isBlank()) return null
                JSONObject().put(
                    "chunk",
                    JSONObject()
                        .put("type", "reasoning-delta")
                        .put("text", value.text)
                        .also { block -> value.blockIndex?.let { block.put("index", it) } },
                )
            }

            is DshAssistantStreamChunk.ToolSummary -> JSONObject()
                .put("toolName", value.toolName ?: "tool")
                .put("status", "running")
                .put("summary", value.summary)
                .put("callId", identity)

            DshAssistantStreamChunk.Ignored -> return null
        }
        event.put(
            "type",
            if (chunk is DshAssistantStreamChunk.ToolSummary) "tool/call" else "assistant/chunk",
        )
        event.put("data", data)
        return DshHistoryEntry(eventJson = event.toString(), viewJson = null)
    }

    private companion object {
        val DURABLE_SETTLEMENT_TYPES = setOf("assistant/message", "assistant/attempt")
    }
}
