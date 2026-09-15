package com.dsh.t.remote.dsh


import com.dsh.t.remote.model.DshAcceptedResult
import com.dsh.t.remote.model.DshAgentPresetCatalog
import com.dsh.t.remote.model.DshAgentPresetSelection
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshArchivedSessions
import com.dsh.t.remote.model.DshAssistantStreamAttempt
import com.dsh.t.remote.model.DshAssistantStreamBaseline
import com.dsh.t.remote.model.DshAssistantStreamChunk
import com.dsh.t.remote.model.DshAssistantStreamFrame
import com.dsh.t.remote.model.DshAssistantStreamOutcome
import com.dsh.t.remote.model.DshAssistantStreamTimedChunk
import com.dsh.t.remote.model.DshCommandExecution
import com.dsh.t.remote.model.DshContentBlock
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshDirectoryCreateResult
import com.dsh.t.remote.model.DshDirectoryListing
import com.dsh.t.remote.model.DshGoalClearResult
import com.dsh.t.remote.model.DshGoalMutationResult
import com.dsh.t.remote.model.DshGoalRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.DshModelSelection
import com.dsh.t.remote.model.DshPromptPart
import com.dsh.t.remote.model.DshQueueAction
import com.dsh.t.remote.model.DshResponseResult
import com.dsh.t.remote.model.DshSessionAttachmentResult
import com.dsh.t.remote.model.DshSessionCreateResult
import com.dsh.t.remote.model.DshSessionDelta
import com.dsh.t.remote.model.DshSessionForkResult
import com.dsh.t.remote.model.DshSessionHistory
import com.dsh.t.remote.model.DshSessionModels
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionRenameResult
import com.dsh.t.remote.model.DshSessionSearchResult
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncV3Delta
import com.dsh.t.remote.model.DshSessionSyncV3Description
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.DshSessionSyncV3Event
import com.dsh.t.remote.model.DshSessionSyncV3HistoryPage
import com.dsh.t.remote.model.DshSessionSyncV3Snapshot
import com.dsh.t.remote.model.DshSubagentCatalog
import com.dsh.t.remote.model.DshSubagentHistory
import com.dsh.t.remote.model.DshSubagentMode
import com.dsh.t.remote.model.DshSubagentPromptReceipt
import com.dsh.t.remote.model.DshThinkingTranslationDescription
import com.dsh.t.remote.model.DshThinkingTranslationProjection
import com.dsh.t.remote.model.DshThinkingTranslationRequest
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceCreateResult
import com.dsh.t.remote.model.DshWorkspaceDeleteResult
import com.dsh.t.remote.model.DshWorkspaceList
import com.dsh.t.remote.model.DshWorkspaceOrder
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A transport-independent HTTP response. Implementations may use OkHttp, Cronet, or a test fake. */
data class HttpTransportResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/** Narrow HTTP seam: the implementation owns sockets, TLS, proxying, and cancellation. */
interface HttpTransport {
    suspend fun get(
        path: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpTransportResponse = throw UnsupportedOperationException("GET is not supported by this transport")

    suspend fun post(
        path: String,
        body: String,
        headers: Map<String, String> = mapOf("content-type" to "application/json"),
    ): HttpTransportResponse
}

/** Narrow SSE seam. Each emitted String is an arbitrary response chunk, not necessarily a line. */
interface SseTransport {
    fun open(path: String, headers: Map<String, String> = emptyMap()): Flow<String>
}

/** UUID generation is injected so request correlation is deterministic in unit tests. */
fun interface RpcIdGenerator {
    fun next(): String
}

/** Exact full-form request envelope sent to POST /api/<method>. */
data class DshClientRequestEnvelope(
    val rpcId: String,
    val method: String,
    val payloadJson: String,
) {
    fun toJson(): String = JSONObject()
        .put("type", "client-request")
        .put("rpcId", rpcId)
        .put("method", method)
        .put("payload", JSONObject(payloadJson))
        .toString()
}

/** Exact full-form server response; value and error retain their original JSON. */
data class DshServerResponseEnvelope(
    val rpcId: String,
    val ok: Boolean,
    val valueJson: String?,
    val error: DshApiError.Rpc?,
    val rawJson: String,
)

/** Carrier receipt returned by POST /api/respond. */
data class DshRpcReceipt(
    val accepted: Boolean,
    val reason: String? = null,
)

/** A parsed physical SSE event before its data is interpreted as a DSH server request. */
data class DshSseEvent(
    val event: String?,
    val id: String?,
    val data: String,
)

/** Safe native projection of one pending prompt occurrence. */
data class DshQueuedItem(
    val itemId: String,
    val placement: String,
    val text: String,
    val hasNonTextContent: Boolean,
)

/**
 * Known mux events are typed where the mobile surface needs routing; raw fields stay lossless.
 *
 */
sealed interface DshMuxEvent {
    val rpcId: String
    val method: String
    val payloadJson: String
    val rawJson: String

    data class SessionEvent(
        override val rpcId: String,
        val sessionId: String,
        val eventJson: String,
        val viewJson: String?,
        override val payloadJson: String,
        override val rawJson: String,
        /** The v3 history epoch that authenticated this frame, when the server supports it. */
        val historyEpoch: String? = null,
    ) : DshMuxEvent {
        override val method: String = "session/event"
    }

    data class SessionSubscribed(
        override val rpcId: String,
        val sessionId: String,
        val lastSeq: Long,
        override val payloadJson: String,
        override val rawJson: String,
        /** Epoch authenticated by this watermark; null is reserved for legacy mux frames. */
        val historyEpoch: String? = null,
    ) : DshMuxEvent {
        override val method: String = "session/subscribed"
    }

    data class ApprovalRequested(
        override val rpcId: String,
        val sessionId: String,
        val approvalId: String,
        val toolName: String,
        val callId: String?,
        val reason: String?,
        override val payloadJson: String,
        override val rawJson: String,
        /** Durable event sequence supplied by the Host when this control frame has one. */
        val originSeq: Long? = null,
    ) : DshMuxEvent {
        override val method: String = "approval/requested"
    }

    data class ApprovalResolved(
        override val rpcId: String,
        val sessionId: String,
        val approvalId: String,
        val outcome: String,
        override val payloadJson: String,
        override val rawJson: String,
    ) : DshMuxEvent {
        override val method: String = "approval/resolved"
    }

    data class QuestionRequested(
        override val rpcId: String,
        val sessionId: String,
        val questionsJson: String,
        override val payloadJson: String,
        override val rawJson: String,
        /** Durable event sequence supplied by the Host when this control frame has one. */
        val originSeq: Long? = null,
    ) : DshMuxEvent {
        override val method: String = "question/requested"
    }

    data class QuestionResolved(
        override val rpcId: String,
        val sessionId: String,
        val questionRpcId: String,
        override val payloadJson: String,
        override val rawJson: String,
    ) : DshMuxEvent {
        override val method: String = "question/resolved"
    }

    data class QueueSnapshot(
        override val rpcId: String,
        val sessionId: String,
        val items: List<DshQueuedItem>,
        override val payloadJson: String,
        override val rawJson: String,
    ) : DshMuxEvent {
        override val method: String = "session/queue"
    }

    /** A v3 stream error that is explicitly scoped to one session and can be retried locally. */
    data class SessionStreamFailure(
        override val rpcId: String,
        val sessionId: String,
        val failureKind: String,
        val action: String,
        val source: String?,
        override val payloadJson: String,
        override val rawJson: String,
    ) : DshMuxEvent {
        override val method: String = "session/stream-failure"
    }

    /** Cursorless, sanitized assistant presentation data; it is never a durable session event. */
    data class AssistantStream(
        override val rpcId: String,
        val sessionId: String,
        val historyEpoch: String,
        val frame: DshAssistantStreamFrame,
        override val payloadJson: String = "{}",
        override val rawJson: String = "{}",
    ) : DshMuxEvent {
        override val method: String = "session/assistant-stream"
    }

    data class Raw(
        override val rpcId: String,
        override val method: String,
        override val payloadJson: String,
        override val rawJson: String,
    ) : DshMuxEvent
}

/** Host-wide change notification used to refresh native workspace and session projections. */
data class DshHostEvent(
    val rpcId: String,
    val method: String,
    val payloadJson: String,
    val rawJson: String,
)

/**
 * Logical DSH API needed by the native mobile surface. The client is bound to one HostId;
 * DSH's wire payloads intentionally contain only host-local ids, while returned refs retain the
 * host scope so identical session ids on two hosts cannot collide in the app.
 */
interface DshMobileApi {
    val hostId: HostId

    suspend fun hostDescribe(): DshApiResult<DshHostDescription>

    suspend fun listWorkspaces(): DshApiResult<DshWorkspaceList>

    suspend fun createWorkspace(path: String): DshApiResult<DshWorkspaceCreateResult>

    /** Lists direct child directories on the target Host without local path joining. */
    suspend fun listDirectory(path: String? = null): DshApiResult<DshDirectoryListing>

    /** Creates one plain child directory on the target Host. */
    suspend fun createDirectory(path: String, name: String): DshApiResult<DshDirectoryCreateResult>

    suspend fun listSessions(cursor: String? = null): DshApiResult<List<DshSessionSummary>>

    suspend fun createSession(
        workspace: DshWorkspaceRef? = null,
        cwd: String? = null,
        sessionId: String? = null,
        agentPreset: String? = null,
    ): DshApiResult<DshSessionCreateResult>

    suspend fun searchSessions(query: String): DshApiResult<DshSessionSearchResult>

    suspend fun renameSession(session: DshSessionRef, title: String): DshApiResult<DshSessionRenameResult>

    suspend fun forkSession(session: DshSessionRef, atSeq: Int? = null): DshApiResult<DshSessionForkResult>

    suspend fun loadAttachment(session: DshSessionRef, attachmentId: String): DshApiResult<DshSessionAttachmentResult>

    suspend fun updateQueue(
        session: DshSessionRef,
        itemId: String,
        action: DshQueueAction,
    ): DshApiResult<DshAcceptedResult>

    suspend fun history(
        session: DshSessionRef,
        beforeSeq: Int? = null,
        maxMessages: Int? = null,
    ): DshApiResult<DshSessionHistory>

    /** Requests only events after the Host sequence already durably applied by the client. */
    suspend fun historyDelta(
        session: DshSessionRef,
        afterSeq: Long,
        maxEvents: Int? = null,
    ): DshApiResult<DshSessionDelta>

    suspend fun sessionSyncDescription(): DshApiResult<DshSessionSyncDescription>

    suspend fun sessionSyncSnapshot(): DshApiResult<DshSessionSyncSnapshot>

    /** Negotiates the independent read-only mobile-session-sync-v3 HTTP surface. */
    suspend fun sessionSyncV3Description(): DshApiResult<DshSessionSyncV3Description> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))

    suspend fun sessionSyncV3Snapshot(
        expectedHistoryEpoch: String? = null,
    ): DshApiResult<DshSessionSyncV3Snapshot> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))

    suspend fun sessionSyncV3Delta(
        session: DshSessionRef,
        afterSeq: Long,
        maxEvents: Int? = null,
        expectedHistoryEpoch: String? = null,
    ): DshApiResult<DshSessionSyncV3Delta> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))

    suspend fun sessionSyncV3History(
        session: DshSessionRef,
        beforeSeq: Long? = null,
        maxMessages: Int? = null,
        expectedHistoryEpoch: String? = null,
    ): DshApiResult<DshSessionSyncV3HistoryPage> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))

    /** The live v3 stream carries already-converted events, not mux/core RPC payloads. */
    fun sessionSyncV3Events(
        session: DshSessionRef? = null,
        sinceSeq: Long? = null,
        expectedHistoryEpoch: String? = null,
    ): Flow<DshSessionSyncV3Event> = flow {
        throw UnsupportedOperationException("mobile-session-sync-v3 is unavailable")
    }

    /** Fetches one UTF-8 detail chunk through the GET route; [limit] is capped at 64 KiB. */
    suspend fun sessionSyncV3Details(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int = 0,
        limit: Int = 64 * 1024,
        expectedHistoryEpoch: String? = ref.historyEpoch,
    ): DshApiResult<DshSessionSyncV3DetailChunk> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))

    /** POST equivalent for transports that cannot safely carry query parameters. */
    suspend fun sessionSyncV3DetailsPost(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int = 0,
        limit: Int = 64 * 1024,
        expectedHistoryEpoch: String? = ref.historyEpoch,
    ): DshApiResult<DshSessionSyncV3DetailChunk> = DshApiResult.Failure(DshApiError.Protocol("mobile-session-sync-v3 is unavailable"))
    suspend fun prompt(
        session: DshSessionRef,
        mode: String,
        content: List<DshPromptPart>,
        clientTimeZone: String? = null,
    ): DshApiResult<Boolean>

    /** Executes a Host slash command without degrading an unknown command into a model prompt. */
    suspend fun executeCommand(session: DshSessionRef, line: String): DshApiResult<DshCommandExecution>

    suspend fun cancel(session: DshSessionRef): DshApiResult<Boolean>

    suspend fun models(session: DshSessionRef): DshApiResult<DshSessionModels>

    suspend fun selectModel(
        session: DshSessionRef,
        selection: DshModelSelection,
    ): DshApiResult<DshModelSelection>

    suspend fun createGoal(
        session: DshSessionRef,
        objective: String,
        maxGoalRounds: Int? = null,
    ): DshApiResult<DshGoalMutationResult>

    suspend fun pauseGoal(session: DshSessionRef, ref: DshGoalRef): DshApiResult<DshGoalMutationResult>

    suspend fun resumeGoal(session: DshSessionRef, ref: DshGoalRef): DshApiResult<DshGoalMutationResult>

    suspend fun clearGoal(session: DshSessionRef, ref: DshGoalRef): DshApiResult<DshGoalClearResult>

    suspend fun renameWorkspace(workspace: DshWorkspaceRef, title: String): DshApiResult<DshWorkspace>

    suspend fun deleteWorkspace(workspace: DshWorkspaceRef): DshApiResult<DshWorkspaceDeleteResult>

    suspend fun insertWorkspaceBefore(
        workspace: DshWorkspaceRef,
        beforeWorkspace: DshWorkspaceRef? = null,
    ): DshApiResult<DshWorkspaceOrder>

    suspend fun insertSessionBefore(
        workspace: DshWorkspaceRef,
        session: DshSessionRef,
        beforeSession: DshSessionRef? = null,
    ): DshApiResult<DshWorkspace>

    suspend fun archiveSession(session: DshSessionRef): DshApiResult<DshArchivedSessions>

    suspend fun listSubagents(parentSession: DshSessionRef): DshApiResult<DshSubagentCatalog>

    suspend fun subagentHistory(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
        mode: DshSubagentMode,
        beforeSeq: Int? = null,
        maxMessages: Int? = null,
    ): DshApiResult<DshSubagentHistory>

    suspend fun subagentPrompt(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
        content: List<DshContentBlock>,
        clientTimeZone: String? = null,
    ): DshApiResult<DshSubagentPromptReceipt>

    suspend fun interruptSubagent(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
    ): DshApiResult<DshAcceptedResult>

    suspend fun listAgentPresets(): DshApiResult<DshAgentPresetCatalog>

    suspend fun selectAgentPreset(session: DshSessionRef, agentPreset: String): DshApiResult<DshAgentPresetSelection>

    // Compatibility aliases use the domain verbs while retaining explicit names above for UI code.
    suspend fun search(query: String): DshApiResult<DshSessionSearchResult> = searchSessions(query)
    suspend fun rename(session: DshSessionRef, title: String): DshApiResult<DshSessionRenameResult> = renameSession(session, title)
    suspend fun fork(session: DshSessionRef, atSeq: Int? = null): DshApiResult<DshSessionForkResult> = forkSession(session, atSeq)
    suspend fun attachment(session: DshSessionRef, attachmentId: String): DshApiResult<DshSessionAttachmentResult> = loadAttachment(session, attachmentId)

    suspend fun respond(rpcId: String, result: DshResponseResult): DshApiResult<DshRpcReceipt>

    /** Optional Host plugin; absence must never block the authoritative conversation. */
    suspend fun thinkingTranslationDescribe(): DshApiResult<DshThinkingTranslationDescription> = DshApiResult.Failure(DshApiError.Protocol("Thinking translation plugin is unavailable"))

    suspend fun translateThinking(
        request: DshThinkingTranslationRequest,
    ): DshApiResult<DshThinkingTranslationProjection> = DshApiResult.Failure(DshApiError.Protocol("Thinking translation plugin is unavailable"))

    fun muxEvents(): Flow<DshMuxEvent>

    fun hostEvents(): Flow<DshHostEvent>
}

/** SSE parser implementing the line-oriented event-stream contract without a network dependency. */
object DshSseParser {
    fun parse(chunks: Flow<String>): Flow<DshSseEvent> = flow {
        var buffer = ""
        var eventName: String? = null
        var eventId: String? = null
        val dataLines = mutableListOf<String>()

        suspend fun emitEvent() {
            if (dataLines.isNotEmpty()) {
                emit(DshSseEvent(eventName, eventId, dataLines.joinToString("\n")))
            }
            eventName = null
            eventId = null
            dataLines.clear()
        }

        suspend fun processLine(rawLine: String) {
            val line = rawLine.removeSuffix("\r")
            if (line.isEmpty()) {
                emitEvent()
                return
            }
            if (line.startsWith(":")) return
            val colon = line.indexOf(':')
            val field = if (colon >= 0) line.substring(0, colon) else line
            var value = if (colon >= 0) line.substring(colon + 1) else ""
            if (value.startsWith(' ')) value = value.substring(1)
            when (field) {
                "event" -> eventName = value
                "id" -> eventId = value
                "data" -> dataLines += value
                // retry and extension fields are intentionally ignored.
            }
        }

        chunks.collect { chunk ->
            buffer += chunk
            while (true) {
                val newline = buffer.indexOf('\n')
                if (newline < 0) break
                val line = buffer.substring(0, newline)
                buffer = buffer.substring(newline + 1)
                processLine(line)
            }
        }
        if (buffer.isNotEmpty()) processLine(buffer)
        emitEvent()
    }
}

/** Converts the full server-request carried by SSE data into a typed/forward-compatible mux event. */
object DshMuxEventParser {
    fun parse(event: DshSseEvent): DshMuxEvent? {
        val root = try {
            JSONObject(event.data)
        } catch (_: Exception) {
            return null
        }
        if (root.optString("type") != "server-request") return null
        val rpcId = root.optString("rpcId")
        val method = root.optString("method")
        if (rpcId.isBlank() || method.isBlank() || !root.has("payload")) return null
        val payload = root.optJSONObject("payload") ?: return null
        val payloadJson = payload.toString()
        val rawJson = root.toString()
        return when (method) {
            "session/event" -> DshMuxEvent.SessionEvent(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                eventJson = payload.optJSONObject("event")?.toString()
                    ?: payload.optJSONArray("event")?.toString()
                    ?: payload.opt("event")?.toString()
                    ?: return null,
                viewJson = payload.optJSONObject("view")?.toString(),
                payloadJson = payloadJson,
                rawJson = rawJson,
                historyEpoch = payload.optNullableString("historyEpoch"),
            )

            "session/subscribed" -> DshMuxEvent.SessionSubscribed(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                lastSeq = payload.optLong("lastSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE } ?: return null,
                payloadJson = payloadJson,
                rawJson = rawJson,
                historyEpoch = payload.optNullableString("historyEpoch"),
            )

            "approval/requested" -> DshMuxEvent.ApprovalRequested(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                approvalId = payload.optStringRequired("approvalId") ?: return null,
                toolName = payload.optStringRequired("toolName") ?: return null,
                callId = payload.optNullableString("callId"),
                reason = payload.optNullableString("reason"),
                payloadJson = payloadJson,
                rawJson = rawJson,
                originSeq = payload.optNullableLong("originSeq"),
            )

            "approval/resolved" -> DshMuxEvent.ApprovalResolved(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                approvalId = payload.optStringRequired("approvalId") ?: return null,
                outcome = payload.optStringRequired("outcome") ?: return null,
                payloadJson = payloadJson,
                rawJson = rawJson,
            )

            "question/requested" -> DshMuxEvent.QuestionRequested(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                questionsJson = payload.optJSONArray("questions")?.toString() ?: return null,
                payloadJson = payloadJson,
                rawJson = rawJson,
                originSeq = payload.optNullableLong("originSeq"),
            )

            "question/resolved" -> DshMuxEvent.QuestionResolved(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                questionRpcId = payload.optStringRequired("questionRpcId") ?: return null,
                payloadJson = payloadJson,
                rawJson = rawJson,
            )

            "session/queue" -> DshMuxEvent.QueueSnapshot(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                items = payload.optJSONArray("items")?.let(::parseQueueItems) ?: return null,
                payloadJson = payloadJson,
                rawJson = rawJson,
            )

            "session/assistant-stream" -> DshMuxEvent.AssistantStream(
                rpcId = rpcId,
                sessionId = payload.optStringRequired("sessionId") ?: return null,
                historyEpoch = payload.optStringRequired("historyEpoch") ?: return null,
                frame = payload.optJSONObject("frame")?.let(DshAssistantStreamParser::parseFrame) ?: return null,
            )

            else -> DshMuxEvent.Raw(rpcId, method, payloadJson, rawJson)
        }
    }

    private fun parseQueueItems(items: JSONArray): List<DshQueuedItem> = buildList {
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val itemId = item.optStringRequired("id") ?: continue
            val placement = item.optStringRequired("placement") ?: continue
            val content = item.optJSONObject("message")?.optJSONArray("content") ?: JSONArray()
            val text = buildList {
                for (contentIndex in 0 until content.length()) {
                    val block = content.optJSONObject(contentIndex) ?: continue
                    if (block.optString("type") == "text") add(block.optString("text"))
                }
            }.joinToString("\n")
            val hasNonText = (0 until content.length()).any { contentIndex ->
                content.optJSONObject(contentIndex)?.optString("type") != "text"
            }
            add(DshQueuedItem(itemId, placement, text, hasNonText))
        }
    }

    private fun JSONObject.optStringRequired(name: String): String? = optString(name).takeIf { it.isNotBlank() }

    private fun JSONObject.optNullableString(name: String): String? = if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    /** Parse an explicitly supplied non-negative origin sequence; never infer it from a watermark. */
    private fun JSONObject.optNullableLong(name: String): Long? = if (!has(name) || isNull(name)) {
        null
    } else {
        optLong(name, Long.MIN_VALUE).takeIf { it >= 0L }
    }
}

/** Parses only the safe subset of official assistant stream frames needed by the Android surface. */
object DshAssistantStreamParser {
    fun parseBaseline(value: JSONObject): DshAssistantStreamBaseline? {
        val revision = value.requiredLong("revision") ?: return null
        val activeAttempt = when {
            !value.has("activeAttempt") || value.isNull("activeAttempt") -> null
            else -> parseAttempt(value.optJSONObject("activeAttempt") ?: return null) ?: return null
        }
        return runCatching { DshAssistantStreamBaseline(revision, activeAttempt) }.getOrNull()
    }

    fun parseFrame(value: JSONObject): DshAssistantStreamFrame? = when (value.requiredString("type")) {
        "baseline" -> parseBaseline(value)?.let(DshAssistantStreamFrame::Baseline)

        "start" -> runCatching {
            DshAssistantStreamFrame.Start(
                revision = value.requiredLong("revision") ?: return null,
                attemptId = value.requiredString("attemptId") ?: return null,
                startedAfterSeq = value.requiredLong("startedAfterSeq") ?: return null,
                turn = value.requiredLong("turn") ?: return null,
                step = value.requiredLong("step") ?: return null,
            )
        }.getOrNull()

        "chunk" -> runCatching {
            DshAssistantStreamFrame.Chunk(
                revision = value.requiredLong("revision") ?: return null,
                attemptId = value.requiredString("attemptId") ?: return null,
                index = value.requiredInt("index") ?: return null,
                time = value.requiredLong("time") ?: return null,
                chunk = parseChunk(value.opt("chunk")) ?: return null,
            )
        }.getOrNull()

        "end" -> runCatching {
            DshAssistantStreamFrame.End(
                revision = value.requiredLong("revision") ?: return null,
                attemptId = value.requiredString("attemptId") ?: return null,
                index = value.requiredInt("index") ?: return null,
                outcome = parseOutcome(value.optJSONObject("outcome") ?: return null) ?: return null,
            )
        }.getOrNull()

        else -> null
    }

    private fun parseAttempt(value: JSONObject): DshAssistantStreamAttempt? {
        val stream = value.optJSONArray("stream") ?: return null
        val chunks = mutableListOf<DshAssistantStreamTimedChunk>()
        for (index in 0 until stream.length()) {
            val record = stream.optJSONObject(index) ?: return null
            if (record.requiredString("type") != "chunk") return null
            val time = record.requiredLong("time") ?: return null
            val chunk = parseChunk(record.opt("chunk")) ?: return null
            chunks += DshAssistantStreamTimedChunk(time, chunk)
        }
        return runCatching {
            DshAssistantStreamAttempt(
                attemptId = value.requiredString("attemptId") ?: return null,
                startedAfterSeq = value.requiredLong("startedAfterSeq") ?: return null,
                turn = value.requiredLong("turn") ?: return null,
                step = value.requiredLong("step") ?: return null,
                nextIndex = value.requiredInt("nextIndex") ?: return null,
                stream = chunks,
            )
        }.getOrNull()
    }

    private fun parseOutcome(value: JSONObject): DshAssistantStreamOutcome? = when (value.requiredString("kind")) {
        "committed" -> runCatching {
            DshAssistantStreamOutcome.Committed(
                eventType = value.requiredString("eventType") ?: return null,
                seq = value.requiredLong("seq") ?: return null,
            )
        }.getOrNull()

        "abandoned" -> DshAssistantStreamOutcome.Abandoned

        else -> null
    }

    /**
     * Converts only text, reasoning, and explicitly pre-sanitized tool summaries. Unknown and
     * tool-argument stream members remain visible to neither the model nor the UI state.
     */
    private fun parseChunk(value: Any?): DshAssistantStreamChunk? {
        val chunk = value as? JSONObject ?: return null
        val type = chunk.requiredString("type") ?: return DshAssistantStreamChunk.Ignored
        return when (type) {
            "text-delta" -> DshAssistantStreamChunk.Text(
                blockIndex = chunk.optionalLong("index"),
                text = chunk.requiredString("text", allowBlank = true) ?: return null,
            )

            "reasoning-delta" -> DshAssistantStreamChunk.Reasoning(
                blockIndex = chunk.optionalLong("index"),
                text = chunk.requiredString("text", allowBlank = true) ?: return null,
            )

            "tool-summary" -> DshAssistantStreamChunk.ToolSummary(
                toolName = chunk.optionalString("toolName") ?: chunk.optionalString("name"),
                summary = chunk.requiredString("summary") ?: return null,
            )

            else -> DshAssistantStreamChunk.Ignored
        }
    }

    private fun JSONObject.requiredString(name: String, allowBlank: Boolean = false): String? {
        if (!has(name) || isNull(name)) return null
        val value = opt(name) as? String ?: return null
        return value.takeIf { allowBlank || it.isNotBlank() }
    }

    private fun JSONObject.optionalString(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return (opt(name) as? String)?.takeIf(String::isNotBlank)
    }

    private fun JSONObject.requiredLong(name: String): Long? = optionalLong(name)

    private fun JSONObject.optionalLong(name: String): Long? {
        if (!has(name) || isNull(name)) return null
        val number = opt(name) as? Number ?: return null
        val double = number.toDouble()
        return number.toLong().takeIf { double.isFinite() && double == it.toDouble() }
    }

    private fun JSONObject.requiredInt(name: String): Int? {
        val value = optionalLong(name) ?: return null
        return value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
    }
}

object DshHostEventParser {
    fun parse(event: DshSseEvent): DshHostEvent? {
        val root = try {
            JSONObject(event.data)
        } catch (_: Exception) {
            return null
        }
        if (root.optString("type") != "server-request") return null
        val rpcId = root.optString("rpcId")
        val method = root.optString("method")
        val payload = root.optJSONObject("payload") ?: return null
        if (rpcId.isBlank() || method.isBlank()) return null
        return DshHostEvent(rpcId, method, payload.toString(), root.toString())
    }
}

internal fun JSONObject.toMapForJson(): Map<String, Any?> {
    val result = linkedMapOf<String, Any?>()
    keys().forEach { key ->
        result[key] = when (val value = opt(key)) {
            JSONObject.NULL -> null
            is JSONObject -> value.toMapForJson()
            is JSONArray -> value.toListForJson()
            else -> value
        }
    }
    return result
}

internal fun JSONArray.toListForJson(): List<Any?> = buildList(length()) {
    for (index in 0 until length()) {
        add(
            when (val value = opt(index)) {
                JSONObject.NULL -> null
                is JSONObject -> value.toMapForJson()
                is JSONArray -> value.toListForJson()
                else -> value
            },
        )
    }
}

internal fun jsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL

    is JSONObject -> value

    is JSONArray -> value

    is Map<*, *> -> JSONObject().apply {
        value.forEach { (key, item) ->
            require(key is String) { "JSON object keys must be strings" }
            put(key, jsonValue(item))
        }
    }

    is Iterable<*> -> JSONArray().apply { value.forEach { put(jsonValue(it)) } }

    else -> value
}

internal fun jsonObject(values: Map<String, Any?>): JSONObject = JSONObject().apply {
    values.forEach { (key, value) -> put(key, jsonValue(value)) }
}

internal fun jsonString(value: Any?): String = jsonValue(value).toString()

internal fun errorResult(error: DshApiError): DshApiResult.Failure = DshApiResult.Failure(error)

internal fun defaultRpcIdGenerator(): RpcIdGenerator = RpcIdGenerator { UUID.randomUUID().toString() }
