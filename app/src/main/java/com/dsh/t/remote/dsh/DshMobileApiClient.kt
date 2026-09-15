package com.dsh.t.remote.dsh

import com.dsh.t.remote.model.DshAcceptedResult
import com.dsh.t.remote.model.DshAgentPreset
import com.dsh.t.remote.model.DshAgentPresetCatalog
import com.dsh.t.remote.model.DshAgentPresetSelection
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshArchivedSessions
import com.dsh.t.remote.model.DshCommandExecution
import com.dsh.t.remote.model.DshContentBlock
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshDirectoryCreateResult
import com.dsh.t.remote.model.DshDirectoryEntry
import com.dsh.t.remote.model.DshDirectoryListing
import com.dsh.t.remote.model.DshGoalClearResult
import com.dsh.t.remote.model.DshGoalMutationResult
import com.dsh.t.remote.model.DshGoalRef
import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshHostDescription
import com.dsh.t.remote.model.DshModelOption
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
import com.dsh.t.remote.model.DshSessionSearchItem
import com.dsh.t.remote.model.DshSessionSearchResult
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshSessionSyncDescription
import com.dsh.t.remote.model.DshSessionSyncSnapshot
import com.dsh.t.remote.model.DshSessionSyncSnapshotItem
import com.dsh.t.remote.model.DshSessionSyncV3Delta
import com.dsh.t.remote.model.DshSessionSyncV3Description
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.DshSessionSyncV3Event
import com.dsh.t.remote.model.DshSessionSyncV3HistoryPage
import com.dsh.t.remote.model.DshSessionSyncV3Snapshot
import com.dsh.t.remote.model.DshSessionSyncV3SnapshotItem
import com.dsh.t.remote.model.DshSubagentActivity
import com.dsh.t.remote.model.DshSubagentCatalog
import com.dsh.t.remote.model.DshSubagentHistory
import com.dsh.t.remote.model.DshSubagentListEntry
import com.dsh.t.remote.model.DshSubagentMode
import com.dsh.t.remote.model.DshSubagentPromptReceipt
import com.dsh.t.remote.model.DshThinkingTranslationDescription
import com.dsh.t.remote.model.DshThinkingTranslationProjection
import com.dsh.t.remote.model.DshThinkingTranslationRef
import com.dsh.t.remote.model.DshThinkingTranslationRequest
import com.dsh.t.remote.model.DshThinkingTranslationSegment
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceCreateResult
import com.dsh.t.remote.model.DshWorkspaceDeleteResult
import com.dsh.t.remote.model.DshWorkspaceList
import com.dsh.t.remote.model.DshWorkspaceOrder
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.model.V3_GLOBAL_CONTROL_EVENT_TYPES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val MOBILE_SESSION_SYNC_DESCRIBE_PATH = "/api/mobile.sessionSyncDescribe"
private const val MOBILE_SESSION_V3_BASE_PATH = "/api/mobile/v3"
private const val MOBILE_SESSION_V3_DESCRIBE_PATH = "$MOBILE_SESSION_V3_BASE_PATH/describe"
private const val MOBILE_SESSION_V3_SNAPSHOT_PATH = "$MOBILE_SESSION_V3_BASE_PATH/snapshot"
private const val MOBILE_SESSION_V3_DELTA_PATH = "$MOBILE_SESSION_V3_BASE_PATH/delta"
private const val MOBILE_SESSION_V3_HISTORY_PATH = "$MOBILE_SESSION_V3_BASE_PATH/history"
private const val MOBILE_SESSION_V3_EVENTS_PATH = "$MOBILE_SESSION_V3_BASE_PATH/events"
private const val MOBILE_SESSION_V3_DETAILS_PATH = "$MOBILE_SESSION_V3_BASE_PATH/details"

private const val MOBILE_SESSION_V3_HISTORY_EPOCH_HEADER = "x-dsh-history-epoch"

private const val MOBILE_SESSION_V3_MAX_DETAIL_BYTES = 64 * 1024
/**
 * Transport-injected DSH client. It deliberately has no HTTP implementation dependency: Android
 * can supply OkHttp/Cronet later, while tests use a recording fake.
 */
class DshMobileApiClient(
    override val hostId: HostId,
    private val http: HttpTransport,
    private val sse: SseTransport,
    private val parsingDispatcher: CoroutineDispatcher,
    private val rpcIds: RpcIdGenerator = defaultRpcIdGenerator(),
    private val diagnosticObserver: DshApiDiagnosticObserver = DshApiDiagnosticObserver {},
) : DshMobileApi {
    override suspend fun thinkingTranslationDescribe(): DshApiResult<DshThinkingTranslationDescription> {
        val operation = "thinkingTranslation.describe"
        val path = "/api/thinkingTranslation.describe"
        val startedAt = System.nanoTime()
        val response = try {
            http.get(path)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(operation, "GET", path, startedAt, message = "translation describe failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            return transportFailure(
                operation = operation,
                httpMethod = "GET",
                path = path,
                startedAt = startedAt,
                message = "translation plugin unavailable",
                statusCode = response.statusCode,
            )
        }
        return try {
            val root = JSONObject(response.body)
            val limits = root.getJSONObject("limits")
            DshApiResult.Success(
                DshThinkingTranslationDescription(
                    protocolVersion = root.getInt("protocolVersion"),
                    enabled = root.getBoolean("enabled"),
                    targetLanguage = root.getString("targetLanguage"),
                    providerFingerprint = root.getString("provider"),
                    maxSegmentChars = limits.getInt("maxSegmentChars"),
                    maxSegments = limits.getInt("maxSegments"),
                ),
            )
        } catch (error: Throwable) {
            errorResult(DshApiError.Protocol("invalid translation description: ${error.message}", response.body))
        }
    }

    override suspend fun translateThinking(
        request: DshThinkingTranslationRequest,
    ): DshApiResult<DshThinkingTranslationProjection> {
        if (request.reference.sessionId.isBlank()) {
            return errorResult(DshApiError.Protocol("translation sessionId must not be blank"))
        }
        val operation = "thinkingTranslation.translate"
        val path = "/api/thinkingTranslation.translate"
        val body = translationRequestJson(request).toString()
        val startedAt = System.nanoTime()
        val response = try {
            http.post(path, body)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(operation, "POST", path, startedAt, message = "translation request failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            return transportFailure(
                operation = operation,
                httpMethod = "POST",
                path = path,
                startedAt = startedAt,
                message = "translation request rejected",
                statusCode = response.statusCode,
            )
        }
        return try {
            val root = JSONObject(response.body)
            val reference = root.getJSONObject("reference").toTranslationRef()
            val translations = root.getJSONArray("translations").let { rows ->
                List(rows.length()) { index -> rows.getJSONObject(index).toTranslationSegment() }
            }
            DshApiResult.Success(
                DshThinkingTranslationProjection(
                    reference = reference,
                    targetLanguage = root.getString("targetLanguage"),
                    providerFingerprint = root.getString("providerFingerprint"),
                    translations = translations,
                    cacheHit = root.optBoolean("cacheHit", false),
                ),
            )
        } catch (error: Throwable) {
            errorResult(DshApiError.Protocol("invalid translation response: ${error.message}", response.body))
        }
    }

    override suspend fun sessionSyncDescription(): DshApiResult<DshSessionSyncDescription> {
        val operation = "mobile.sessionSyncDescribe"
        val path = MOBILE_SESSION_SYNC_DESCRIBE_PATH
        val startedAt = System.nanoTime()
        val response = try {
            http.get(path)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            return transportFailure(
                operation = operation,
                httpMethod = "GET",
                path = path,
                startedAt = startedAt,
                message = error.message ?: "session sync describe failed",
                cause = error,
            )
        }
        if (response.statusCode !in 200..299) {
            return transportFailure(
                operation = operation,
                httpMethod = "GET",
                path = path,
                startedAt = startedAt,
                statusCode = response.statusCode,
                message = "session sync plugin unavailable",
            )
        }
        return try {
            val root = JSONObjectReader(response.body)
            val limits = JSONObjectReader(root.objectOrValueJson("limits"))
            DshApiResult.Success(
                DshSessionSyncDescription(
                    protocolVersion = root.int("protocolVersion"),
                    capability = root.string("capability"),
                    maxEvents = limits.int("maxEvents"),
                    scanPageMessages = limits.int("scanPageMessages"),
                    maxScanPages = limits.int("maxScanPages"),
                ),
                response.body,
            )
        } catch (error: Throwable) {
            errorResult(DshApiError.Protocol(error.message ?: "invalid session sync description"))
        }
    }

    override suspend fun sessionSyncSnapshot(): DshApiResult<DshSessionSyncSnapshot> = unary("mobile.sessionSyncSnapshot", emptyMap()) { value ->
        val root = JSONObjectReader(value)
        DshSessionSyncSnapshot(
            protocolVersion = root.int("protocolVersion"),
            snapshotId = root.string("snapshotId"),
            observedAt = root.long("observedAt"),
            partial = root.optionalBoolean("partial") ?: false,
            sessions = root.arrayJson("sessions").map { itemJson ->
                val item = JSONObjectReader(itemJson)
                DshSessionSyncSnapshotItem(
                    ref = DshSessionRef(hostId, item.string("sessionId")),
                    lastSeq = item.optionalLong("lastSeq") ?: -1L,
                    authoritative = item.nullableString("baseline") != "unknown" && item.optionalLong("lastSeq") != null,
                )
            },
        )
    }

    override suspend fun sessionSyncV3Description(): DshApiResult<DshSessionSyncV3Description> {
        val raw = when (val result = v3GetRaw("mobile.v3.describe", MOBILE_SESSION_V3_DESCRIBE_PATH)) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(raw.value, decoder = ::decodeV3Description)
    }

    override suspend fun sessionSyncV3Snapshot(
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3Snapshot> {
        val raw = when (
            val result = v3PostRaw(
                "mobile.v3.snapshot",
                MOBILE_SESSION_V3_SNAPSHOT_PATH,
                JSONObject().toString(),
                expectedHistoryEpoch,
            )
        ) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(
            raw = raw.value,
            expectedHistoryEpoch = expectedHistoryEpoch,
            decoder = { value -> decodeV3Snapshot(value, hostId) },
            historyEpochOf = { it.historyEpoch },
        )
    }

    override suspend fun sessionSyncV3Delta(
        session: DshSessionRef,
        afterSeq: Long,
        maxEvents: Int?,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3Delta> {
        verifySession(session)?.let { return it }
        if (afterSeq < -1L) return errorResult(DshApiError.Protocol("afterSeq must be at least -1"))
        if (maxEvents != null && maxEvents !in 1..128) {
            return errorResult(DshApiError.Protocol("maxEvents must be between 1 and 128"))
        }
        val payload = linkedMapOf<String, Any?>("sessionId" to session.sessionId, "afterSeq" to afterSeq).apply {
            maxEvents?.let { put("maxEvents", it) }
        }
        val raw = when (
            val result = v3PostRaw(
                "mobile.v3.delta",
                MOBILE_SESSION_V3_DELTA_PATH,
                jsonObject(payload).toString(),
                expectedHistoryEpoch,
            )
        ) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(
            raw = raw.value,
            expectedHistoryEpoch = expectedHistoryEpoch,
            decoder = { value -> decodeV3Delta(value, session.sessionId) },
            historyEpochOf = { it.historyEpoch },
        )
    }

    override suspend fun sessionSyncV3History(
        session: DshSessionRef,
        beforeSeq: Long?,
        maxMessages: Int?,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3HistoryPage> {
        verifySession(session)?.let { return it }
        if (beforeSeq != null && beforeSeq < 0L) return errorResult(DshApiError.Protocol("beforeSeq must be non-negative"))
        if (maxMessages != null && maxMessages !in 1..128) {
            return errorResult(DshApiError.Protocol("maxMessages must be between 1 and 128"))
        }
        val payload = linkedMapOf<String, Any?>("sessionId" to session.sessionId).apply {
            beforeSeq?.let { put("beforeSeq", it) }
            maxMessages?.let { put("maxMessages", it) }
        }
        val raw = when (
            val result = v3PostRaw(
                "mobile.v3.history",
                MOBILE_SESSION_V3_HISTORY_PATH,
                jsonObject(payload).toString(),
                expectedHistoryEpoch,
            )
        ) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(
            raw = raw.value,
            expectedHistoryEpoch = expectedHistoryEpoch,
            decoder = { value -> decodeV3History(value, session.sessionId) },
            historyEpochOf = { it.historyEpoch },
        )
    }

    override fun sessionSyncV3Events(
        session: DshSessionRef?,
        sinceSeq: Long?,
        expectedHistoryEpoch: String?,
    ): Flow<DshSessionSyncV3Event> {
        if (session != null && session.hostId != hostId) {
            return flow { throw DshHostMismatchException(hostId, session.hostId) }
        }
        if (sinceSeq != null && sinceSeq < -1L) {
            return flow { throw IllegalArgumentException("sinceSeq must be at least -1") }
        }
        val path = buildString {
            append(MOBILE_SESSION_V3_EVENTS_PATH)
            val query = buildList {
                session?.sessionId?.let { add("sessionId=${urlEncode(it)}") }
                sinceSeq?.let { add("sinceSeq=$it") }
            }
            if (query.isNotEmpty()) append('?').append(query.joinToString("&"))
        }
        return DshSseParser.parse(sse.open(path, v3Headers(emptyMap(), expectedHistoryEpoch))).let { events ->
            flow {
                events.collect { event ->
                    try {
                        val decoded = decodeV3EventEnvelope(event.data)
                        requireExpectedHistoryEpoch(expectedHistoryEpoch, decoded.historyEpoch)
                        emit(decoded)
                    } catch (error: DshHistoryEpochException) {
                        throw MobileSyncReadException(DshApiError.Protocol(error.code))
                    }
                }
                // A live v3 stream must terminate with an explicit control event. Treating a
                // clean transport EOF as success would leave the coordinator falsely online.
                throw v3EventProtocolError("event stream ended without control")
            }
        }
    }

    override suspend fun sessionSyncV3Details(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int,
        limit: Int,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3DetailChunk> {
        verifySession(session)?.let { return it }
        validateDetailWindow(offset, limit)?.let { return it }
        val path = buildString {
            append(MOBILE_SESSION_V3_DETAILS_PATH)
            append('?')
            append("sessionId=").append(urlEncode(session.sessionId))
            append("&seq=").append(ref.seq)
            append("&version=").append(ref.version)
            ref.field?.let { append("&field=").append(urlEncode(it)) }
            append("&offset=").append(offset)
            append("&limit=").append(limit)
        }
        val raw = when (val result = v3GetRaw("mobile.v3.details", path, expectedHistoryEpoch)) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(
            raw = raw.value,
            expectedHistoryEpoch = expectedHistoryEpoch,
            decoder = { value -> decodeV3DetailChunk(value, session.sessionId, ref, offset, limit) },
            historyEpochOf = { it.historyEpoch },
        )
    }

    override suspend fun sessionSyncV3DetailsPost(
        session: DshSessionRef,
        ref: DshDetailsRef,
        offset: Int,
        limit: Int,
        expectedHistoryEpoch: String?,
    ): DshApiResult<DshSessionSyncV3DetailChunk> {
        verifySession(session)?.let { return it }
        validateDetailWindow(offset, limit)?.let { return it }
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to session.sessionId,
            "seq" to ref.seq,
            "version" to ref.version,
            "offset" to offset,
            "limit" to limit,
        ).apply { ref.field?.let { put("field", it) } }
        val raw = when (
            val result = v3PostRaw(
                "mobile.v3.details",
                MOBILE_SESSION_V3_DETAILS_PATH,
                jsonObject(payload).toString(),
                expectedHistoryEpoch,
            )
        ) {
            is DshApiResult.Failure -> return result
            is DshApiResult.Success -> result
        }
        return decodeV3(
            raw = raw.value,
            expectedHistoryEpoch = expectedHistoryEpoch,
            decoder = { value -> decodeV3DetailChunk(value, session.sessionId, ref, offset, limit) },
            historyEpochOf = { it.historyEpoch },
        )
    }

    private suspend fun v3GetRaw(
        operation: String,
        path: String,
        expectedHistoryEpoch: String? = null,
    ): DshApiResult<V3RawResponse> {
        val startedAt = System.nanoTime()
        val response = try {
            http.get(path, v3Headers(mapOf("accept" to "application/json"), expectedHistoryEpoch))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(operation, "GET", MOBILE_SESSION_V3_BASE_PATH, startedAt, error.message ?: "transport failure", cause = error)
        }
        if (response.statusCode !in 200..299) {
            parseV3HttpFailure<V3RawResponse>(response, operation)?.let { return it }
            return transportFailure(operation, "GET", MOBILE_SESSION_V3_BASE_PATH, startedAt, "HTTP ${response.statusCode}", response.statusCode)
        }
        val value = try {
            unwrapV3Body(response.body, operation)
        } catch (error: DshV3RemoteFailure) {
            return errorResult(error.error)
        } catch (error: Throwable) {
            return errorResult(DshApiError.Protocol("invalid mobile-session-sync-v3 response: ${error.message}", response.body))
        }
        return DshApiResult.Success(V3RawResponse(response.body, value), response.body)
    }

    private suspend fun v3PostRaw(
        operation: String,
        path: String,
        body: String,
        expectedHistoryEpoch: String? = null,
    ): DshApiResult<V3RawResponse> {
        val startedAt = System.nanoTime()
        val response = try {
            http.post(
                path,
                body,
                v3Headers(
                    mapOf("content-type" to "application/json", "accept" to "application/json"),
                    expectedHistoryEpoch,
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(operation, "POST", MOBILE_SESSION_V3_BASE_PATH, startedAt, error.message ?: "transport failure", cause = error)
        }
        if (response.statusCode !in 200..299) {
            parseV3HttpFailure<V3RawResponse>(response, operation)?.let { return it }
            return transportFailure(operation, "POST", MOBILE_SESSION_V3_BASE_PATH, startedAt, "HTTP ${response.statusCode}", response.statusCode)
        }
        val value = try {
            unwrapV3Body(response.body, operation)
        } catch (error: DshV3RemoteFailure) {
            return errorResult(error.error)
        } catch (error: Throwable) {
            return errorResult(DshApiError.Protocol("invalid mobile-session-sync-v3 response: ${error.message}", response.body))
        }
        return DshApiResult.Success(V3RawResponse(response.body, value), response.body)
    }

    private fun <T> decodeV3(
        raw: V3RawResponse,
        expectedHistoryEpoch: String? = null,
        decoder: (String) -> T,
        historyEpochOf: (T) -> String? = { null },
    ): DshApiResult<T> = try {
        decoder(raw.valueJson).also { value -> requireExpectedHistoryEpoch(expectedHistoryEpoch, historyEpochOf(value)) }
            .let { value -> DshApiResult.Success(value, raw.rawBody) }
    } catch (error: DshHistoryEpochException) {
        errorResult(DshApiError.Protocol(error.code, raw.rawBody))
    } catch (error: Throwable) {
        errorResult(DshApiError.Protocol("invalid mobile-session-sync-v3 response: ${error.message}", raw.rawBody))
    }

    private fun v3Headers(headers: Map<String, String>, expectedHistoryEpoch: String?): Map<String, String> = expectedHistoryEpoch?.let { headers + (MOBILE_SESSION_V3_HISTORY_EPOCH_HEADER to it) } ?: headers

    private fun validateDetailWindow(offset: Int, limit: Int): DshApiResult.Failure? {
        if (offset < 0) return errorResult(DshApiError.Protocol("detail offset must be non-negative"))
        if (limit !in 1..MOBILE_SESSION_V3_MAX_DETAIL_BYTES) {
            return errorResult(DshApiError.Protocol("detail limit must be between 1 and 64 KiB"))
        }
        return null
    }

    private data class V3RawResponse(val rawBody: String, val valueJson: String)

    private fun <T> parseV3HttpFailure(response: HttpTransportResponse, operation: String): DshApiResult<T>? = parseV3FailureEnvelope(response.body, operation)?.let(::errorResult)

    override suspend fun hostDescribe(): DshApiResult<DshHostDescription> = unary("host.describe", emptyMap(), ::decodeHostDescription)

    override suspend fun listWorkspaces(): DshApiResult<DshWorkspaceList> = unary("workspace.list", emptyMap()) { decodeWorkspaceList(it, hostId) }

    override suspend fun createWorkspace(path: String): DshApiResult<DshWorkspaceCreateResult> = unary("workspace.create", linkedMapOf("path" to path)) { decodeWorkspaceCreate(it, hostId) }

    override suspend fun listDirectory(path: String?): DshApiResult<DshDirectoryListing> = unary(
        "host.listDirectory",
        linkedMapOf<String, Any?>().apply { if (path != null) put("path", path) },
    ) { decodeDirectoryListing(it) }

    override suspend fun createDirectory(path: String, name: String): DshApiResult<DshDirectoryCreateResult> {
        if (path.isBlank()) return errorResult(DshApiError.Protocol("directory path must not be blank"))
        if (name.isBlank() || name == "." || name == ".." || name.any { it == '/' || it == '\\' }) {
            return errorResult(DshApiError.Protocol("directory name must be one plain path segment"))
        }
        return unary("host.createDirectory", linkedMapOf("path" to path, "name" to name)) { value ->
            DshDirectoryCreateResult(JSONObjectReader(value).string("path"))
        }
    }

    override suspend fun listSessions(cursor: String?): DshApiResult<List<DshSessionSummary>> = unary(
        "session.list",
        linkedMapOf<String, Any?>().apply { if (cursor != null) put("cursor", cursor) },
    ) { value ->
        val root = JSONObjectReader(value)
        root.arrayJson("items").map { decodeSessionSummary(it, hostId) }
    }

    override suspend fun createSession(
        workspace: DshWorkspaceRef?,
        cwd: String?,
        sessionId: String?,
        agentPreset: String?,
    ): DshApiResult<DshSessionCreateResult> {
        if (workspace != null && workspace.hostId != hostId) {
            return errorResult(DshApiError.HostMismatch(hostId, workspace.hostId))
        }
        if (workspace != null && cwd != null) {
            return errorResult(DshApiError.Protocol("workspaceId and cwd are mutually exclusive"))
        }
        val payload = linkedMapOf<String, Any?>().apply {
            if (workspace != null) put("workspaceId", workspace.workspaceId)
            if (cwd != null) put("cwd", cwd)
            if (sessionId != null) put("sessionId", sessionId)
            if (agentPreset != null) put("agentPreset", agentPreset)
        }
        return unary("session.create", payload) { value ->
            val root = JSONObjectReader(value)
            DshSessionCreateResult(
                ref = DshSessionRef(hostId, root.string("sessionId")),
                agentPreset = root.nullableString("agentPreset"),
            )
        }
    }

    override suspend fun history(
        session: DshSessionRef,
        beforeSeq: Int?,
        maxMessages: Int?,
    ): DshApiResult<DshSessionHistory> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        val payload = linkedMapOf<String, Any?>().apply {
            put("sessionId", session.sessionId)
            if (beforeSeq != null) put("beforeSeq", beforeSeq)
            if (maxMessages != null) put("maxMessages", maxMessages)
        }
        return unary("session.history", payload) { value ->
            val root = JSONObjectReader(value)
            val entries = root.array("events").map { entry ->
                val item = JSONObjectReader(entry)
                DshHistoryEntry(
                    eventJson = item.objectOrValueJson("event"),
                    viewJson = item.optionalObjectOrValueJson("view"),
                )
            }
            DshSessionHistory(
                entries = entries,
                hasMore = root.boolean("hasMore"),
                projectionsJson = root.optionalObjectOrValueJson("projections"),
            )
        }
    }

    override suspend fun prompt(
        session: DshSessionRef,
        mode: String,
        content: List<DshPromptPart>,
        clientTimeZone: String?,
    ): DshApiResult<Boolean> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        if (mode != "queue" && mode != "steer") {
            return errorResult(DshApiError.Protocol("mode must be queue or steer"))
        }
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to session.sessionId,
            "mode" to mode,
            "content" to content.map { part ->
                when (part) {
                    is DshPromptPart.Text -> linkedMapOf("type" to "text", "text" to part.text)

                    is DshPromptPart.Image -> linkedMapOf<String, Any?>(
                        "type" to "image",
                        "mediaType" to part.mediaType,
                        "data" to part.data,
                    ).apply { if (part.name != null) put("name", part.name) }
                }
            },
        ).apply { if (clientTimeZone != null) put("clientTimeZone", clientTimeZone) }
        return unary("session.prompt", payload) { value ->
            JSONObjectReader(value).boolean("accepted")
        }
    }

    override suspend fun executeCommand(
        session: DshSessionRef,
        line: String,
    ): DshApiResult<DshCommandExecution> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        if (!line.startsWith('/') || line.contains('\n') || line.contains('\r')) {
            return errorResult(DshApiError.Protocol("command must be one slash-prefixed line"))
        }
        return unary(
            "commands/execute",
            mapOf(
                "args" to mapOf(
                    "agentId" to session.sessionId,
                    "line" to line,
                    "images" to emptyList<Any>(),
                ),
            ),
            missingValue = { DshCommandExecution(matched = false) },
        ) { value ->
            val root = JSONObjectReader(value)
            val result = root.optionalObjectOrValueJson("result")?.let(::JSONObjectReader)
            DshCommandExecution(
                matched = true,
                commandId = root.nullableString("commandId"),
                outcomeKind = result?.nullableString("kind"),
                text = result?.nullableString("text"),
            )
        }
    }

    override suspend fun cancel(session: DshSessionRef): DshApiResult<Boolean> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        return unary("session.cancel", mapOf("sessionId" to session.sessionId)) { value ->
            JSONObjectReader(value).boolean("accepted")
        }
    }

    override suspend fun historyDelta(
        session: DshSessionRef,
        afterSeq: Long,
        maxEvents: Int?,
    ): DshApiResult<DshSessionDelta> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        if (afterSeq < -1L) return errorResult(DshApiError.Protocol("afterSeq must be at least -1"))
        if (maxEvents != null && maxEvents <= 0) {
            return errorResult(DshApiError.Protocol("maxEvents must be positive"))
        }
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to session.sessionId,
            "afterSeq" to afterSeq,
        ).apply { if (maxEvents != null) put("maxEvents", maxEvents) }
        return unary("mobile.sessionDelta", payload) { value ->
            val root = JSONObjectReader(value)
            val entries = root.array("events").map { entry ->
                val item = JSONObjectReader(entry)
                DshHistoryEntry(
                    eventJson = item.objectOrValueJson("event"),
                    viewJson = item.optionalObjectOrValueJson("view"),
                )
            }
            DshSessionDelta(
                entries = entries,
                acknowledgedSeq = root.long("acknowledgedSeq"),
                firstSeq = root.optionalLong("firstSeq"),
                throughSeq = root.long("throughSeq"),
                lastSeq = root.long("lastSeq"),
                caughtUp = root.boolean("caughtUp"),
                scanLimitReached = root.optionalBoolean("scanLimitReached") ?: false,
                projectionsJson = root.optionalObjectOrValueJson("projections"),
            )
        }
    }

    override suspend fun models(session: DshSessionRef): DshApiResult<DshSessionModels> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        return unary("session.models", mapOf("sessionId" to session.sessionId), ::decodeSessionModels)
    }

    override suspend fun selectModel(
        session: DshSessionRef,
        selection: DshModelSelection,
    ): DshApiResult<DshModelSelection> {
        val mismatch = verifySession(session)
        if (mismatch != null) return mismatch
        require(selection.provider.isNotBlank() && selection.model.isNotBlank())
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to session.sessionId,
            "provider" to selection.provider,
            "model" to selection.model,
        ).apply { selection.reasoningEffort?.let { put("reasoningEffort", it) } }
        return unary("session.selectModel", payload) { value ->
            decodeModelSelection(JSONObjectReader(value).objectJson("selected"))
        }
    }

    override suspend fun createGoal(
        session: DshSessionRef,
        objective: String,
        maxGoalRounds: Int?,
    ): DshApiResult<DshGoalMutationResult> {
        verifySession(session)?.let { return it }
        val normalizedObjective = objective.trim()
        if (normalizedObjective.isEmpty()) return errorResult(DshApiError.Protocol("goal objective must not be blank"))
        if (maxGoalRounds != null && maxGoalRounds <= 0) {
            return errorResult(DshApiError.Protocol("maxGoalRounds must be positive"))
        }
        val payload = linkedMapOf<String, Any?>(
            "sessionId" to session.sessionId,
            "objective" to normalizedObjective,
        ).apply { maxGoalRounds?.let { put("maxGoalRounds", it) } }
        return unary("goal.create", payload, ::decodeGoalMutationResult)
    }

    override suspend fun pauseGoal(
        session: DshSessionRef,
        ref: DshGoalRef,
    ): DshApiResult<DshGoalMutationResult> = mutateGoal("goal.pause", session, ref)

    override suspend fun resumeGoal(
        session: DshSessionRef,
        ref: DshGoalRef,
    ): DshApiResult<DshGoalMutationResult> = mutateGoal("goal.resume", session, ref)

    override suspend fun clearGoal(
        session: DshSessionRef,
        ref: DshGoalRef,
    ): DshApiResult<DshGoalClearResult> {
        verifySession(session)?.let { return it }
        return unary("goal.clear", goalMutationPayload(session, ref)) { value ->
            DshGoalClearResult(JSONObjectReader(value).boolean("cleared"))
        }
    }

    private suspend fun mutateGoal(
        method: String,
        session: DshSessionRef,
        ref: DshGoalRef,
    ): DshApiResult<DshGoalMutationResult> {
        verifySession(session)?.let { return it }
        return unary(method, goalMutationPayload(session, ref), ::decodeGoalMutationResult)
    }

    private fun goalMutationPayload(session: DshSessionRef, ref: DshGoalRef): Map<String, Any?> = linkedMapOf(
        "sessionId" to session.sessionId,
        "ref" to linkedMapOf("id" to ref.id, "revision" to ref.revision),
    )

    override suspend fun renameWorkspace(workspace: DshWorkspaceRef, title: String): DshApiResult<DshWorkspace> {
        verifyWorkspace(workspace)?.let { return it }
        return unary(
            "workspace.rename",
            linkedMapOf("workspaceId" to workspace.workspaceId, "title" to title),
        ) { value -> decodeWorkspace(JSONObjectReader(value).objectJson("workspace"), hostId) }
    }

    override suspend fun deleteWorkspace(workspace: DshWorkspaceRef): DshApiResult<DshWorkspaceDeleteResult> {
        verifyWorkspace(workspace)?.let { return it }
        return unary("workspace.delete", mapOf("workspaceId" to workspace.workspaceId)) { value ->
            DshWorkspaceDeleteResult(JSONObjectReader(value).boolean("deleted"))
        }
    }

    override suspend fun insertWorkspaceBefore(
        workspace: DshWorkspaceRef,
        beforeWorkspace: DshWorkspaceRef?,
    ): DshApiResult<DshWorkspaceOrder> {
        verifyWorkspace(workspace)?.let { return it }
        if (beforeWorkspace != null) verifyWorkspace(beforeWorkspace)?.let { return it }
        return unary(
            "workspace.insertBefore",
            linkedMapOf<String, Any?>("workspaceId" to workspace.workspaceId).apply {
                if (beforeWorkspace != null) put("beforeWorkspaceId", beforeWorkspace.workspaceId)
            },
        ) { value ->
            DshWorkspaceOrder(
                JSONObjectReader(value).array("workspaceIds").map { DshWorkspaceRef(hostId, it) },
            )
        }
    }

    override suspend fun insertSessionBefore(
        workspace: DshWorkspaceRef,
        session: DshSessionRef,
        beforeSession: DshSessionRef?,
    ): DshApiResult<DshWorkspace> {
        verifyWorkspace(workspace)?.let { return it }
        verifySession(session)?.let { return it }
        if (beforeSession != null) verifySession(beforeSession)?.let { return it }
        return unary(
            "workspace.insertSessionBefore",
            linkedMapOf<String, Any?>(
                "workspaceId" to workspace.workspaceId,
                "sessionId" to session.sessionId,
            ).apply { if (beforeSession != null) put("beforeSessionId", beforeSession.sessionId) },
        ) { value -> decodeWorkspace(JSONObjectReader(value).objectJson("workspace"), hostId) }
    }

    override suspend fun archiveSession(session: DshSessionRef): DshApiResult<DshArchivedSessions> {
        verifySession(session)?.let { return it }
        return unary("workspace.archiveSession", mapOf("sessionId" to session.sessionId)) { value ->
            DshArchivedSessions(
                JSONObjectReader(value).array("archivedSessionIds").map { DshSessionRef(hostId, it) },
            )
        }
    }

    override suspend fun listSubagents(parentSession: DshSessionRef): DshApiResult<DshSubagentCatalog> {
        verifySession(parentSession)?.let { return it }
        return unary("subagent.list", mapOf("parentSessionId" to parentSession.sessionId)) { value ->
            val root = JSONObjectReader(value)
            DshSubagentCatalog(
                entries = root.arrayJson("entries").map { decodeSubagentEntry(it, hostId) },
                parentAvailable = root.boolean("parentAvailable"),
            )
        }
    }

    override suspend fun subagentHistory(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
        mode: DshSubagentMode,
        beforeSeq: Int?,
        maxMessages: Int?,
    ): DshApiResult<DshSubagentHistory> {
        verifySession(parentSession)?.let { return it }
        verifySession(childSession)?.let { return it }
        if (beforeSeq != null && beforeSeq < 0) return errorResult(DshApiError.Protocol("beforeSeq must be non-negative"))
        if (maxMessages != null && maxMessages <= 0) return errorResult(DshApiError.Protocol("maxMessages must be positive"))
        return unary(
            "subagent.history",
            linkedMapOf<String, Any?>(
                "parentSessionId" to parentSession.sessionId,
                "childSessionId" to childSession.sessionId,
                "mode" to mode.toWire(),
            ).apply {
                if (beforeSeq != null) put("beforeSeq", beforeSeq)
                if (maxMessages != null) put("maxMessages", maxMessages)
            },
        ) { value -> DshSubagentHistory(decodeHistory(value)) }
    }

    override suspend fun subagentPrompt(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
        content: List<DshContentBlock>,
        clientTimeZone: String?,
    ): DshApiResult<DshSubagentPromptReceipt> {
        verifySession(parentSession)?.let { return it }
        verifySession(childSession)?.let { return it }
        val payload = linkedMapOf<String, Any?>(
            "parentSessionId" to parentSession.sessionId,
            "childSessionId" to childSession.sessionId,
            "mode" to "continuable",
            "content" to content.map(::contentBlockJson),
        ).apply { if (clientTimeZone != null) put("clientTimeZone", clientTimeZone) }
        return unary("subagent.prompt", payload) { value ->
            DshSubagentPromptReceipt(JSONObjectReader(value).string("messageId"))
        }
    }

    override suspend fun interruptSubagent(
        parentSession: DshSessionRef,
        childSession: DshSessionRef,
    ): DshApiResult<DshAcceptedResult> {
        verifySession(parentSession)?.let { return it }
        verifySession(childSession)?.let { return it }
        return unary(
            "subagent.interrupt",
            mapOf(
                "parentSessionId" to parentSession.sessionId,
                "childSessionId" to childSession.sessionId,
                "mode" to "continuable",
            ),
        ) { value -> DshAcceptedResult(JSONObjectReader(value).boolean("accepted")) }
    }

    override suspend fun listAgentPresets(): DshApiResult<DshAgentPresetCatalog> = unary(
        "agentPreset.list",
        emptyMap(),
    ) { value ->
        val root = JSONObjectReader(value)
        DshAgentPresetCatalog(
            presets = root.arrayJson("presets").map(::decodeAgentPreset),
            authorable = root.boolean("authorable"),
            hasDocument = root.boolean("hasDocument"),
        )
    }

    override suspend fun selectAgentPreset(session: DshSessionRef, agentPreset: String): DshApiResult<DshAgentPresetSelection> {
        verifySession(session)?.let { return it }
        if (agentPreset.isBlank()) return errorResult(DshApiError.Protocol("agentPreset must not be blank"))
        return unary(
            "agentPreset.select",
            mapOf("sessionId" to session.sessionId, "agentPreset" to agentPreset),
        ) { value -> DshAgentPresetSelection(JSONObjectReader(value).string("agentPreset")) }
    }

    override suspend fun searchSessions(query: String): DshApiResult<DshSessionSearchResult> {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isEmpty()) return errorResult(DshApiError.Protocol("search query must not be blank"))
        if (normalizedQuery.length > 500) return errorResult(DshApiError.Protocol("search query is too long"))
        if ('\u0000' in normalizedQuery) return errorResult(DshApiError.Protocol("search query must not contain NUL"))
        return unary("session.search", mapOf("query" to normalizedQuery)) { value ->
            val root = JSONObjectReader(value)
            DshSessionSearchResult(
                items = root.arrayJson("items").map { item ->
                    val itemReader = JSONObjectReader(item)
                    DshSessionSearchItem(
                        ref = DshSessionRef(hostId, itemReader.string("sessionId")),
                        snippet = itemReader.text("snippet"),
                    )
                },
                hasMore = root.boolean("hasMore"),
            )
        }
    }

    override suspend fun renameSession(session: DshSessionRef, title: String): DshApiResult<DshSessionRenameResult> {
        verifySession(session)?.let { return it }
        return unary(
            "session.rename",
            linkedMapOf("sessionId" to session.sessionId, "title" to title),
        ) { value ->
            val root = JSONObjectReader(value)
            DshSessionRenameResult(root.string("title"), root.int("seq"))
        }
    }

    override suspend fun forkSession(session: DshSessionRef, atSeq: Int?): DshApiResult<DshSessionForkResult> {
        verifySession(session)?.let { return it }
        if (atSeq != null && atSeq < 0) return errorResult(DshApiError.Protocol("atSeq must be non-negative"))
        return unary(
            "session.fork",
            linkedMapOf<String, Any?>("sessionId" to session.sessionId).apply {
                if (atSeq != null) put("atSeq", atSeq)
            },
        ) { value ->
            DshSessionForkResult(DshSessionRef(hostId, JSONObjectReader(value).string("sessionId")))
        }
    }

    override suspend fun loadAttachment(session: DshSessionRef, attachmentId: String): DshApiResult<DshSessionAttachmentResult> {
        verifySession(session)?.let { return it }
        if (attachmentId.isBlank()) return errorResult(DshApiError.Protocol("attachmentId must not be blank"))
        return unary(
            "session.attachment",
            linkedMapOf("sessionId" to session.sessionId, "attachmentId" to attachmentId),
        ) { value ->
            val root = JSONObjectReader(value)
            val attachment = JSONObjectReader(root.objectJson("attachment"))
            DshSessionAttachmentResult(
                attachment = com.dsh.t.remote.model.DshAttachmentRef(
                    attachmentId = attachment.string("attachmentId"),
                    mediaType = attachment.string("mediaType"),
                    bytes = attachment.int("bytes"),
                    width = attachment.int("width"),
                    height = attachment.int("height"),
                    name = attachment.nullableString("name"),
                ),
                data = root.string("data"),
            )
        }
    }

    override suspend fun updateQueue(
        session: DshSessionRef,
        itemId: String,
        action: DshQueueAction,
    ): DshApiResult<DshAcceptedResult> {
        verifySession(session)?.let { return it }
        if (itemId.isBlank()) return errorResult(DshApiError.Protocol("itemId must not be blank"))
        val actionJson = when (action) {
            is DshQueueAction.Edit -> linkedMapOf<String, Any?>(
                "kind" to "edit",
                "content" to action.content.map(::contentBlockJson),
            )

            DshQueueAction.Remove -> mapOf("kind" to "remove")

            DshQueueAction.Steer -> mapOf("kind" to "steer")
        }
        return unary(
            "session.updateQueue",
            linkedMapOf("sessionId" to session.sessionId, "itemId" to itemId, "action" to actionJson),
        ) { value ->
            DshAcceptedResult(JSONObjectReader(value).boolean("accepted"))
        }
    }

    override suspend fun respond(rpcId: String, result: DshResponseResult): DshApiResult<DshRpcReceipt> {
        if (rpcId.isBlank()) return errorResult(DshApiError.Protocol("rpcId must not be blank"))
        val resultJson = when (result) {
            is DshResponseResult.Success -> jsonObject(
                linkedMapOf<String, Any?>("ok" to true, "value" to result.value),
            ).toString()

            is DshResponseResult.Failure -> jsonObject(
                linkedMapOf<String, Any?>(
                    "ok" to false,
                    "error" to linkedMapOf(
                        "code" to result.code,
                        "message" to result.message,
                        "details" to result.details,
                    ),
                ),
            ).toString()
        }
        val body = jsonObject(
            linkedMapOf(
                "type" to "client-response",
                "rpcId" to rpcId,
                "result" to JSONObject(resultJson),
            ),
        ).toString()
        val operation = "client.respond"
        val path = "/api/respond"
        val startedAt = System.nanoTime()
        val response = try {
            http.post(path, body)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(
                operation = operation,
                httpMethod = "POST",
                path = path,
                startedAt = startedAt,
                message = error.message ?: "transport failure",
                cause = error,
            )
        }
        if (response.statusCode !in 200..299) {
            return transportFailure(
                operation = operation,
                httpMethod = "POST",
                path = path,
                startedAt = startedAt,
                statusCode = response.statusCode,
                message = "HTTP ${response.statusCode}",
            )
        }
        return try {
            val root = JSONObject(response.body)
            val accepted = root.optBoolean("accepted", false)
            val reason = root.optString("reason").takeIf { it.isNotBlank() }
            if (!accepted && reason == null) {
                errorResult(DshApiError.Protocol("invalid respond receipt", response.body))
            } else {
                DshApiResult.Success(DshRpcReceipt(accepted, reason), response.body)
            }
        } catch (error: Throwable) {
            errorResult(DshApiError.Protocol("invalid respond receipt: ${error.message}", response.body))
        }
    }

    override fun muxEvents(): Flow<DshMuxEvent> = DshSseParser.parse(sse.open("/api/events.mux"))
        .let { events ->
            kotlinx.coroutines.flow.flow {
                events.collect { event ->
                    DshMuxEventParser.parse(event)?.let { emit(it) }
                }
            }
        }

    override fun hostEvents(): Flow<DshHostEvent> = DshSseParser.parse(sse.open("/api/events.host"))
        .let { events ->
            kotlinx.coroutines.flow.flow {
                events.collect { event ->
                    DshHostEventParser.parse(event)?.let { emit(it) }
                }
            }
        }

    private fun verifySession(session: DshSessionRef): DshApiResult.Failure? = if (session.hostId == hostId) null else DshApiResult.Failure(DshApiError.HostMismatch(hostId, session.hostId))

    private fun verifyWorkspace(workspace: DshWorkspaceRef): DshApiResult.Failure? = if (workspace.hostId == hostId) null else DshApiResult.Failure(DshApiError.HostMismatch(hostId, workspace.hostId))

    private suspend fun <T> unary(
        method: String,
        payload: Map<String, Any?>,
        decoder: (String) -> T,
    ): DshApiResult<T> = unary(method, payload, missingValue = null, decoder)

    private suspend fun <T> unary(
        method: String,
        payload: Map<String, Any?>,
        missingValue: (() -> T)?,
        decoder: (String) -> T,
    ): DshApiResult<T> {
        val (envelope, body) = withContext(parsingDispatcher) {
            val request = DshClientRequestEnvelope(rpcIds.next(), method, jsonObject(payload).toString())
            request to request.toJson()
        }
        val path = "/api/$method"
        val startedAt = System.nanoTime()
        val response = try {
            http.post(path, body)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return transportFailure(
                operation = method,
                httpMethod = "POST",
                path = path,
                startedAt = startedAt,
                message = error.message ?: "transport failure",
                cause = error,
            )
        }
        if (response.statusCode !in 200..299) {
            return transportFailure(
                operation = method,
                httpMethod = "POST",
                path = path,
                startedAt = startedAt,
                statusCode = response.statusCode,
                message = "HTTP ${response.statusCode}",
            )
        }
        return withContext(parsingDispatcher) {
            val parsed = parseResponse(response.body, envelope.rpcId, method)
            if (parsed is DshApiResult.Failure) return@withContext parsed
            val parsedSuccess = parsed as DshApiResult.Success<ParsedResponse>
            val parsedEnvelope = parsedSuccess.value.envelope
            if (!parsedEnvelope.ok) return@withContext DshApiResult.Failure(parsedEnvelope.error!!)
            val valueJson = parsedEnvelope.valueJson ?: return@withContext missingValue?.let {
                DshApiResult.Success(it(), parsedEnvelope.rawJson)
            } ?: errorResult(DshApiError.Protocol("successful $method response has no value", parsedEnvelope.rawJson))
            try {
                DshApiResult.Success(decoder(valueJson), parsedEnvelope.rawJson)
            } catch (error: Throwable) {
                errorResult(DshApiError.Protocol("invalid $method response value: ${error.message}", parsedEnvelope.rawJson))
            }
        }
    }

    private fun <T> transportFailure(
        operation: String,
        httpMethod: String,
        path: String,
        startedAt: Long,
        message: String,
        statusCode: Int? = null,
        cause: Throwable? = null,
    ): DshApiResult<T> {
        val elapsedMillis = (System.nanoTime() - startedAt).coerceAtLeast(0L) / 1_000_000L
        Timber.tag(HTTP_LOG_TAG).w(
            cause,
            "hostId=%s operation=%s method=%s path=%s status=%s elapsedMs=%d",
            hostId.value,
            operation,
            httpMethod,
            path,
            statusCode?.toString() ?: "transport",
            elapsedMillis,
        )
        diagnosticObserver.onFailure(
            DshApiFailureDiagnostic(
                operation = operation,
                statusCode = statusCode,
                durationMs = elapsedMillis,
                errorClass = cause?.javaClass?.simpleName ?: "Transport",
            ),
        )
        return errorResult(
            DshApiError.Transport(
                statusCode = statusCode,
                message = message,
                cause = cause,
                operation = operation,
                path = path,
            ),
        )
    }

    private companion object {
        const val HTTP_LOG_TAG = "DshHttp"
    }

    private fun translationRequestJson(request: DshThinkingTranslationRequest): JSONObject = JSONObject()
        .put(
            "reference",
            JSONObject()
                .put("sessionId", request.reference.sessionId)
                .put("turn", request.reference.turn)
                .put("step", request.reference.step)
                .put("blockIndex", request.reference.blockIndex)
                .put("anchorSeq", request.reference.anchorSeq)
                .put("throughSeq", request.reference.throughSeq)
                .put("sourceRevision", request.reference.sourceRevision)
                .put("sourceHash", request.reference.sourceHash),
        )
        .put("targetLanguage", request.targetLanguage)
        .put(
            "segments",
            org.json.JSONArray().apply {
                request.segments.forEach { segment ->
                    put(
                        JSONObject()
                            .put("index", segment.index)
                            .put("start", segment.start)
                            .put("end", segment.end)
                            .put("text", segment.text),
                    )
                }
            },
        )

    private fun JSONObject.toTranslationRef(): DshThinkingTranslationRef = DshThinkingTranslationRef(
        sessionId = getString("sessionId"),
        turn = getInt("turn"),
        step = getInt("step"),
        blockIndex = getInt("blockIndex"),
        anchorSeq = getLong("anchorSeq"),
        throughSeq = getLong("throughSeq"),
        sourceRevision = getInt("sourceRevision"),
        sourceHash = getString("sourceHash"),
    )

    private fun JSONObject.toTranslationSegment(): DshThinkingTranslationSegment = DshThinkingTranslationSegment(
        index = getInt("index"),
        start = getInt("start"),
        end = getInt("end"),
        text = getString("text"),
    )

    private fun parseResponse(body: String, expectedRpcId: String, operation: String): DshApiResult<ParsedResponse> {
        val root = try {
            JSONObject(body)
        } catch (error: Throwable) {
            return errorResult(DshApiError.Protocol("invalid server response JSON: ${error.message}", body))
        }
        if (root.optString("type") != "server-response") {
            return errorResult(DshApiError.Protocol("expected server-response envelope", body))
        }
        val rpcId = root.optString("rpcId")
        if (rpcId != expectedRpcId) {
            return errorResult(DshApiError.Protocol("rpcId mismatch: sent $expectedRpcId, got $rpcId", body))
        }
        val result = root.optJSONObject("result")
            ?: return errorResult(DshApiError.Protocol("server response has no result", body))
        if (!result.has("ok")) return errorResult(DshApiError.Protocol("server result has no ok flag", body))
        val ok = result.optBoolean("ok")
        if (ok) {
            val value = result.opt("value")
            val valueJson = if (value == null || value == JSONObject.NULL) null else value.toString()
            return DshApiResult.Success(ParsedResponse(DshServerResponseEnvelope(rpcId, true, valueJson, null, body)))
        }
        val errorObject = result.optJSONObject("error")
            ?: return errorResult(DshApiError.Protocol("failed server result has no error", body))
        val error = DshApiError.Rpc(
            code = errorObject.optString("code", "internal"),
            message = errorObject.optString("message", "DSH request failed"),
            detailsJson = errorObject.opt("details")?.toString() ?: "{}",
            responseJson = body,
            operation = operation,
        )
        return DshApiResult.Success(ParsedResponse(DshServerResponseEnvelope(rpcId, false, null, error, body)))
    }

    private data class ParsedResponse(val envelope: DshServerResponseEnvelope)
}

private fun decodeGoalMutationResult(value: String): DshGoalMutationResult {
    val ref = JSONObjectReader(JSONObjectReader(value).objectJson("ref"))
    return DshGoalMutationResult(DshGoalRef(ref.string("id"), ref.int("revision")))
}

private fun unwrapV3Body(body: String, operation: String): String {
    parseV3FailureEnvelope(body, operation, fallbackCode = "remote-error")?.let { throw DshV3RemoteFailure(it) }
    val root = JSONObject(body)
    val type = root.optString("type")
    val result = root.optJSONObject("result")
    if (type == "server-response" || result != null) {
        val envelope = result ?: throw IllegalArgumentException("v3 response has no result")
        if (!envelope.optBoolean("ok", false)) {
            val error = envelope.optJSONObject("error")
                ?: throw IllegalArgumentException("v3 failed response has no error")
            throw DshV3RemoteFailure(
                DshApiError.Rpc(
                    code = error.optString("code", "remote-error"),
                    message = error.optString("message", "mobile-session-sync-v3 request failed"),
                    detailsJson = error.opt("details")?.toString() ?: "{}",
                    responseJson = body,
                    operation = operation,
                ),
            )
        }
        return envelope.opt("value")?.takeUnless { it == JSONObject.NULL }?.toString()
            ?: throw IllegalArgumentException("v3 successful response has no value")
    }
    if (root.has("ok") && root.has("value")) {
        if (!root.optBoolean("ok", false)) throw IllegalArgumentException("v3 response is not successful")
        return root.opt("value")?.takeUnless { it == JSONObject.NULL }?.toString()
            ?: throw IllegalArgumentException("v3 successful response has no value")
    }
    return root.toString()
}

private fun parseV3FailureEnvelope(
    body: String,
    operation: String,
    fallbackCode: String? = null,
): DshApiError.Rpc? = runCatching {
    val root = JSONObject(body)
    val envelope = when {
        root.optString("type") == "server-response" || root.has("result") -> root.optJSONObject("result") ?: return@runCatching null
        else -> root
    }
    if (envelope.opt("ok") != false) return@runCatching null
    val error = envelope.optJSONObject("error") ?: return@runCatching null
    val code = error.optString("code").takeIf { it.isNotBlank() } ?: fallbackCode ?: return@runCatching null
    DshApiError.Rpc(
        code = code,
        message = error.optString("message", "mobile-session-sync-v3 request failed"),
        detailsJson = error.opt("details")?.toString() ?: "{}",
        responseJson = body,
        operation = operation,
    )
}.getOrNull()

private fun decodeV3Description(value: String): DshSessionSyncV3Description {
    val root = JSONObject(value)
    val limits = root.optJSONObject("limits") ?: root
    return DshSessionSyncV3Description(
        protocolVersion = root.optInt("protocolVersion", 0),
        capability = root.optString("capability").takeIf { it.isNotBlank() }
            ?: root.optString("capabilities").takeIf { it.isNotBlank() }.orEmpty(),
        maxRequestBytes = limits.optInt("maxRequestBytes", 64 * 1024),
        maxEvents = limits.optInt("maxEvents", 128),
        maxBytes = limits.optInt("maxBytes", 512 * 1024),
        maxInlineBytes = limits.optInt("maxInlineBytes", 16 * 1024),
        maxDetailChunkBytes = limits.optInt("maxDetailChunkBytes", 64 * 1024),
        maxHistoryPages = limits.optInt("maxHistoryPages", 64),
        capabilities = root.optionalStringArray("capabilities"),
        historyEpoch = root.optionalV3String("historyEpoch"),
        historyEpochMode = root.optionalV3String("historyEpochMode"),
    )
}

private fun decodeV3Snapshot(value: String, hostId: HostId): DshSessionSyncV3Snapshot {
    val root = JSONObject(value)
    val sessions = root.optJSONArray("sessions") ?: root.optJSONArray("items") ?: JSONArray()
    return DshSessionSyncV3Snapshot(
        protocolVersion = root.optInt("protocolVersion", 0),
        snapshotId = root.optString("snapshotId").takeIf { it.isNotBlank() }
            ?: root.optString("id").takeIf { it.isNotBlank() }
            ?: error("missing snapshotId"),
        observedAt = root.optLong("observedAt", root.optLong("observedAtMs", 0L)),
        partial = root.optBoolean("partial", false),
        sessions = (0 until sessions.length()).mapNotNull { index ->
            val item = sessions.optJSONObject(index) ?: return@mapNotNull null
            val sessionId = item.optString("sessionId").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val lastSeq = item.optLong("lastSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
            val unknown = item.optBoolean("unknown", false) ||
                item.optString("baseline").equals("unknown", ignoreCase = true) ||
                item.optBoolean("authoritative", true).not() || lastSeq == null
            DshSessionSyncV3SnapshotItem(
                ref = DshSessionRef(hostId, sessionId),
                lastSeq = lastSeq,
                authoritative = !unknown,
                unknown = unknown,
            )
        },
        historyEpoch = root.optionalV3String("historyEpoch"),
        historyEpochMode = root.optionalV3String("historyEpochMode"),
    )
}

private fun decodeV3Delta(value: String, requestedSessionId: String): DshSessionSyncV3Delta {
    val root = JSONObject(value)
    val historyEpoch = root.optionalV3String("historyEpoch")
    val historyEpochMode = root.optionalV3String("historyEpochMode")
    val acknowledged = root.optLong("acknowledgedSeq", root.optLong("afterSeq", -1L))
    val events = decodeV3Events(
        root.optJSONArray("events"),
        requestedSessionId,
        requirePresent = true,
        historyEpoch = historyEpoch,
        historyEpochMode = historyEpochMode,
    )
    val through = root.optLong("throughSeq", events.maxOfOrNull { it.seq ?: acknowledged } ?: acknowledged)
    val last = root.optLong("lastSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
    val lastSeqKnown = root.optBoolean("lastSeqKnown", last != null)
    return DshSessionSyncV3Delta(
        sessionId = root.optString("sessionId").takeIf { it.isNotBlank() } ?: requestedSessionId,
        acknowledgedSeq = acknowledged,
        firstSeq = root.optLong("firstSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE },
        throughSeq = through,
        lastSeq = last,
        lastSeqKnown = lastSeqKnown,
        caughtUp = root.optBoolean("caughtUp", false),
        scanLimitReached = root.optBoolean("scanLimitReached", false),
        hasMore = root.optBoolean("hasMore", false),
        projectionsJson = root.opt("projections")
            ?.takeUnless { it == JSONObject.NULL }
            ?.toString(),
        events = events,
        historyEpoch = historyEpoch,
        historyEpochMode = historyEpochMode,
    )
}

private fun decodeV3History(value: String, requestedSessionId: String): DshSessionSyncV3HistoryPage {
    val root = JSONObject(value)
    val historyEpoch = root.optionalV3String("historyEpoch")
    val historyEpochMode = root.optionalV3String("historyEpochMode")
    val assistantStream = when {
        !root.has("assistantStream") -> null

        root.isNull("assistantStream") -> throw v3EventProtocolError("history assistant stream is invalid")

        else -> DshAssistantStreamParser.parseBaseline(
            root.optJSONObject("assistantStream") ?: throw v3EventProtocolError("history assistant stream is invalid"),
        )
            ?: throw v3EventProtocolError("history assistant stream is invalid")
    }
    val nextBeforeSeq = root.optLong("nextBeforeSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
    val lastSeq = root.optLong("lastSeq", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
    return DshSessionSyncV3HistoryPage(
        sessionId = root.optString("sessionId").takeIf { it.isNotBlank() } ?: requestedSessionId,
        hasMore = root.optBoolean("hasMore", false),
        nextBeforeSeq = nextBeforeSeq,
        lastSeq = lastSeq,
        lastSeqKnown = root.optBoolean("lastSeqKnown", lastSeq != null),
        projectionsJson = root.opt("projections")
            ?.takeUnless { it == JSONObject.NULL }
            ?.toString(),
        events = decodeV3Events(
            root.optJSONArray("events"),
            requestedSessionId,
            requirePresent = true,
            historyEpoch = historyEpoch,
            historyEpochMode = historyEpochMode,
        ),
        historyEpoch = historyEpoch,
        historyEpochMode = historyEpochMode,
        assistantStream = assistantStream,
    )
}

//strict event decoding and EOF
private fun decodeV3Events(
    array: JSONArray?,
    requestedSessionId: String,
    requirePresent: Boolean = false,
    historyEpoch: String? = null,
    historyEpochMode: String? = null,
): List<DshSessionSyncV3Event> {
    if (array == null) {
        if (requirePresent) throw v3EventProtocolError("history response has no events")
        return emptyList()
    }
    return buildList {
        for (index in 0 until array.length()) {
            val event = decodeV3Event(
                array.optJSONObject(index),
                fallbackSessionId = null,
                fallbackHistoryEpoch = historyEpoch,
                fallbackHistoryEpochMode = historyEpochMode,
            )
            if (event.sessionId != requestedSessionId) throw v3EventProtocolError("event session mismatch")
            add(event)
        }
    }
}

private fun decodeV3EventEnvelope(json: String): DshSessionSyncV3Event {
    val root = try {
        JSONObject(json)
    } catch (_: Throwable) {
        throw v3EventProtocolError("invalid event JSON")
    }
    val wrapped = when {
        !root.has("event") -> null
        root.isNull("event") -> throw v3EventProtocolError("event must be an object")
        else -> root.optJSONObject("event") ?: throw v3EventProtocolError("event must be an object")
    }
    val fallbackSessionId = if (root.has("sessionId")) {
        strictOptionalString(root, "sessionId", allowBlank = true)
    } else {
        null
    }
    val fallbackHistoryEpoch = root.optionalV3String("historyEpoch")
    val fallbackHistoryEpochMode = root.optionalV3String("historyEpochMode")
    return decodeV3Event(wrapped ?: root, fallbackSessionId, fallbackHistoryEpoch, fallbackHistoryEpochMode)
}

private fun decodeV3Event(
    root: JSONObject?,
    fallbackSessionId: String?,
    fallbackHistoryEpoch: String? = null,
    fallbackHistoryEpochMode: String? = null,
): DshSessionSyncV3Event {
    if (root == null) throw v3EventProtocolError("event must be an object")
    val type = strictOptionalString(root, "type", allowBlank = false)
        ?: throw v3EventProtocolError("event type is missing")
    val sessionId = if (root.has("sessionId")) {
        strictOptionalString(root, "sessionId", allowBlank = true)
    } else {
        fallbackSessionId
    }
    val isControl = type.startsWith("control/")
    val resolvedSessionId = sessionId ?: ""
    if (resolvedSessionId.isBlank() && type !in V3_GLOBAL_CONTROL_EVENT_TYPES) {
        throw v3EventProtocolError("event sessionId is missing")
    }
    val seq = strictOptionalLong(root, "seq")
    if (!isControl && seq == null) throw v3EventProtocolError("event seq is missing")
    val time = strictOptionalLong(root, "time")
    val body = when {
        root.has("body") && !root.isNull("body") -> root.optJSONObject("body")
            ?: throw v3EventProtocolError("event body must be an object")

        root.has("data") && !root.isNull("data") -> root.optJSONObject("data")
            ?: throw v3EventProtocolError("event body must be an object")

        else -> null
    }
    return DshSessionSyncV3Event(
        sessionId = resolvedSessionId,
        seq = seq,
        time = time,
        type = type,
        bodyJson = body?.takeUnless { it == JSONObject.NULL }?.toString(),
        historyEpoch = resolveV3Field(
            root.optionalV3String("historyEpoch"),
            fallbackHistoryEpoch,
            "historyEpoch",
        ),
        historyEpochMode = resolveV3Field(
            root.optionalV3String("historyEpochMode"),
            fallbackHistoryEpochMode,
            "historyEpochMode",
        ),
    )
}

private fun JSONObject.optionalStringArray(key: String): List<String> {
    if (!has(key) || isNull(key)) return emptyList()
    val value = opt(key)
    val array = value as? JSONArray ?: throw v3EventProtocolError("response field is invalid")
    return buildList {
        for (index in 0 until array.length()) {
            val item = array.opt(index)
            if (item !is String || item.isBlank()) throw v3EventProtocolError("response field is invalid")
            add(item)
        }
    }
}

private fun JSONObject.optionalV3String(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val value = opt(key)
    if (value !is String || value.isBlank()) throw DshHistoryEpochException("history-epoch-unavailable")
    return value
}

private fun resolveV3Field(local: String?, fallback: String?, key: String): String? {
    if (local != null && fallback != null && local != fallback) {
        throw DshHistoryEpochException("history-epoch-invalid")
    }
    return local ?: fallback
}

private fun strictOptionalString(root: JSONObject, key: String, allowBlank: Boolean): String? {
    if (!root.has(key) || root.isNull(key)) return null
    val value = root.opt(key)
    if (value !is String || (!allowBlank && value.isBlank())) {
        throw v3EventProtocolError("event field is invalid")
    }
    return value
}

private fun strictOptionalLong(root: JSONObject, key: String): Long? {
    if (!root.has(key) || root.isNull(key)) return null
    val value = root.opt(key)
    val number = value as? Number ?: throw v3EventProtocolError("event field is invalid")
    val double = number.toDouble()
    if (!double.isFinite() || double != number.toLong().toDouble()) {
        throw v3EventProtocolError("event field is invalid")
    }
    return number.toLong()
}

private fun v3EventProtocolError(message: String): MobileSyncReadException = MobileSyncReadException(DshApiError.Protocol(message))

private fun decodeV3DetailChunk(
    value: String,
    requestedSessionId: String,
    requestedRef: DshDetailsRef,
    requestedOffset: Int,
    requestedLimit: Int,
): DshSessionSyncV3DetailChunk {
    val root = JSONObject(value)
    val responseRef = root.optJSONObject("detailsRef")
    val historyEpoch = root.optionalV3String("historyEpoch")
    val historyEpochMode = root.optionalV3String("historyEpochMode")
    val refHistoryEpoch = resolveV3Field(
        responseRef?.optionalV3String("historyEpoch"),
        historyEpoch,
        "historyEpoch",
    ) ?: requestedRef.historyEpoch
    val seq = responseRef?.optLong("seq", requestedRef.seq) ?: root.optLong("seq", requestedRef.seq)
    val version = responseRef?.optInt("version", requestedRef.version) ?: root.optInt("version", requestedRef.version)
    val field = responseRef?.optString("field").takeIf { !it.isNullOrBlank() } ?: root.optString("field").takeIf { it.isNotBlank() }
        ?: requestedRef.field
    val text = when {
        root.opt("text") is String -> root.optString("text")
        root.opt("content") is String -> root.optString("content")
        root.opt("body") is String -> root.optString("body")
        else -> ""
    }
    val offset = root.optInt("offset", requestedOffset)
    val limit = root.optInt("limit", requestedLimit).coerceIn(1, MOBILE_SESSION_V3_MAX_DETAIL_BYTES)
    val totalBytes = root.optLong("totalBytes", root.optLong("size", Long.MIN_VALUE))
        .takeIf { it != Long.MIN_VALUE && it <= Int.MAX_VALUE }
        ?.toInt()
    val next = root.optInt("nextOffset", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    val hasMore = root.optBoolean("hasMore", !root.optBoolean("done", false))
    val safeNext = next ?: if (hasMore && text.isNotEmpty()) offset + text.toByteArray(Charsets.UTF_8).size else null
    return DshSessionSyncV3DetailChunk(
        sessionId = root.optString("sessionId").takeIf { it.isNotBlank() } ?: requestedSessionId,
        ref = DshDetailsRef(seq = seq, version = version, field = field, historyEpoch = refHistoryEpoch),
        offset = offset,
        limit = limit,
        text = text,
        contentType = root.optString("contentType").takeIf { it.isNotBlank() },
        totalBytes = totalBytes,
        nextOffset = safeNext,
        hasMore = hasMore,
        historyEpoch = historyEpoch,
        historyEpochMode = historyEpochMode,
    )
}

private fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

private class DshV3RemoteFailure(val error: DshApiError) : RuntimeException()

private class DshHistoryEpochException(val code: String) : IllegalArgumentException(code)

private fun requireExpectedHistoryEpoch(expected: String?, actual: String?) {
    if (expected == null) return
    if (actual == null) throw DshHistoryEpochException("history-epoch-unavailable")
    if (actual != expected) throw DshHistoryEpochException("history-epoch-mismatch")
}

private class DshHostMismatchException(val expected: HostId, val actual: HostId) : RuntimeException()

data class DshApiFailureDiagnostic(
    val operation: String,
    val statusCode: Int?,
    val durationMs: Long,
    val errorClass: String,
)

fun interface DshApiDiagnosticObserver {
    fun onFailure(failure: DshApiFailureDiagnostic)
}

private fun contentBlockJson(block: DshContentBlock): Map<String, Any?> = linkedMapOf<String, Any?>("type" to block.type).apply {
    putAll(block.fields)
}

private fun DshSubagentMode.toWire(): String = when (this) {
    DshSubagentMode.ONE_SHOT -> "one-shot"
    DshSubagentMode.CONTINUABLE -> "continuable"
}

private fun decodeDirectoryListing(value: String): DshDirectoryListing {
    val root = JSONObjectReader(value)
    return DshDirectoryListing(
        path = root.string("path"),
        home = root.string("home"),
        crumbs = root.arrayJson("crumbs").map(::decodeDirectoryEntry),
        entries = root.arrayJson("entries").map(::decodeDirectoryEntry),
        truncated = root.boolean("truncated"),
    )
}

private fun decodeDirectoryEntry(json: String): DshDirectoryEntry {
    val root = JSONObjectReader(json)
    return DshDirectoryEntry(root.string("name"), root.string("path"), root.boolean("hidden"))
}

private fun decodeHistory(value: String): DshSessionHistory {
    val root = JSONObjectReader(value)
    val entries = root.array("events").map { entry ->
        val item = JSONObjectReader(entry)
        DshHistoryEntry(
            eventJson = item.objectOrValueJson("event"),
            viewJson = item.optionalObjectOrValueJson("view"),
        )
    }
    return DshSessionHistory(
        entries = entries,
        hasMore = root.boolean("hasMore"),
        projectionsJson = root.optionalObjectOrValueJson("projections"),
    )
}

private fun decodeSubagentEntry(json: String, hostId: HostId): DshSubagentListEntry {
    val root = JSONObjectReader(json)
    val ref = DshSessionRef(hostId, root.string("id"))
    return when (root.string("kind")) {
        "child" -> DshSubagentListEntry.Child(
            ref = ref,
            mode = when (root.string("mode")) {
                "one-shot" -> DshSubagentMode.ONE_SHOT
                "continuable" -> DshSubagentMode.CONTINUABLE
                else -> error("unknown subagent mode")
            },
            activity = when (root.string("activity")) {
                "running" -> DshSubagentActivity.RUNNING
                "inactive" -> DshSubagentActivity.INACTIVE
                else -> error("unknown subagent activity")
            },
            hasChildren = root.boolean("hasChildren"),
            label = root.nullableString("label"),
        )

        "diagnostic" -> DshSubagentListEntry.Diagnostic(ref, root.string("reason"))

        else -> error("unknown subagent entry kind")
    }
}

private fun decodeAgentPreset(json: String): DshAgentPreset {
    val root = JSONObjectReader(json)
    return DshAgentPreset(
        id = root.string("id"),
        trust = root.string("trust"),
        isDefault = root.boolean("isDefault"),
        name = root.nullableString("name"),
        description = root.nullableString("description"),
        broken = root.nullableString("broken"),
    )
}

/** Tiny strict reader that keeps parsed host payloads independent of an HTTP/JSON library. */
private class JSONObjectReader(json: String) {
    private val value = JSONObject(json)

    constructor(value: JSONObject) : this(value.toString())

    fun string(name: String): String = value.optString(name).takeIf { it.isNotBlank() }
        ?: error("missing non-empty $name")

    fun text(name: String): String {
        if (!value.has(name) || value.isNull(name)) error("missing $name")
        return value.optString(name)
    }

    fun nullableString(name: String): String? = if (!value.has(name) || value.isNull(name)) null else value.optString(name).takeIf { it.isNotBlank() }

    fun boolean(name: String): Boolean {
        if (!value.has(name)) error("missing $name")
        return value.optBoolean(name)
    }

    fun int(name: String): Int {
        if (!value.has(name)) error("missing $name")
        return value.optInt(name)
    }

    fun optionalInt(name: String): Int? = if (!value.has(name) || value.isNull(name)) null else value.optInt(name)

    fun long(name: String): Long {
        if (!value.has(name)) error("missing $name")
        return value.optLong(name)
    }

    fun optionalBoolean(name: String): Boolean? = if (!value.has(name) || value.isNull(name)) null else value.optBoolean(name)

    fun optionalLong(name: String): Long? = if (!value.has(name) || value.isNull(name)) null else value.optLong(name)

    fun array(name: String): List<String> {
        val array = value.optJSONArray(name) ?: error("missing array $name")
        return (0 until array.length()).map { array.opt(it).toString() }
    }

    fun optionalArray(name: String): List<String> = value.optJSONArray(name)?.let { array ->
        (0 until array.length()).map { array.opt(it).toString() }
    } ?: emptyList()

    fun arrayJson(name: String): List<String> {
        val array = value.optJSONArray(name) ?: error("missing array $name")
        return (0 until array.length()).map {
            array.optJSONObject(it)?.toString() ?: error("$name item is not object")
        }
    }

    fun objectReader(name: String): JSONObjectReader = JSONObjectReader(value.optJSONObject(name) ?: error("missing object $name"))

    fun objectOrValueJson(name: String): String = value.opt(name)?.takeIf { it != JSONObject.NULL }?.toString() ?: error("missing $name")

    fun optionalObjectOrValueJson(name: String): String? = value.opt(name)?.takeIf { it != JSONObject.NULL }?.toString()

    fun objectJson(name: String): String = value.optJSONObject(name)?.toString() ?: error("missing object $name")
}

private fun decodeHostDescription(value: String): DshHostDescription {
    val root = JSONObjectReader(value)
    return DshHostDescription(
        version = root.string("version"),
        cwd = root.string("cwd"),
        provider = root.nullableString("provider"),
        model = root.nullableString("model"),
        attachedSessions = root.int("attachedSessions"),
        home = root.string("home"),
        canOpenPath = root.boolean("canOpenPath"),
        protocolVersion = root.optionalInt("protocolVersion"),
        installationId = root.nullableString("installationId"),
        platform = root.nullableString("platform"),
        capabilities = root.optionalArray("capabilities"),
    )
}

private fun decodeWorkspaceList(value: String, hostId: HostId): DshWorkspaceList {
    val root = JSONObjectReader(value)
    return DshWorkspaceList(
        items = root.arrayJson("items").map { decodeWorkspace(it, hostId) },
        archivedSessionIds = root.array("archivedSessionIds"),
    )
}

private fun decodeWorkspaceCreate(value: String, hostId: HostId): DshWorkspaceCreateResult {
    val root = JSONObjectReader(value)
    return DshWorkspaceCreateResult(
        workspace = decodeWorkspace(root.objectJson("workspace"), hostId),
        created = root.boolean("created"),
    )
}

private fun decodeWorkspace(json: String, hostId: HostId): DshWorkspace {
    val root = JSONObjectReader(json)
    val workspaceId = root.string("workspaceId")
    val sessionIds = root.array("sessionIds")
    return DshWorkspace(
        ref = DshWorkspaceRef(hostId, workspaceId),
        path = root.string("path"),
        title = root.string("title"),
        sessionRefs = sessionIds.map { DshSessionRef(hostId, it) },
        createdAt = root.string("createdAt"),
        updatedAt = root.string("updatedAt"),
        rawJson = json,
    )
}

private fun decodeSessionSummary(json: String, hostId: HostId): DshSessionSummary {
    val root = JSONObjectReader(json)
    val sessionId = root.string("sessionId")
    return DshSessionSummary(
        ref = DshSessionRef(hostId, sessionId),
        updatedAt = root.long("updatedAt"),
        running = root.boolean("running"),
        blank = root.boolean("blank"),
        parentSessionId = root.nullableString("parentSessionId"),
        origin = root.nullableString("origin"),
        cwd = root.nullableString("cwd"),
        agentPreset = root.nullableString("agentPreset"),
        rawJson = json,
    )
}

private fun decodeSessionModels(json: String): DshSessionModels {
    val root = JSONObject(json)
    val current = decodeModelSelection(root.getJSONObject("current").toString())
    val options = buildList {
        val groups = root.optJSONArray("groups") ?: org.json.JSONArray()
        for (groupIndex in 0 until groups.length()) {
            val group = groups.getJSONObject(groupIndex)
            val provider = group.getString("id")
            val providerName = group.optString("name", provider)
            val models = group.optJSONArray("models") ?: org.json.JSONArray()
            for (modelIndex in 0 until models.length()) {
                val model = models.getJSONObject(modelIndex)
                val reasoning = model.optJSONObject("reasoning")
                val efforts = reasoning?.optJSONArray("efforts")
                add(
                    DshModelOption(
                        provider = provider,
                        providerName = providerName,
                        model = model.getString("id"),
                        modelName = model.optString("name", model.getString("id")),
                        reasoningEfforts = buildList {
                            if (efforts != null) {
                                for (index in 0 until efforts.length()) {
                                    efforts.optJSONObject(index)?.optString("id")?.takeIf { it.isNotBlank() }?.let(::add)
                                }
                            }
                        },
                        defaultReasoningEffort = reasoning?.optString("defaultEffort")?.takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
    }

    return DshSessionModels(current, root.optBoolean("routable", false), options)
}

private fun decodeModelSelection(json: String): DshModelSelection {
    val root = JSONObject(json)
    return DshModelSelection(
        provider = root.getString("provider"),
        model = root.getString("model"),
        reasoningEffort = root.optString("reasoningEffort").takeIf { it.isNotBlank() },
    )
}
