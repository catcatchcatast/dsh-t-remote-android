package com.dsh.t.remote.ui.conversation


import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef

/** Ordered narrative fragments; cached bodies are never expanded inside the event projector. */
data class ConversationBodyPart(val text: String, val cachedBody: DshCachedTextBody? = null)

/**
 * v3 detail references remain in the safe conversation projection until a UI action loads the
 * complete body.
 */

/**
 * A reference to an image in a conversation. The parser deliberately never stores inline
 * image bytes; an adapter may resolve [uri] using the host-scoped attachment API later.
 */
data class ConversationImageReference(
    val mediaType: String,
    val uri: String? = null,
    val name: String? = null,
)

enum class ConversationTodoStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
}

data class ConversationTodoItem(
    val content: String,
    val status: ConversationTodoStatus,
)

enum class PromptDeliveryStatus {
    AWAITING_RECEIPT,
    ACKNOWLEDGED,
    UNKNOWN,
    REJECTED,
}

/** Safe semantic category for a failed tool result; raw tool output remains collapsed. */
enum class ToolFailureKind {
    APPROVAL_CANCELLED,
    APPROVAL_REJECTED,
    OTHER,
}

/**
 * A safe, UI-facing projection of one DSH history event.
 *
 * The model contains no raw event JSON. Unknown events are represented by [UnknownEvent] and
 * therefore cannot accidentally render a private plugin payload in a native conversation view.
 */
sealed interface ConversationItem {
    val key: String
    val eventType: String
    val seq: Long?

    data class UserMessage(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val text: String,
        val images: List<ConversationImageReference> = emptyList(),
        val deliveryStatus: PromptDeliveryStatus? = null,
        val bodyParts: List<ConversationBodyPart> = emptyList(),
    ) : ConversationItem

    data class AssistantMessage(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val text: String,
        val images: List<ConversationImageReference> = emptyList(),
        /** Last sequence included in this message after assistant chunks were merged. */
        val lastSeq: Long? = seq,
        /** True while this item was assembled from assistant/chunk events. */
        val isStreamingChunk: Boolean = false,
        val messageId: String? = null,
        val bodyParts: List<ConversationBodyPart> = emptyList(),
    ) : ConversationItem

    /** Model reasoning kept separate from the final assistant answer and collapsed by default. */
    data class Reasoning(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val text: String,
        val collapsed: Boolean = true,
        val bodyParts: List<ConversationBodyPart> = emptyList(),
    ) : ConversationItem

    /** Tool activity is collapsed by default; [summary] is intentionally allow-listed. */
    data class ToolCall(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val toolName: String,
        val status: String,
        val summary: String? = null,
        val detail: String? = null,
        val callId: String? = null,
        val failureKind: ToolFailureKind? = null,
        /** Large arguments/results are fetched from the v3 bounded detail endpoint on demand. */
        val detailRef: DshDetailsRef? = null,
        val detailLoaded: Boolean = detail != null && detailRef == null,
        val detailLoading: Boolean = false,
        val detailError: String? = null,
        val collapsed: Boolean = true,
    ) : ConversationItem

    /** System, diagnostic, turn and step events rendered as a short safe status line. */
    data class SystemSummary(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val summary: String,
    ) : ConversationItem

    /** One landed context-compaction checkpoint, correlated by the server's compaction id. */
    data class Compaction(
        override val key: String,
        override val eventType: String = "compaction/checkpoint",
        override val seq: Long?,
        val compactionId: String,
        val summary: String? = null,
        val shadowedItemCount: Int? = null,
        val shadowedTokenCount: Long? = null,
    ) : ConversationItem

    /** A durable turn failure rendered without retaining the server's raw error payload. */
    data class Failure(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val code: String?,
        val summary: String,
    ) : ConversationItem

    /** An event not understood by this native client; no payload or result is retained. */
    data class UnknownEvent(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val summary: String = "Unsupported event",
    ) : ConversationItem

    /** Basic child-agent projection. The child conversation can be loaded by a later adapter. */
    data class SubAgentCard(
        override val key: String,
        override val eventType: String,
        override val seq: Long?,
        val agentId: String,
        val name: String,
        val status: String,
        val summary: String? = null,
        val sessionId: String? = null,
    ) : ConversationItem
}
