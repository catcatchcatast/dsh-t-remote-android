package com.dsh.t.remote.model

/** Stable identity for one remote DSH host. */
@JvmInline
value class HostId(val value: String) {
    init {
        require(value.isNotBlank()) { "hostId must not be blank" }
    }
}

/** A session identity is scoped by [HostId], never globally by sessionId alone. */
data class DshSessionRef(
    val hostId: HostId,
    val sessionId: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
    }
}

/** A workspace identity is scoped by [HostId]. */
data class DshWorkspaceRef(
    val hostId: HostId,
    val workspaceId: String,
) {
    init {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
    }
}

/** A terminal identity is scoped by [HostId]. */
data class HostTerminalRef(
    val hostId: HostId,
    val terminalId: String,
) {
    init {
        require(terminalId.isNotBlank()) { "terminalId must not be blank" }
    }
}

/** A server request identity is scoped by [HostId]. */
data class HostRpcRef(
    val hostId: HostId,
    val rpcId: String,
) {
    init {
        require(rpcId.isNotBlank()) { "rpcId must not be blank" }
    }
}

/** How the Android client reaches the SSH host. */
sealed interface ConnectionRoute {
    /** A stable Tailscale peer identity; the resolver supplies its current address. */
    data class TailnetPeer(val peerStableId: String) : ConnectionRoute {
        init {
            require(peerStableId.isNotBlank()) { "peerStableId must not be blank" }
        }
    }

    /** A normal TCP SSH endpoint, optionally reachable through a local tunnel. */
    data class Direct(val host: String, val port: Int = 22) : ConnectionRoute {
        init {
            require(host.isNotBlank()) { "host must not be blank" }
            require(port in 1..65535) { "port must be between 1 and 65535" }
        }
    }
}

/** Persisted connection settings for one host. */
data class HostProfile(
    val hostId: HostId,
    val displayName: String,
    val route: ConnectionRoute,
    val sshUsername: String,
    val dshPort: Int = 3080,
) {
    init {
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(sshUsername.isNotBlank()) { "sshUsername must not be blank" }
        require(dshPort in 1..65535) { "dshPort must be between 1 and 65535" }
    }
}

/** Coarse connection state exposed to the UI. */
enum class HostState {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    RECONNECTING,
    ONLINE,
    INCOMPATIBLE,
    ERROR,
}

/** Official host.describe snapshot plus optional remote-host extension fields. */
data class DshHostDescription(
    val version: String,
    val cwd: String,
    val provider: String?,
    val model: String?,
    val attachedSessions: Int,
    val home: String,
    val canOpenPath: Boolean,
    /** Optional fields supplied by remote-host extensions, but not by older official DSH builds. */
    val protocolVersion: Int? = null,
    val installationId: String? = null,
    val platform: String? = null,
    val capabilities: List<String> = emptyList(),
)

data class DshWorkspace(
    val ref: DshWorkspaceRef,
    val path: String,
    val title: String,
    val sessionRefs: List<DshSessionRef>,
    val createdAt: String,
    val updatedAt: String,
    /** Complete host payload for forward-compatible fields. */
    val rawJson: String,
)

data class DshWorkspaceList(
    val items: List<DshWorkspace>,
    val archivedSessionIds: List<String>,
)

data class DshWorkspaceCreateResult(
    val workspace: DshWorkspace,
    val created: Boolean,
)

data class DshSessionSummary(
    val ref: DshSessionRef,
    val updatedAt: Long,
    val running: Boolean,
    val blank: Boolean,
    val parentSessionId: String?,
    val origin: String?,
    val cwd: String?,
    val agentPreset: String?,
    /** Complete host payload for forward-compatible fields. */
    val rawJson: String,
)

data class DshSessionCreateResult(
    val ref: DshSessionRef,
    val agentPreset: String?,
)

data class DshModelSelection(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null,
)

data class DshModelOption(
    val provider: String,
    val providerName: String,
    val model: String,
    val modelName: String,
    val reasoningEfforts: List<String> = emptyList(),
    val defaultReasoningEffort: String? = null,
)

data class DshSessionModels(
    val current: DshModelSelection,
    val routable: Boolean,
    val options: List<DshModelOption>,
)

data class DshHistoryEntry(
    val eventJson: String,
    val viewJson: String?,
)


/** A safe, process-local assistant-stream baseline returned with the current history window. */
data class DshAssistantStreamBaseline(
    val revision: Long,
    val activeAttempt: DshAssistantStreamAttempt? = null,
) {
    init {
        require(revision >= 0L) { "assistant-stream revision must not be negative" }
    }
}

/** One active assistant attempt reconstructed from a history or reconnect baseline. */
data class DshAssistantStreamAttempt(
    val attemptId: String,
    val startedAfterSeq: Long,
    val turn: Long,
    val step: Long,
    val nextIndex: Int,
    val stream: List<DshAssistantStreamTimedChunk>,
) {
    init {
        require(attemptId.isNotBlank()) { "assistant-stream attempt id must not be blank" }
        require(startedAfterSeq >= -1L) { "assistant-stream start cursor must be at least -1" }
        require(turn >= 0L) { "assistant-stream turn must not be negative" }
        require(step >= 0L) { "assistant-stream step must not be negative" }
        require(nextIndex >= 0) { "assistant-stream next index must not be negative" }
        require(stream.size == nextIndex) { "assistant-stream baseline must contain every chunk" }
    }
}

/** A safe typed subset of one model stream chunk. Tool arguments never enter this model. */
sealed interface DshAssistantStreamChunk {
    val blockIndex: Long?

    data class Text(
        override val blockIndex: Long?,
        val text: String,
    ) : DshAssistantStreamChunk {
        init {
            require(blockIndex == null || blockIndex >= 0L) { "assistant-stream block index must not be negative" }
        }
    }

    data class Reasoning(
        override val blockIndex: Long?,
        val text: String,
    ) : DshAssistantStreamChunk {
        init {
            require(blockIndex == null || blockIndex >= 0L) { "assistant-stream block index must not be negative" }
        }
    }

    /** A pre-sanitized tool activity label, with no call arguments or result payload. */
    data class ToolSummary(
        val toolName: String?,
        val summary: String,
    ) : DshAssistantStreamChunk {
        override val blockIndex: Long? = null
    }

    /** A valid non-visible stream member such as usage or a block boundary. */
    data object Ignored : DshAssistantStreamChunk {
        override val blockIndex: Long? = null
    }
}

data class DshAssistantStreamTimedChunk(
    val time: Long,
    val chunk: DshAssistantStreamChunk,
) {
    init {
        require(time >= 0L) { "assistant-stream time must not be negative" }
    }
}

sealed interface DshAssistantStreamOutcome {
    data class Committed(
        val eventType: String,
        val seq: Long,
    ) : DshAssistantStreamOutcome {
        init {
            require(eventType == "assistant/message" || eventType == "assistant/attempt") {
                "assistant-stream settlement type is invalid"
            }
            require(seq >= 0L) { "assistant-stream settlement sequence must not be negative" }
        }
    }

    data object Abandoned : DshAssistantStreamOutcome
}

/** Cursorless live assistant frame delivered through the mux channel. */
sealed interface DshAssistantStreamFrame {
    val revision: Long

    data class Baseline(
        val baseline: DshAssistantStreamBaseline,
    ) : DshAssistantStreamFrame {
        override val revision: Long = baseline.revision
    }

    data class Start(
        override val revision: Long,
        val attemptId: String,
        val startedAfterSeq: Long,
        val turn: Long,
        val step: Long,
    ) : DshAssistantStreamFrame {
        init {
            require(revision >= 0L) { "assistant-stream revision must not be negative" }
            require(attemptId.isNotBlank()) { "assistant-stream attempt id must not be blank" }
            require(startedAfterSeq >= -1L) { "assistant-stream start cursor must be at least -1" }
            require(turn >= 0L) { "assistant-stream turn must not be negative" }
            require(step >= 0L) { "assistant-stream step must not be negative" }
        }
    }

    data class Chunk(
        override val revision: Long,
        val attemptId: String,
        val index: Int,
        val time: Long,
        val chunk: DshAssistantStreamChunk,
    ) : DshAssistantStreamFrame {
        init {
            require(revision >= 0L) { "assistant-stream revision must not be negative" }
            require(attemptId.isNotBlank()) { "assistant-stream attempt id must not be blank" }
            require(index >= 0) { "assistant-stream index must not be negative" }
            require(time >= 0L) { "assistant-stream time must not be negative" }
        }
    }

    data class End(
        override val revision: Long,
        val attemptId: String,
        val index: Int,
        val outcome: DshAssistantStreamOutcome,
    ) : DshAssistantStreamFrame {
        init {
            require(revision >= 0L) { "assistant-stream revision must not be negative" }
            require(attemptId.isNotBlank()) { "assistant-stream attempt id must not be blank" }
            require(index >= 0) { "assistant-stream index must not be negative" }
        }
    }
}

data class DshSessionHistory(
    val entries: List<DshHistoryEntry>,
    val hasMore: Boolean,
    val projectionsJson: String?,
    /** Bound only for v3 responses; cached durable entries never depend on it. */
    val historyEpoch: String? = null,
    /** Volatile companion state that must not be persisted with [entries]. */
    val assistantStream: DshAssistantStreamBaseline? = null,
)

/** Host-ordered history increment after the last sequence durably applied by this client. */
data class DshSessionDelta(
    val entries: List<DshHistoryEntry>,
    val acknowledgedSeq: Long,
    val firstSeq: Long?,
    val throughSeq: Long,
    val lastSeq: Long,
    val caughtUp: Boolean,
    val scanLimitReached: Boolean = false,
    val projectionsJson: String?,
)

data class DshSessionSyncDescription(
    val protocolVersion: Int,
    val capability: String,
    val maxEvents: Int,
    val scanPageMessages: Int,
    val maxScanPages: Int,
    /** The stable history namespace selected by the mobile-sync negotiation. */
    val historyEpoch: String = DSH_HISTORY_EPOCH_LEGACY,
    val historyEpochMode: String = DSH_HISTORY_EPOCH_MODE_LEGACY,
)

data class DshSessionSyncSnapshotItem(
    val ref: DshSessionRef,
    val lastSeq: Long,
    val authoritative: Boolean = true,
)

data class DshSessionSyncSnapshot(
    val protocolVersion: Int,
    val snapshotId: String,
    val observedAt: Long,
    val sessions: List<DshSessionSyncSnapshotItem>,
    val partial: Boolean = false,
    val historyEpoch: String = DSH_HISTORY_EPOCH_LEGACY,
    val historyEpochMode: String = DSH_HISTORY_EPOCH_MODE_LEGACY,
)

/** One bounded content-search hit. The session id is always returned host-scoped. */
data class DshSessionSearchItem(
    val ref: DshSessionRef,
    val snippet: String,
)

data class DshSessionSearchResult(
    val items: List<DshSessionSearchItem>,
    val hasMore: Boolean,
)

data class DshSessionRenameResult(
    val title: String,
    val seq: Int,
)

data class DshSessionForkResult(
    val ref: DshSessionRef,
) {
    val sessionId: String get() = ref.sessionId
}

/** Durable attachment metadata returned after the host authorizes a session reference. */
data class DshAttachmentRef(
    val attachmentId: String,
    val mediaType: String,
    val bytes: Int,
    val width: Int,
    val height: Int,
    val name: String?,
)

data class DshSessionAttachmentResult(
    val attachment: DshAttachmentRef,
    /** Base64-encoded attachment bytes as carried by the DSH API. */
    val data: String,
)

/** A forward-compatible content block for queue and subagent operations. */
data class DshContentBlock(
    val type: String,
    val fields: Map<String, Any?> = emptyMap(),
) {
    init {
        require(type.isNotBlank()) { "content block type must not be blank" }
    }

    companion object {
        fun text(text: String): DshContentBlock = DshContentBlock("text", mapOf("text" to text))
        fun image(mediaType: String, data: String, name: String? = null): DshContentBlock = DshContentBlock(
            "image",
            linkedMapOf<String, Any?>("mediaType" to mediaType, "data" to data).apply {
                if (name != null) put("name", name)
            },
        )
    }
}

sealed interface DshQueueAction {
    data class Edit(val content: List<DshContentBlock>) : DshQueueAction
    data object Remove : DshQueueAction
    data object Steer : DshQueueAction
}

data class DshAcceptedResult(val accepted: Boolean)

/** Admission and durable outcome returned by the Host slash-command carrier. */
data class DshCommandExecution(
    val matched: Boolean,
    val commandId: String? = null,
    val outcomeKind: String? = null,
    val text: String? = null,
) {
    val succeeded: Boolean
        get() = matched && outcomeKind == "success"
}

data class DshGoalRef(
    val id: String,
    val revision: Int,
)

data class DshGoalMutationResult(val ref: DshGoalRef)

data class DshGoalClearResult(val cleared: Boolean)

data class DshWorkspaceDeleteResult(val deleted: Boolean)

data class DshWorkspaceOrder(
    val workspaceRefs: List<DshWorkspaceRef>,
)

data class DshArchivedSessions(
    val sessionRefs: List<DshSessionRef>,
)

/** A directory row returned by the target Host; clients never join path segments locally. */
data class DshDirectoryEntry(
    val name: String,
    val path: String,
    val hidden: Boolean,
)

data class DshDirectoryListing(
    val path: String,
    val home: String,
    val crumbs: List<DshDirectoryEntry>,
    val entries: List<DshDirectoryEntry>,
    val truncated: Boolean,
)

data class DshDirectoryCreateResult(val path: String)

enum class DshSubagentMode {
    ONE_SHOT,
    CONTINUABLE,
}

enum class DshSubagentActivity {
    RUNNING,
    INACTIVE,
}

sealed interface DshSubagentListEntry {
    val ref: DshSessionRef

    data class Child(
        override val ref: DshSessionRef,
        val mode: DshSubagentMode,
        val activity: DshSubagentActivity,
        val hasChildren: Boolean,
        val label: String?,
    ) : DshSubagentListEntry

    data class Diagnostic(
        override val ref: DshSessionRef,
        val reason: String,
    ) : DshSubagentListEntry
}

data class DshSubagentCatalog(
    val entries: List<DshSubagentListEntry>,
    val parentAvailable: Boolean,
)

data class DshSubagentHistory(
    val history: DshSessionHistory,
) {
    val entries: List<DshHistoryEntry> get() = history.entries
    val hasMore: Boolean get() = history.hasMore
    val projectionsJson: String? get() = history.projectionsJson
}

data class DshSubagentPromptReceipt(val messageId: String)

data class DshAgentPreset(
    val id: String,
    val trust: String,
    val isDefault: Boolean,
    val name: String?,
    val description: String?,
    val broken: String?,
)

data class DshAgentPresetCatalog(
    val presets: List<DshAgentPreset>,
    val authorable: Boolean,
    val hasDocument: Boolean,
)

data class DshAgentPresetSelection(val agentPreset: String)

sealed interface DshPromptPart {
    data class Text(val text: String) : DshPromptPart {
        init {
            require(text.isNotEmpty()) { "prompt text must not be empty" }
        }
    }

    data class Image(
        val mediaType: String,
        val data: String,
        val name: String? = null,
    ) : DshPromptPart {
        init {
            require(mediaType.isNotBlank()) { "mediaType must not be blank" }
            require(data.isNotEmpty()) { "image data must not be empty" }
        }
    }
}

sealed interface DshResponseResult {
    data class Success(val value: Map<String, Any?> = emptyMap()) : DshResponseResult

    data class Failure(
        val code: String,
        val message: String,
        val details: Map<String, Any?> = emptyMap(),
    ) : DshResponseResult {
        init {
            require(code.isNotBlank()) { "error code must not be blank" }
            require(message.isNotBlank()) { "error message must not be blank" }
        }
    }
}


/** Business or carrier failure. Raw JSON is retained for diagnostics without re-encoding it. */
sealed interface DshApiError {
    data class Rpc(
        val code: String,
        val message: String,
        val detailsJson: String,
        val responseJson: String,
        /** Fixed client operation name; it never contains request payload or resource identifiers. */
        val operation: String? = null,
    ) : DshApiError

    data class Transport(
        val statusCode: Int? = null,
        val message: String,
        val cause: Throwable? = null,
        /** Fixed client operation name. It must never contain user supplied content. */
        val operation: String? = null,
        /** Fixed HTTP route. It must never contain query parameters or resource identifiers. */
        val path: String? = null,
    ) : DshApiError

    data class Protocol(
        val message: String,
        val responseJson: String? = null,
    ) : DshApiError

    data class HostMismatch(
        val expected: HostId,
        val actual: HostId,
    ) : DshApiError
}

sealed interface DshApiResult<out T> {
    data class Success<T>(
        val value: T,
        /** The exact server envelope received, when this was a unary RPC. */
        val rawEnvelope: String? = null,
    ) : DshApiResult<T>

    data class Failure(val error: DshApiError) : DshApiResult<Nothing>
}

const val DSH_HISTORY_EPOCH_CAPABILITY = "history-epoch-v1"
const val DSH_HISTORY_EPOCH_LEGACY = "legacy"
const val DSH_HISTORY_EPOCH_MODE = "epoch"
const val DSH_HISTORY_EPOCH_MODE_LEGACY = "legacy"

/*
 * v3 mobile-session-sync models are transport-owned and intentionally separate from the v2
 * RPC envelope.
 */

data class DshSessionSyncV3Description(
    val protocolVersion: Int,
    val capability: String,
    val maxRequestBytes: Int,
    val maxEvents: Int,
    val maxBytes: Int,
    val maxInlineBytes: Int,
    val maxDetailChunkBytes: Int,
    val maxHistoryPages: Int,
    /** Includes [DSH_HISTORY_EPOCH_CAPABILITY] only when every history response is epoch-bound. */
    val capabilities: List<String> = emptyList(),
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
)

data class DshSessionSyncV3SnapshotItem(
    val ref: DshSessionRef,
    val lastSeq: Long? = null,
    val authoritative: Boolean = true,
    val unknown: Boolean = false,
)

data class DshSessionSyncV3Snapshot(
    val protocolVersion: Int,
    val snapshotId: String,
    val observedAt: Long,
    val partial: Boolean = false,
    val sessions: List<DshSessionSyncV3SnapshotItem>,
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
)


/** One converted v3 event; [bodyJson] contains only the plugin's allow-listed body. */
data class DshSessionSyncV3Event(
    val sessionId: String,
    val seq: Long? = null,
    val time: Long? = null,
    val type: String,
    val bodyJson: String? = null,
    /** Repeated on every v3 stream frame once the history-baseline control frame is received. */
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
) {
    init {
        require(type.isNotBlank()) { "event type must not be blank" }
        require(sessionId.isNotBlank() || type in V3_GLOBAL_CONTROL_EVENT_TYPES) {
            "sessionId must not be blank"
        }
    }

    /** Converts v3 wire data into the one native history model used by v2 and the UI. */
    fun toHistoryEntry(): DshHistoryEntry {
        val event = org.json.JSONObject()
            .put("type", type)
        seq?.let { event.put("seq", it) }
        time?.let { event.put("time", it) }
        val body = bodyJson?.let { raw ->
            runCatching { org.json.JSONTokener(raw).nextValue() as? org.json.JSONObject }.getOrNull()
        }
        val native = normalizeV3NativeData(type, body)
        native?.let {
            it.data.optJSONObject("surfaceOp")?.let { operation ->
                event.put("surfaceOp", operation)
                it.data.remove("surfaceOp")
            }
            if (type in setOf("user/message", "assistant/message", "tool/result")) {
                // Read before native normalization: user/tool projections rebuild their data object.
                body?.optJSONArray("sourceEventSeqs")?.let { sources ->
                    event.put("sourceEventSeqs", sources)
                }
                body?.opt("surfaceOp")?.takeUnless { operation ->
                    operation == org.json.JSONObject.NULL
                }?.let { operation -> event.put("surfaceOp", operation) }
                it.data.remove("sourceEventSeqs")
                it.data.remove("surfaceOp")
            }
            event.put("data", it.data)
        }
        return DshHistoryEntry(eventJson = event.toString(), viewJson = native?.viewJson?.toString())
    }
}

/** Global v3 controls are the only mobile stream frames permitted without a session identity. */
internal val V3_GLOBAL_CONTROL_EVENT_TYPES = setOf(
    "control/history-baseline",
    "control/workspace-baseline",
    "control/workspace-archived",
    "control/workspace-update",
    "control/baseline-required",
    "control/stream-error",
    "control/stream-overflow",
)

/**
 * Projects the plugin's allow-listed v3 body into the existing v2 `data`/`view` semantics. This
 * keeps notification gates and session projections on one native event model without copying
 * unknown payloads.
 */
private data class DshV3NativeData(
    val data: org.json.JSONObject,
    val viewJson: org.json.JSONObject? = null,
)

private fun normalizeV3NativeData(type: String, body: org.json.JSONObject?): DshV3NativeData? {
    if (body == null) return null
    val data = org.json.JSONObject(body.toString())
    return when (type) {
        "user/message" -> {
            val message = body.optJSONObject("message")
            if (message == null) {
                DshV3NativeData(data)
            } else {
                val native = org.json.JSONObject().put("message", message)
                val source = message.optJSONObject("source")
                if (source?.optString("kind") == "plugin" &&
                    source.optString("plugin") == "compact" &&
                    source.optString("compactionId").isNotBlank()
                ) {
                    native.put("surfaceOp", org.json.JSONObject().put("op", "replace"))
                }
                DshV3NativeData(native)
            }
        }

        "assistant/message", "assistant/chunk", "todo/write",
        "plan/mode", "permission/preset", "sandbox/mode", "approval/policy",
        "turn/start", "turn/end", "step/start", "step/end", "session/end-seed",
        "command/run", "command/done", "request/context",
        -> {
            if (type == "todo/write") normalizeTodos(data)
            if (type == "request/context") normalizeContext(data)
            DshV3NativeData(data)
        }

        "goal/change" -> DshV3NativeData(normalizeGoalChange(data))

        "compaction/start", "compaction/end", "compaction/summary", "compaction/prune" ->
            DshV3NativeData(normalizeCompaction(type, data))

        "subagent/update" -> DshV3NativeData(normalizeSubagent(data))

        "request/header" -> DshV3NativeData(normalizeHeader(data))

        "tool/call", "tool/result" -> {
            val view = data.optJSONObject("summary")?.let { summary ->
                org.json.JSONObject()
                    .put("for", if (type == "tool/result") "result" else "call")
                    .put("view", summary)
            }
            normalizeToolSummary(data)
            DshV3NativeData(data, view)
        }

        "approval/asked", "approval/decided" -> DshV3NativeData(normalizeApproval(data))

        else -> null
    }.takeUnless { it?.data?.length() == 0 }
}

private fun normalizeToolSummary(data: org.json.JSONObject) {
    val summary = data.optJSONObject("summary") ?: return
    val text = listOf("description", "title", "signal", "card", "kind")
        .asSequence()
        .mapNotNull { key -> summary.optString(key).takeIf { it.isNotBlank() } }
        .firstOrNull()
    if (text == null) data.remove("summary") else data.put("summary", text)
}

private fun normalizeApproval(data: org.json.JSONObject): org.json.JSONObject {
    val approvalId = data.optString("approvalId").takeIf { it.isNotBlank() }
    if (approvalId != null) data.put("id", approvalId)
    val reason = data.optJSONObject("reason")
    if (reason != null) {
        val preview = reason.optString("text").takeIf { it.isNotBlank() }
            ?: reason.optString("preview").takeIf { it.isNotBlank() }
        if (preview != null) data.put("reason", preview) else data.remove("reason")
        reason.optJSONObject("detailRef")?.let { data.put("detailRef", it) }
    }
    return data
}

private fun normalizeHeader(data: org.json.JSONObject): org.json.JSONObject {
    val config = org.json.JSONObject()
    data.optJSONObject("model")?.let { model ->
        listOf("provider", "model", "reasoningEffort").forEach { key ->
            model.optString(key).takeIf { it.isNotBlank() }?.let { config.put(key, it) }
        }
        val temperature = model.opt("temperature")
        if (temperature is Number && temperature.toDouble().isFinite()) {
            config.put("temperature", temperature)
        }
        val maxTokens = model.opt("maxTokens")
        if (maxTokens is Number && maxTokens.toDouble().isFinite() &&
            maxTokens.toDouble() >= 0.0 && maxTokens.toDouble() == maxTokens.toLong().toDouble()
        ) {
            config.put("maxTokens", maxTokens.toLong())
        }
        model.optJSONArray("stop")?.let { stop ->
            val safeStop = org.json.JSONArray()
            for (index in 0 until stop.length()) {
                stop.optString(index).takeIf { it.isNotBlank() }?.let { safeStop.put(it.take(256)) }
            }
            if (safeStop.length() > 0) config.put("stop", safeStop)
        }
    }
    val header = org.json.JSONObject()
    if (config.length() > 0) header.put("config", config)
    data.optJSONObject("adapterDefaults")?.let { defaults ->
        val safeDefaults = org.json.JSONObject()
        if (defaults.optBoolean("reasoningEffort", false)) safeDefaults.put("reasoningEffort", true)
        if (defaults.optBoolean("maxTokens", false)) safeDefaults.put("maxTokens", true)
        if (safeDefaults.length() > 0) header.put("adapterDefaults", safeDefaults)
    }
    if (header.length() > 0) data.put("header", header)
    return data
}

private fun normalizeContext(data: org.json.JSONObject) {
    val model = data.optJSONObject("model") ?: return
    listOf("provider", "model", "contextWindow").forEach { key ->
        if (model.has(key)) data.put(key, model.opt(key))
    }
}

private fun normalizeTodos(data: org.json.JSONObject) {
    val todos = data.optJSONArray("todos") ?: return
    for (index in 0 until todos.length()) {
        val item = todos.optJSONObject(index) ?: continue
        if (!item.has("content")) {
            item.optString("text").takeIf { it.isNotBlank() }?.let { item.put("content", it) }
                ?: item.optString("preview").takeIf { it.isNotBlank() }?.let { item.put("content", it) }
        }
    }
}

private fun normalizeGoalChange(data: org.json.JSONObject): org.json.JSONObject {
    val result = org.json.JSONObject()
    listOf("kind", "version", "operation", "roundsStarted", "createdAt", "updatedAt", "clearedAt")
        .forEach { key ->
            data.opt(key)?.takeUnless { it == org.json.JSONObject.NULL }?.let { value ->
                when (value) {
                    is String -> result.put(key, value.take(1024))
                    is Number -> if (value.toDouble().isFinite()) result.put(key, value)
                }
            }
        }
    listOf("goal", "cleared").forEach { key ->
        data.optJSONObject(key)?.let { value -> result.put(key, normalizeGoalObject(value)) }
    }
    return result
}

private fun normalizeGoalObject(value: org.json.JSONObject): org.json.JSONObject {
    val result = org.json.JSONObject()
    listOf("id", "objective", "phase", "status", "createdAt", "updatedAt", "revision", "maxGoalRounds", "maxRounds")
        .forEach { key ->
            value.opt(key)?.takeUnless { it == org.json.JSONObject.NULL }?.let { item ->
                when (item) {
                    is String -> result.put(key, item.take(1024))
                    is Number -> if (item.toDouble().isFinite()) result.put(key, item)
                }
            }
        }
    if (!result.has("phase")) {
        value.optString("status").takeIf { it.isNotBlank() }?.let { result.put("phase", it) }
    }
    value.optJSONObject("blockedReason")?.let { blocked ->
        val safe = org.json.JSONObject()
        listOf("code", "message").forEach { key ->
            blocked.optString(key).takeIf { it.isNotBlank() }?.let { safe.put(key, it.take(1024)) }
        }
        if (safe.length() > 0) result.put("blockedReason", safe)
    }
    return result
}

private fun normalizeCompaction(type: String, data: org.json.JSONObject): org.json.JSONObject {
    val result = org.json.JSONObject()
    listOf("compactionId", "sourceCommandId", "provider", "model").forEach { key ->
        data.optString(key).takeIf { it.isNotBlank() }?.let { result.put(key, it.take(512)) }
    }
    data.optJSONObject("source")?.optString("compactionId")
        ?.takeIf { it.isNotBlank() }
        ?.let { result.put("compactionId", it.take(256)) }
    listOf("turn", "maxTokens").forEach { key ->
        data.opt(key).takeUnless { it == org.json.JSONObject.NULL }?.let { value ->
            if (value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0) {
                result.put(key, value)
            }
        }
    }
    if (type == "compaction/end") {
        data.optString("failureKind").takeIf { it.isNotBlank() }?.let { result.put("failureKind", it.take(96)) }
    }
    if (type == "compaction/summary" || type == "compaction/prune") {
        if (type == "compaction/summary") {
            normalizeCompactionSummary(data.opt("summary"))?.let { result.put("summary", it) }
        }
        normalizeNonNegativeLongArray(data.optJSONArray("shadowedSeqs"))?.let { result.put("shadowedSeqs", it) }
        data.opt("shadowedTokenCount").takeUnless { it == org.json.JSONObject.NULL }?.let { value ->
            if (value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0) {
                result.put("shadowedTokenCount", value)
            }
        }
    }
    return result
}

private fun normalizeCompactionSummary(value: Any?): org.json.JSONArray? {
    val output = org.json.JSONArray()
    fun append(item: Any?) {
        when (item) {
            is String -> if (item.isNotBlank()) {
                output.put(org.json.JSONObject().put("type", "text").put("text", item))
            }

            is org.json.JSONArray -> for (index in 0 until item.length()) append(item.opt(index))

            is org.json.JSONObject -> {
                val type = item.optString("type").takeIf { it == "text" || it == "reasoning" }
                val text = item.optString("text").takeIf { it.isNotBlank() }
                if (type != null && text != null) {
                    output.put(org.json.JSONObject().put("type", type).put("text", text))
                } else {
                    append(item.opt("content"))
                    append(item.opt("message"))
                    append(item.opt("text"))
                }
            }
        }
    }
    append(value)
    return output.takeIf { it.length() > 0 }
}

private fun normalizeNonNegativeLongArray(value: org.json.JSONArray?): org.json.JSONArray? {
    if (value == null) return null
    val output = org.json.JSONArray()
    for (index in 0 until value.length()) {
        val item = value.opt(index)
        if (item is Number && item.toDouble().isFinite() && item.toDouble() >= 0.0 &&
            item.toDouble() == item.toLong().toDouble()
        ) {
            output.put(item.toLong())
        }
    }
    return output.takeIf { it.length() > 0 }
}

private fun normalizeSubagent(data: org.json.JSONObject): org.json.JSONObject {
    val result = org.json.JSONObject()
    listOf("agentId", "name", "status", "sessionId", "childSessionId").forEach { key ->
        data.optString(key).takeIf { it.isNotBlank() }?.let { result.put(key, it.take(512)) }
    }
    val summary = data.opt("summary")
    val text = when (summary) {
        is String -> summary

        is org.json.JSONObject -> summary.optString("text").takeIf { it.isNotBlank() }
            ?: summary.optString("preview").takeIf { it.isNotBlank() }

        else -> null
    }
    text?.let { result.put("summary", it) }
    return result
}

data class DshSessionSyncV3Delta(
    val sessionId: String,
    val acknowledgedSeq: Long,
    val firstSeq: Long? = null,
    val throughSeq: Long,
    val lastSeq: Long? = null,
    val lastSeqKnown: Boolean = lastSeq != null,
    val caughtUp: Boolean,
    val scanLimitReached: Boolean = false,
    val hasMore: Boolean = false,
    /** Allow-listed session projections returned alongside the event page. */
    val projectionsJson: String? = null,
    val events: List<DshSessionSyncV3Event>,
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
)

data class DshSessionSyncV3HistoryPage(
    val sessionId: String,
    val hasMore: Boolean,
    val nextBeforeSeq: Long? = null,
    val lastSeq: Long? = null,
    val lastSeqKnown: Boolean = lastSeq != null,
    /** Allow-listed session projections returned alongside the history page. */
    val projectionsJson: String? = null,
    val events: List<DshSessionSyncV3Event>,
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
    /** Optional current live-attempt baseline requested with a newest-history read. */
    val assistantStream: DshAssistantStreamBaseline? = null,
)

/** Address of a bounded detail body, never an opaque server URL or file path. */
data class DshDetailsRef(
    val seq: Long,
    val version: Int,
    val field: String? = null,
    /** Detail addresses are valid only in the history epoch that emitted them. */
    val historyEpoch: String? = null,
) {
    init {
        require(seq >= 0L) { "detail sequence must not be negative" }
        require(version >= 0) { "detail version must not be negative" }
        require(field == null || field.isNotBlank()) { "detail field must not be blank" }
        require(historyEpoch == null || historyEpoch.isNotBlank()) { "detail history epoch must not be blank" }
    }
}

typealias DshToolDetailsRef = DshDetailsRef

data class DshSessionSyncV3DetailChunk(
    val sessionId: String,
    val ref: DshDetailsRef,
    val offset: Int,
    val limit: Int,
    val text: String,
    val contentType: String? = null,
    val totalBytes: Int? = null,
    val nextOffset: Int? = null,
    val hasMore: Boolean = nextOffset != null,
    val historyEpoch: String? = null,
    val historyEpochMode: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(offset >= 0) { "detail offset must not be negative" }
        require(limit in 1..(64 * 1024)) { "detail limit must be between 1 and 64 KiB" }
        require(text.toByteArray(Charsets.UTF_8).size <= 64 * 1024) { "detail response exceeds 64 KiB" }
    }
}

enum class DshSessionSyncMode {
    V3,
    LEGACY_V2,
}

data class DshSessionSyncNegotiation(
    val mode: DshSessionSyncMode,
    val v3: DshSessionSyncV3Description? = null,
    val v2: DshSessionSyncDescription? = null,
    val legacyReason: String? = null,
    val historyEpoch: String = DSH_HISTORY_EPOCH_LEGACY,
    val historyEpochMode: String = DSH_HISTORY_EPOCH_MODE_LEGACY,
    val requiresHistoryEpoch: Boolean = false,
)
