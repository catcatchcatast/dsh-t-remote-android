package com.labteto.dshmobile.core.wire

import com.labteto.dshmobile.core.wire.dto.REMOTE_EVENT_STREAM_ENDPOINT
import com.labteto.dshmobile.core.wire.dto.REMOTE_STREAM_MUX_PATH
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Source
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** One peer host in the phone's direct 1-hop Tailnet mesh (same role as Desktop's targets.json). */
data class PeerEndpoint(
    val id: String,
    val label: String,
    val baseUrl: String,
    val bearerToken: String,
    val enabled: Boolean = true,
    val shortName: String = "",
) {
    /** Compact display label (custom abbreviation/codename if set, otherwise full [label]). */
    val displayLabel: String get() = shortName.trim().ifBlank { label }
}

private val LOCAL_SCOPE_HEADERS = mapOf("X-DSH-Gateway-Scope" to "local")

/**
 * Direct 1-hop multi-host [RpcTransport]:
 * - Connects directly to every configured peer's `https://<node>.example-tailnet.ts.net:58942` with
 *   `Authorization: Bearer <token>` + `X-DSH-Gateway-Scope: local` (anti-loop, zero middleman).
 * - Fans out `session/list` in parallel across all peers and tolerates any subset being offline.
 * - Routes every session/workspace/file RPC, download, and upload 1-hop directly to the owning peer.
 */
class PeerMeshRpcTransport(
    private val peers: List<PeerEndpoint>,
    private val client: OkHttpClient,
    connectTimeoutMs: Long = 15_000L,
    readTimeoutMs: Long = 30_000L,
    private val peerClientIds: () -> Map<String, String> = { emptyMap() },
    private val peerOnlineCheck: (String) -> Boolean = { true },
    private val peerStateCheck: (String) -> PeerConnectionState = { id ->
        if (peerOnlineCheck(id)) PeerConnectionState.CONNECTED else PeerConnectionState.OFFLINE
    },
    private val activeHostProvider: () -> String? = { null },
    private val perPeerFanOutTimeoutMs: Long = 15_000L,
    private val onEventResultSent: (hostId: String, taggedEventId: String) -> Unit = { _, _ -> },
    private val onNudgePeer: (hostId: String) -> Unit = {},
    transportFactory: ((PeerEndpoint) -> RpcTransport)? = null,
) : RpcTransport {

    private val transports: Map<String, RpcTransport> = peers.associate { peer ->
        peer.id to (transportFactory?.invoke(peer) ?: OkHttpRpcTransport(
            baseUrl = peer.baseUrl,
            client = client,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            authorization = if (peer.bearerToken.isNotBlank()) "Bearer ${peer.bearerToken}" else null,
            extraHeaders = LOCAL_SCOPE_HEADERS,
        ))
    }

    private val peerOrder: List<PeerEndpoint> = peers

    private fun primaryPeer(): PeerEndpoint =
        peerOrder.firstOrNull { peerStateCheck(it.id) == PeerConnectionState.CONNECTED }
            ?: peerOrder.firstOrNull { peerStateCheck(it.id) == PeerConnectionState.CONNECTING }
            ?: peerOrder.firstOrNull()
            ?: throw RpcTransportException(0, "No peer hosts configured")

    private suspend fun awaitConnectingPeer(peer: PeerEndpoint) {
        if (peerStateCheck(peer.id) != PeerConnectionState.CONNECTING) return
        val deadline = System.currentTimeMillis() + CONNECTING_WAIT_MS
        while (peerStateCheck(peer.id) == PeerConnectionState.CONNECTING && System.currentTimeMillis() < deadline) {
            delay(100L)
        }
    }

    private suspend fun resolveContextualPeer(explicitHostId: String?, allowDirectWhenOffline: Boolean = false): PeerEndpoint {
        if (!explicitHostId.isNullOrBlank()) {
            val peer = peerOrder.firstOrNull { it.id == explicitHostId }
                ?: throw RpcTransportException(502, "Unknown remote host: $explicitHostId")
            awaitConnectingPeer(peer)
            if (peerStateCheck(peer.id) == PeerConnectionState.OFFLINE) {
                if (allowDirectWhenOffline) {
                    onNudgePeer(peer.id)
                    return peer
                }
                throw RpcTransportException(503, "${peer.label} 已离线")
            }
            return peer
        }
        val activeId = activeHostProvider()
        if (!activeId.isNullOrBlank()) {
            val activePeer = peerOrder.firstOrNull { it.id == activeId }
            if (activePeer != null) {
                awaitConnectingPeer(activePeer)
                if (peerStateCheck(activePeer.id) == PeerConnectionState.OFFLINE) {
                    if (allowDirectWhenOffline) {
                        onNudgePeer(activePeer.id)
                        return activePeer
                    }
                    throw RpcTransportException(503, "${activePeer.label} 已离线")
                }
                return activePeer
            }
        }
        return primaryPeer()
    }

    override suspend fun post(path: String, body: String): RpcHttpResponse {
        val ctxHost = coroutineContext[PeerTargetHost]?.hostId
        if (ctxHost.isNullOrBlank()) {
            when (path) {
                "/api/session/list" -> return fanOutSessionList(path, body)
                "/api/session/search" -> return fanOutSessionSearch(path, body)
                "/api/schedule/catalog" -> return fanOutScheduleCatalog(path, body)
                "/api/schedule/list" -> return fanOutScheduleList(path, body)
            }
        }

        val parsed = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val isEventResult = path == "/api/\$events/result"
        val isSchedule = path.startsWith("/api/schedule/")
        val idHost = if (isSchedule) {
            PeerMeshIds.extractScheduleHostId(parsed)
        } else {
            PeerMeshIds.extractHostId(parsed, includeRequestId = isEventResult)
        }
        val targetPeer = resolveContextualPeer(
            explicitHostId = idHost ?: ctxHost,
            allowDirectWhenOffline = path in DIRECT_ATTEMPT_WHEN_OFFLINE_PATHS,
        )
        val transport = transports.getValue(targetPeer.id)

        val taggedEventId = if (isEventResult) {
            val args = (parsed?.get("payload") as? JsonObject)?.get("args") as? JsonObject
            (args?.get("eventId") as? JsonPrimitive)?.contentOrNull
        } else {
            null
        }

        val outboundBody = if (parsed != null) {
            var rewritten: JsonElement = if (isSchedule) {
                PeerMeshIds.stripScheduleIds(parsed, targetPeer.id)
            } else {
                PeerMeshIds.stripHostIds(parsed, targetPeer.id, includeRequestId = isEventResult)
            }
            if (isEventResult) {
                val realClientId = peerClientIds()[targetPeer.id]
                if (!realClientId.isNullOrBlank()) {
                    rewritten = rewriteClientId(rewritten, realClientId)
                }
            }
            WireJson.encodeToString(JsonElement.serializer(), rewritten)
        } else {
            body
        }

        val resp = postWithTransientRetry(path, targetPeer, transport, outboundBody)
        if (isEventResult && !taggedEventId.isNullOrBlank()) {
            onEventResultSent(targetPeer.id, taggedEventId)
        }
        if (resp.multipart != null || resp.body.isBlank()) return resp

        val respJson = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull()
            ?: return resp
        val resultObj = respJson["result"] as? JsonObject ?: return resp
        val valueEl = resultObj["value"] ?: return resp
        var taggedValue = PeerMeshIds.attachHostIds(valueEl, targetPeer.id)
        if (path == "/api/subagents/list") {
            taggedValue = PeerMeshIds.tagSubagentEntries(taggedValue, targetPeer.id)
        } else if (isSchedule) {
            taggedValue = PeerMeshIds.tagScheduleValue(path, taggedValue, targetPeer.id)
        } else if (path == "/api/session/list" && taggedValue is JsonObject) {
            taggedValue = JsonObject(
                taggedValue + ("meshRespondedHosts" to JsonArray(listOf(JsonPrimitive(targetPeer.id)))),
            )
        }
        val taggedResult = JsonObject(resultObj + ("value" to taggedValue))
        val taggedResp = JsonObject(respJson + ("result" to taggedResult))
        return resp.copy(body = WireJson.encodeToString(JsonElement.serializer(), taggedResp))
    }

    private fun fanOutTargets(): List<PeerEndpoint> {
        val active = peerOrder.filter {
            val st = peerStateCheck(it.id)
            st == PeerConnectionState.CONNECTED || st == PeerConnectionState.CONNECTING
        }
        return if (active.isNotEmpty()) active else peerOrder
    }

    private suspend fun fanOutPeers(
        path: String,
        body: String,
    ): List<Pair<PeerEndpoint, Result<RpcHttpResponse>>> = coroutineScope {
        fanOutTargets().map { peer ->
            async {
                val first = runCatching {
                    withTimeoutOrNull(perPeerFanOutTimeoutMs) {
                        transports.getValue(peer.id).post(path, body)
                    } ?: throw RpcTransportException(504, "${peer.label} timeout")
                }
                if (first.isSuccess || !isTransientRpcFailure(first.exceptionOrNull()!!)) {
                    return@async peer to first
                }
                // One bounded retry for large session lists (e.g. 1.4 MB over mobile Tailnet relay)
                // when the peer is still considered live.
                if (peerStateCheck(peer.id) == PeerConnectionState.OFFLINE) {
                    return@async peer to first
                }
                delay(300L)
                val second = runCatching {
                    withTimeoutOrNull(perPeerFanOutTimeoutMs) {
                        transports.getValue(peer.id).post(path, body)
                    } ?: throw RpcTransportException(504, "${peer.label} timeout")
                }
                peer to second
            }
        }.awaitAll()
    }

    private suspend fun fanOutSessionList(path: String, body: String): RpcHttpResponse {
        val parsedReq = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val rpcId = parsedReq?.get("rpcId")?.jsonPrimitive?.contentOrNull ?: "mesh-session-list"
        val results = fanOutPeers(path, body)

        val mergedItems = mutableListOf<JsonObject>()
        val respondedHosts = mutableListOf<String>()
        var lastError: Throwable? = null
        for ((peer, outcome) in results) {
            val resp = outcome.getOrElse { err ->
                lastError = err
                continue
            }
            val root = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: continue
            val result = root["result"] as? JsonObject ?: continue
            if (result["ok"]?.jsonPrimitive?.contentOrNull != "true") continue
            respondedHosts += peer.id
            val value = result["value"] as? JsonObject ?: continue
            val items = value["items"] as? JsonArray ?: continue
            for (item in items) {
                val obj = item as? JsonObject ?: continue
                mergedItems += PeerMeshIds.attachHostIds(obj, peer.id) as JsonObject
            }
        }
        if (respondedHosts.isEmpty() && lastError != null) {
            throw (lastError as? RpcTransportException)
                ?: RpcTransportException(0, "All peer hosts unreachable: ${lastError?.message}", lastError)
        }
        mergedItems.sortByDescending { it["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L }
        val envelope = buildJsonObject {
            put("type", "server-response")
            put("rpcId", rpcId)
            put("result", buildJsonObject {
                put("ok", true)
                put("value", buildJsonObject {
                    put("items", JsonArray(mergedItems))
                    put("meshRespondedHosts", JsonArray(respondedHosts.map(::JsonPrimitive)))
                })
            })
        }
        return RpcHttpResponse(200, WireJson.encodeToString(JsonElement.serializer(), envelope), "application/json")
    }

    private suspend fun fanOutSessionSearch(path: String, body: String): RpcHttpResponse {
        val parsedReq = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val rpcId = parsedReq?.get("rpcId")?.jsonPrimitive?.contentOrNull ?: "mesh-session-search"
        val results = fanOutPeers(path, body)

        val seen = LinkedHashSet<String>()
        val mergedItems = mutableListOf<JsonObject>()
        var hasMore = false
        var succeeded = 0
        var lastErrorResponse: RpcHttpResponse? = null
        var lastError: Throwable? = null
        for ((peer, outcome) in results) {
            val resp = outcome.getOrElse { err ->
                lastError = err
                continue
            }
            val root = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: continue
            val result = root["result"] as? JsonObject ?: continue
            if (result["ok"]?.jsonPrimitive?.contentOrNull != "true") {
                lastErrorResponse = resp
                continue
            }
            succeeded++
            val value = result["value"] as? JsonObject ?: continue
            if (value["hasMore"]?.jsonPrimitive?.booleanOrNull == true) hasMore = true
            val items = value["items"] as? JsonArray ?: continue
            for (item in items) {
                val obj = item as? JsonObject ?: continue
                val tagged = PeerMeshIds.attachHostIds(obj, peer.id) as JsonObject
                val sid = tagged["sessionId"]?.jsonPrimitive?.contentOrNull
                if (sid == null || seen.add(sid)) mergedItems += tagged
            }
        }
        if (succeeded == 0) {
            if (lastErrorResponse != null) return lastErrorResponse
            if (lastError != null) {
                throw (lastError as? RpcTransportException)
                    ?: RpcTransportException(0, "Search failed on all peers: ${lastError?.message}", lastError)
            }
        }
        val envelope = buildJsonObject {
            put("type", "server-response")
            put("rpcId", rpcId)
            put("result", buildJsonObject {
                put("ok", true)
                put("value", buildJsonObject {
                    put("items", JsonArray(mergedItems))
                    put("hasMore", JsonPrimitive(hasMore))
                })
            })
        }
        return RpcHttpResponse(200, WireJson.encodeToString(JsonElement.serializer(), envelope), "application/json")
    }

    private suspend fun fanOutScheduleCatalog(path: String, body: String): RpcHttpResponse {
        val parsedReq = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val rpcId = parsedReq?.get("rpcId")?.jsonPrimitive?.contentOrNull ?: "mesh-schedule-catalog"
        val results = fanOutPeers(path, body)

        val merged = mutableListOf<JsonElement>()
        var succeeded = 0
        var lastErrorResponse: RpcHttpResponse? = null
        var lastError: Throwable? = null
        for ((peer, outcome) in results) {
            val resp = outcome.getOrElse { err ->
                lastError = err
                continue
            }
            val root = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: continue
            val result = root["result"] as? JsonObject ?: continue
            if (result["ok"]?.jsonPrimitive?.contentOrNull != "true") {
                lastErrorResponse = resp
                continue
            }
            succeeded++
            val value = result["value"] as? JsonArray ?: continue
            val tagged = PeerMeshIds.tagScheduleValue(path, PeerMeshIds.attachHostIds(value, peer.id), peer.id) as JsonArray
            merged.addAll(tagged)
        }
        if (succeeded == 0) {
            if (lastErrorResponse != null) return lastErrorResponse
            if (lastError != null) {
                throw (lastError as? RpcTransportException)
                    ?: RpcTransportException(0, "Schedule catalog failed on all peers: ${lastError?.message}", lastError)
            }
        }
        val envelope = buildJsonObject {
            put("type", "server-response")
            put("rpcId", rpcId)
            put("result", buildJsonObject {
                put("ok", true)
                put("value", JsonArray(merged))
            })
        }
        return RpcHttpResponse(200, WireJson.encodeToString(JsonElement.serializer(), envelope), "application/json")
    }

    private suspend fun fanOutScheduleList(path: String, body: String): RpcHttpResponse {
        val parsedReq = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val rpcId = parsedReq?.get("rpcId")?.jsonPrimitive?.contentOrNull ?: "mesh-schedule-list"
        val results = fanOutPeers(path, body)

        val mergedItems = mutableListOf<JsonElement>()
        var shownTotal = 0
        var totalAll = 0
        var succeeded = 0
        var lastErrorResponse: RpcHttpResponse? = null
        var lastError: Throwable? = null
        for ((peer, outcome) in results) {
            val resp = outcome.getOrElse { err ->
                lastError = err
                continue
            }
            val root = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: continue
            val result = root["result"] as? JsonObject ?: continue
            if (result["ok"]?.jsonPrimitive?.contentOrNull != "true") {
                lastErrorResponse = resp
                continue
            }
            succeeded++
            val value = result["value"] as? JsonObject ?: continue
            val taggedObj = PeerMeshIds.tagScheduleValue(path, PeerMeshIds.attachHostIds(value, peer.id), peer.id) as JsonObject
            val items = taggedObj["items"] as? JsonArray
            if (items != null) mergedItems.addAll(items)
            shownTotal += taggedObj["shown"]?.jsonPrimitive?.intOrNull ?: (items?.size ?: 0)
            totalAll += taggedObj["total"]?.jsonPrimitive?.intOrNull ?: (items?.size ?: 0)
        }
        if (succeeded == 0) {
            if (lastErrorResponse != null) return lastErrorResponse
            if (lastError != null) {
                throw (lastError as? RpcTransportException)
                    ?: RpcTransportException(0, "Schedule list failed on all peers: ${lastError?.message}", lastError)
            }
        }
        val envelope = buildJsonObject {
            put("type", "server-response")
            put("rpcId", rpcId)
            put("result", buildJsonObject {
                put("ok", true)
                put("value", buildJsonObject {
                    put("items", JsonArray(mergedItems))
                    put("shown", JsonPrimitive(shownTotal))
                    put("total", JsonPrimitive(totalAll))
                })
            })
        }
        return RpcHttpResponse(200, WireJson.encodeToString(JsonElement.serializer(), envelope), "application/json")
    }

    override suspend fun <T> download(
        path: String,
        consume: (contentType: String?, contentDisposition: String?, body: Source) -> T,
    ): T {
        val (peer, cleanPath) = resolvePathRoute(path)
        return transports.getValue(peer.id).download(cleanPath, consume)
    }

    override suspend fun upload(
        path: String,
        contentType: String,
        contentLength: Long,
        body: Source,
        onProgress: ((sent: Long) -> Unit)?,
    ): RpcHttpResponse {
        val (peer, cleanPath) = resolvePathRoute(path)
        val resp = transports.getValue(peer.id).upload(cleanPath, contentType, contentLength, body, onProgress)
        if (resp.body.isBlank()) return resp
        val parsed = runCatching { WireJson.parseToJsonElement(resp.body) }.getOrNull() ?: return resp
        val tagged = PeerMeshIds.attachHostIds(parsed, peer.id)
        return resp.copy(body = WireJson.encodeToString(JsonElement.serializer(), tagged))
    }

    private suspend fun resolvePathRoute(path: String): Pair<PeerEndpoint, String> {
        val ctxHost = coroutineContext[PeerTargetHost]?.hostId
        val qIdx = path.indexOf('?')
        if (qIdx < 0) return resolveContextualPeer(ctxHost) to path
        val basePath = path.substring(0, qIdx)
        val query = path.substring(qIdx + 1)
        var targetHostId: String? = null
        val rewrittenParams = query.split('&').map { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@map part
            val key = part.substring(0, eq)
            val rawVal = part.substring(eq + 1)
            if (key == "sessionId" || key == "workspaceId" || key == "workspaceFileScopeId") {
                val decodedVal = runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                val dec = PeerMeshIds.decode(decodedVal)
                if (dec != null) {
                    targetHostId = dec.first
                    val encodedRaw = java.net.URLEncoder.encode(dec.second, "UTF-8").replace("+", "%20")
                    return@map "$key=$encodedRaw"
                }
            }
            part
        }
        val peer = resolveContextualPeer(targetHostId ?: ctxHost)
        return peer to "$basePath?${rewrittenParams.joinToString("&")}"
    }

    private suspend fun postWithTransientRetry(
        path: String,
        peer: PeerEndpoint,
        transport: RpcTransport,
        outboundBody: String,
    ): RpcHttpResponse {
        val retryable = path in IDEMPOTENT_READ_PATHS
        try {
            return transport.post(path, outboundBody)
        } catch (err: Throwable) {
            if (!retryable || !isTransientRpcFailure(err)) throw err
            delay(TRANSIENT_RETRY_DELAY_MS)
            awaitConnectingPeer(peer)
            return transport.post(path, outboundBody)
        }
    }

    private fun isTransientRpcFailure(err: Throwable): Boolean = when (err) {
        is RpcTransportException -> err.status in setOf(0, 502, 503, 504)
        is java.io.IOException -> true
        else -> false
    }

    private fun rewriteClientId(element: JsonElement, realClientId: String): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.mapValues { (k, v) ->
                if (k == "clientId" && v is JsonPrimitive && v.isString) JsonPrimitive(realClientId)
                else if (v is JsonObject || v is JsonArray) rewriteClientId(v, realClientId)
                else v
            },
        )
        is JsonArray -> JsonArray(element.map { rewriteClientId(it, realClientId) })
        else -> element
    }

    private companion object {
        const val CONNECTING_WAIT_MS = 2_500L
        const val TRANSIENT_RETRY_DELAY_MS = 400L
        val IDEMPOTENT_READ_PATHS = setOf(
            "/api/session/list",
            "/api/session/history",
            "/api/models/catalog",
            "/api/session/modelCatalog",
            "/api/session/search",
            "/api/skills/list",
            "/api/commands/list",
            "/api/agentPresets/list",
            "/api/permissionPresets/catalog",
            "/api/permissions/catalog",
            "/api/subagents/list",
            "/api/workspace/files",
        )
        val DIRECT_ATTEMPT_WHEN_OFFLINE_PATHS = setOf(
            "/api/session/prompt",
            "/api/subagents/prompt",
            "/api/commands/execute",
            "/api/session/cancel",
            "/api/subagents/interruptByUser",
            "/api/subagents/interruptByParent",
            "/api/userQuestions/answer",
            "/api/\$events/result",
        )
    }
}

/**
 * Direct 1-hop multi-host [MuxSocket]:
 * - Maintains one independent `/api/remote.mux` WebSocket per peer (`X-DSH-Gateway-Scope: local`).
 * - Opens immediately once ANY peer connects; offline peers reconnect independently in background.
 * - Aggregates `$events` and `workspace/follow` across all online peers.
 * - Routes all per-session streams (`session/follow`, `session/control`, `job/follow`, `terminal/attach`)
 *   1-hop directly to the owning peer.
 */
class PeerMeshMuxSocket(
    private val peers: List<PeerEndpoint>,
    private val client: OkHttpClient,
    private val sink: WsChannelSink,
    private val onPeerStateChange: (hostId: String, state: PeerConnectionState) -> Unit = { _, _ -> },
    private val onPeerClientId: (hostId: String, clientId: String) -> Unit = { _, _ -> },
    private val onPeerHostInfo: (hostId: String, home: String?) -> Unit = { _, _ -> },
    private val onPeerDisconnected: (hostId: String) -> Unit = {},
    private val onPeerSocketReopened: (hostId: String) -> Unit = {},
    private val activeHostProvider: () -> String? = { null },
    private val offlineGraceForegroundMs: Long = DEFAULT_OFFLINE_GRACE_FOREGROUND_MS,
    private val offlineGraceBackgroundMs: Long = DEFAULT_OFFLINE_GRACE_BACKGROUND_MS,
    private val directOpenTimeoutMs: Long = DEFAULT_DIRECT_OPEN_TIMEOUT_MS,
    private val socketFactory: ((PeerEndpoint, WsChannelSink) -> MuxSocket)? = null,
) : MuxSocket {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val announcedOpen = AtomicBoolean(false)
    private val emittedReady = AtomicBoolean(false)
    private val nextPeerStreamId = AtomicLong(1L)
    @Volatile
    private var backgroundMode: Boolean = false

    /** Switches reconnect backoff between snappy foreground recovery and low-battery background intervals. */
    fun setBackgroundMode(background: Boolean) {
        val prev = backgroundMode
        backgroundMode = background
        if (prev && !background) {
            nudgeOfflinePeers()
        }
    }

    private val peerStates = ConcurrentHashMap<String, PeerConnectionState>()
    private val socketStates = ConcurrentHashMap<String, PeerConnectionState>()
    private val everConnectedPeers = ConcurrentHashMap.newKeySet<String>()
    private val offlineGraceJobs = ConcurrentHashMap<String, Job>()
    private val peerSockets = ConcurrentHashMap<String, MuxSocket>()
    private val peerReconnectJobs = ConcurrentHashMap<String, Job>()
    private val peerInitialFailed = ConcurrentHashMap<String, Throwable>()
    private val lastPeerInboundMs = ConcurrentHashMap<String, Long>()
    private val directOpenWatchdogs = ConcurrentHashMap<String, Job>()
    private val retriedDirectStreamIds = ConcurrentHashMap.newKeySet<String>()
    private data class PendingDirectOpen(val clientStreamId: String, val endpoint: String, val payload: JsonElement?)
    private val pendingDirectOpens = ConcurrentHashMap<String, MutableList<PendingDirectOpen>>()

    // Client-facing fan-out stream IDs
    @Volatile
    private var eventsClientStreamId: String? = null
    @Volatile
    private var eventsOpenPayload: JsonElement? = null
    @Volatile
    private var workspaceClientStreamId: String? = null
    @Volatile
    private var workspaceOpenPayload: JsonElement? = null
    @Volatile
    private var controlClientStreamId: String? = null
    @Volatile
    private var controlOpenPayload: JsonElement? = null

    // Per-peer active fan-out stream IDs: peerId -> peerStreamId
    private val eventsPeerStreams = ConcurrentHashMap<String, String>()
    private val workspacePeerStreams = ConcurrentHashMap<String, String>()
    private val controlPeerStreams = ConcurrentHashMap<String, String>()

    // Active pending waterfall eventIds (tagged with __<peerId>) per peer for disconnect cleanup
    private val pendingWaterfalls = ConcurrentHashMap<String, MutableSet<String>>()

    // Merged workspace snapshot per peer so one peer's baseline never wipes another peer's workspaces
    private class PeerWorkspaceState(
        val workspaces: LinkedHashMap<String, JsonObject> = LinkedHashMap(),
        val workspaceOrder: MutableList<String> = mutableListOf(),
        val archivedSessionIds: MutableSet<String> = LinkedHashSet(),
        val pinnedSessionIds: MutableSet<String> = LinkedHashSet(),
        var supportsPinning: Boolean = false,
        var initialized: Boolean = false,
    )
    private val workspaceStates = ConcurrentHashMap<String, PeerWorkspaceState>()
    private val workspaceLock = Any()

    // Direct 1-to-1 stream routing maps
    private class DirectRoute(val peerId: String, val peerStreamId: String, val clientStreamId: String) {
        val receivedFirstFrame = AtomicBoolean(false)
    }
    private val directByClient = ConcurrentHashMap<String, DirectRoute>()
    private val directByPeerKey = ConcurrentHashMap<String, DirectRoute>() // "$peerId:$peerStreamId"

    /** Removes a waterfall eventId once this client has submitted `$events/result` (hosts do not echo `cancel`). */
    fun clearPendingWaterfall(hostId: String, taggedEventId: String) {
        pendingWaterfalls[hostId]?.remove(taggedEventId)
    }

    /** Immediately retries offline peers without waiting for exponential backoff (e.g., on manual pull-to-refresh). */
    fun nudgeOfflinePeers() {
        if (closed.get() || !started.get()) return
        for (peer in peers) {
            if (socketStates[peer.id] != PeerConnectionState.CONNECTED) {
                nudgePeer(peer.id)
            }
        }
    }

    /** Immediately triggers a reconnect attempt for a specific non-connected peer. */
    fun nudgePeer(peerId: String) {
        if (closed.get() || !started.get()) return
        val peer = peers.firstOrNull { it.id == peerId } ?: return
        if (socketStates[peer.id] == PeerConnectionState.CONNECTED) return
        peerReconnectJobs.remove(peer.id)?.cancel()
        socketStates[peer.id] = PeerConnectionState.CONNECTING
        if (peerStates[peer.id] == PeerConnectionState.OFFLINE) {
            updatePeerState(peer.id, PeerConnectionState.CONNECTING)
        }
        connectPeer(peer, attempt = 0)
    }

    /**
     * Called on an actual OS network handoff (Wi-Fi <-> 5G or network recovery):
     * nudges offline/connecting peers (aborting any stuck dial on the dead interface) and recycles
     * connected sockets that may have become half-open. When [forceAll] is true (a confirmed OS
     * interface/route handoff), every connected peer socket is silently recycled inside the grace
     * window regardless of [staleThresholdMs].
     */
    fun onNetworkChanged(staleThresholdMs: Long = DEFAULT_NETWORK_STALE_MS, forceAll: Boolean = false) {
        if (closed.get() || !started.get()) return
        val now = System.currentTimeMillis()
        for (peer in peers) {
            if (socketStates[peer.id] != PeerConnectionState.CONNECTED) {
                nudgePeer(peer.id)
            } else {
                val lastInbound = lastPeerInboundMs[peer.id] ?: 0L
                if (forceAll || now - lastInbound >= staleThresholdMs) {
                    forceReconnectPeer(peer.id)
                }
            }
        }
    }

    /**
     * Tears down a suspected half-open zombie socket for [peerId] and immediately dials a fresh
     * replacement inside the silent offline-grace window so the UI does not flash offline.
     */
    fun forceReconnectPeer(peerId: String) {
        if (closed.get() || !started.get()) return
        val peer = peers.firstOrNull { it.id == peerId } ?: return
        peerReconnectJobs.remove(peer.id)?.cancel()
        val oldSocket = peerSockets.remove(peer.id)
        eventsPeerStreams.remove(peer.id)
        workspacePeerStreams.remove(peer.id)
        controlPeerStreams.remove(peer.id)
        cancelPeerDirectWatchdogs(peer.id)

        // Fail active direct streams on this peer cleanly; once the replacement socket opens,
        // onPeerSocketReopened notifies upper layers to re-subscribe session/follow & job/list.
        val activeRoutes = directByClient.values.filter { it.peerId == peer.id }
        for (route in activeRoutes) {
            directByClient.remove(route.clientStreamId)
            directByPeerKey.remove("${route.peerId}:${route.peerStreamId}")
            emitToClient(buildJsonObject {
                put("type", "error")
                put("streamId", route.clientStreamId)
                put("error", buildJsonObject {
                    put("code", "peer-mesh/host-disconnected")
                    put("message", "${peer.label} reconnecting")
                })
            })
        }

        // Keep UI badge stable during silent reconnect when this peer was previously connected.
        val graceMs = if (backgroundMode) offlineGraceBackgroundMs else offlineGraceForegroundMs
        if (peer.id in everConnectedPeers && graceMs > 0L && peerStates[peer.id] == PeerConnectionState.CONNECTED) {
            socketStates[peer.id] = PeerConnectionState.CONNECTING
            if (!offlineGraceJobs.containsKey(peer.id)) {
                offlineGraceJobs[peer.id] = scope.launch {
                    delay(graceMs)
                    if (closed.get()) return@launch
                    if (socketStates[peer.id] != PeerConnectionState.CONNECTED) {
                        commitPeerOffline(peer)
                    }
                }
            }
        } else {
            socketStates[peer.id] = PeerConnectionState.CONNECTING
            if (peerStates[peer.id] == PeerConnectionState.OFFLINE) {
                updatePeerState(peer.id, PeerConnectionState.CONNECTING)
            }
        }

        runCatching { oldSocket?.close() }
        connectPeer(peer, attempt = 0)
    }

    private fun cancelPeerDirectWatchdogs(peerId: String) {
        val prefix = "$peerId:"
        for (key in directOpenWatchdogs.keys.toList()) {
            if (key.startsWith(prefix)) {
                directOpenWatchdogs.remove(key)?.cancel()
            }
        }
    }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        if (peers.isEmpty()) {
            sink.onClosed(RpcTransportException(0, "No peer hosts configured"))
            return
        }
        for (peer in peers) {
            socketStates[peer.id] = PeerConnectionState.CONNECTING
            updatePeerState(peer.id, PeerConnectionState.CONNECTING)
            connectPeer(peer, attempt = 0)
        }
    }

    private fun updatePeerState(peerId: String, state: PeerConnectionState) {
        val prev = peerStates.put(peerId, state)
        if (prev != state) onPeerStateChange(peerId, state)
    }

    private fun commitPeerOffline(peer: PeerEndpoint) {
        offlineGraceJobs.remove(peer.id)?.cancel()
        socketStates[peer.id] = PeerConnectionState.OFFLINE
        onPeerDisconnected(peer.id)

        // Withdraw any pending approval/question waterfalls owned by this peer
        val orphanedEvents = pendingWaterfalls.remove(peer.id)?.toList().orEmpty()
        val evCid = eventsClientStreamId
        if (evCid != null && orphanedEvents.isNotEmpty()) {
            for (evId in orphanedEvents) {
                emitToClient(buildJsonObject {
                    put("type", "item")
                    put("streamId", evCid)
                    put("value", buildJsonObject {
                        put("type", "cancel")
                        put("eventId", evId)
                    })
                })
            }
        }

        // Fail any direct streams queued during the grace reconnect window
        val queued = pendingDirectOpens.remove(peer.id).orEmpty()
        for (pending in queued) {
            emitToClient(buildJsonObject {
                put("type", "error")
                put("streamId", pending.clientStreamId)
                put("error", buildJsonObject {
                    put("code", "peer-mesh/host-offline")
                    put("message", "${peer.label} is offline")
                })
            })
        }

        updatePeerState(peer.id, PeerConnectionState.OFFLINE)
    }

    private fun connectPeer(peer: PeerEndpoint, attempt: Int) {
        if (closed.get()) return
        val socketHolder = java.util.concurrent.atomic.AtomicReference<MuxSocket?>(null)
        val peerSink = object : WsChannelSink {
            private fun isCurrentSocket(): Boolean {
                val mine = socketHolder.get() ?: return false
                return peerSockets[peer.id] === mine
            }

            override fun onOpen() {
                if (closed.get() || !isCurrentSocket()) return
                val wasPreviouslyConnected = peer.id in everConnectedPeers
                val prevPeerState = peerStates[peer.id]
                lastPeerInboundMs[peer.id] = System.currentTimeMillis()
                offlineGraceJobs.remove(peer.id)?.cancel()
                peerInitialFailed.remove(peer.id)
                everConnectedPeers.add(peer.id)
                socketStates[peer.id] = PeerConnectionState.CONNECTED
                updatePeerState(peer.id, PeerConnectionState.CONNECTED)
                if (announcedOpen.compareAndSet(false, true)) {
                    sink.onOpen()
                }
                // Subscribe this newly-connected peer into active fan-out streams ($events + workspace/follow + session/control)
                eventsClientStreamId?.let { openEventsOnPeer(peer) }
                workspaceClientStreamId?.let { openWorkspaceOnPeer(peer) }
                controlClientStreamId?.let { openControlOnPeer(peer) }
                // Flush any direct streams queued during a brief grace-window reconnect
                val queued = pendingDirectOpens.remove(peer.id).orEmpty()
                for (pending in queued) {
                    openDirectStreamNow(peer, pending.clientStreamId, pending.endpoint, pending.payload)
                }
                // When a peer reconnects inside the silent grace window (e.g. forceReconnectPeer on network
                // handoff or fast jitter recovery), peerStates stayed CONNECTED so updatePeerState() was a
                // no-op. Notify upper layers so dropped direct streams (session/follow, job/list) re-attach.
                if (wasPreviouslyConnected && prevPeerState == PeerConnectionState.CONNECTED) {
                    onPeerSocketReopened(peer.id)
                }
            }

            override fun onMessage(text: String) {
                if (closed.get() || !isCurrentSocket()) return
                lastPeerInboundMs[peer.id] = System.currentTimeMillis()
                handlePeerMessage(peer, text)
            }

            override fun onClosed(cause: Throwable?) {
                if (closed.get() || !isCurrentSocket()) return
                peerSockets.remove(peer.id, socketHolder.get())
                eventsPeerStreams.remove(peer.id)
                workspacePeerStreams.remove(peer.id)
                controlPeerStreams.remove(peer.id)
                cancelPeerDirectWatchdogs(peer.id)

                // Fail any active direct streams owned by this peer cleanly (other peers stay untouched!)
                val dropped = directByClient.values.filter { it.peerId == peer.id }
                for (route in dropped) {
                    directByClient.remove(route.clientStreamId)
                    directByPeerKey.remove("${route.peerId}:${route.peerStreamId}")
                    emitToClient(buildJsonObject {
                        put("type", "error")
                        put("streamId", route.clientStreamId)
                        put("error", buildJsonObject {
                            put("code", "peer-mesh/host-disconnected")
                            put("message", "${peer.label} disconnected")
                        })
                    })
                }

                // If NO peer ever opened yet and ALL peers have failed initial connect, notify ConnectionLoop
                if (!announcedOpen.get()) {
                    commitPeerOffline(peer)
                    peerInitialFailed[peer.id] = cause ?: RpcTransportException(0, "${peer.label} unreachable")
                    if (peerInitialFailed.size >= peers.size) {
                        val firstErr = peerInitialFailed.values.firstOrNull()
                        close()
                        sink.onClosed(firstErr)
                        return
                    }
                    schedulePeerReconnect(peer, attempt + 1)
                    return
                }

                val graceMs = if (backgroundMode) offlineGraceBackgroundMs else offlineGraceForegroundMs
                if (peer.id in everConnectedPeers && graceMs > 0L && peerStates[peer.id] == PeerConnectionState.CONNECTED) {
                    // Brief disconnect hysteresis: keep UI state stable while fast retries run so transient
                    // Tailnet / Wi-Fi / 5G jitter does not flash "offline" or wipe running state.
                    socketStates[peer.id] = PeerConnectionState.CONNECTING
                    if (!offlineGraceJobs.containsKey(peer.id)) {
                        offlineGraceJobs[peer.id] = scope.launch {
                            delay(graceMs)
                            if (closed.get()) return@launch
                            if (socketStates[peer.id] != PeerConnectionState.CONNECTED) {
                                commitPeerOffline(peer)
                            }
                        }
                    }
                } else if (!offlineGraceJobs.containsKey(peer.id)) {
                    commitPeerOffline(peer)
                } else {
                    socketStates[peer.id] = PeerConnectionState.CONNECTING
                }

                // Schedule independent background reconnect for this peer only
                schedulePeerReconnect(peer, attempt + 1)
            }
        }

        val socket = socketFactory?.invoke(peer, peerSink) ?: WsChannel(
            url = resolveHarnessUrl(peer.baseUrl, REMOTE_STREAM_MUX_PATH).toString(),
            client = client,
            sink = peerSink,
            authorization = if (peer.bearerToken.isNotBlank()) "Bearer ${peer.bearerToken}" else null,
            extraHeaders = LOCAL_SCOPE_HEADERS,
        )
        socketHolder.set(socket)
        val previous = peerSockets.put(peer.id, socket)
        if (previous != null && previous !== socket) {
            runCatching { previous.close() }
        }
        socket.start()
    }

    private fun schedulePeerReconnect(peer: PeerEndpoint, nextAttempt: Int) {
        peerReconnectJobs.remove(peer.id)?.cancel()
        if (closed.get()) return
        val baseMs = if (backgroundMode) {
            when (nextAttempt) {
                1 -> 2_000L
                2 -> 5_000L
                3 -> 10_000L
                4 -> 20_000L
                else -> 30_000L
            }
        } else {
            when (nextAttempt) {
                1 -> 250L
                2 -> 600L
                3 -> 1_200L
                4 -> 2_500L
                5 -> 5_000L
                else -> 10_000L
            }
        }
        val jitter = ((baseMs * 0.2).toLong()).coerceAtLeast(50L)
        val backoffMs = baseMs + kotlin.random.Random.nextLong(-jitter / 2, jitter + 1)
        peerReconnectJobs[peer.id] = scope.launch {
            delay(backoffMs.coerceAtLeast(200L))
            if (closed.get()) return@launch
            socketStates[peer.id] = PeerConnectionState.CONNECTING
            if (!offlineGraceJobs.containsKey(peer.id) && !backgroundMode) {
                updatePeerState(peer.id, PeerConnectionState.CONNECTING)
            }
            connectPeer(peer, nextAttempt)
        }
    }

    override fun send(text: String): Boolean {
        if (closed.get()) return false
        val msg = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
        val type = msg["type"]?.jsonPrimitive?.contentOrNull ?: return false
        val clientStreamId = msg["streamId"]?.jsonPrimitive?.contentOrNull ?: return false

        return when (type) {
            "open" -> {
                val endpoint = msg["endpoint"]?.jsonPrimitive?.contentOrNull ?: return false
                val payload = msg["payload"]
                when (endpoint) {
                    REMOTE_EVENT_STREAM_ENDPOINT -> {
                        eventsClientStreamId = clientStreamId
                        eventsOpenPayload = payload
                        for (peer in peers) {
                            if (socketStates[peer.id] == PeerConnectionState.CONNECTED) {
                                openEventsOnPeer(peer)
                            }
                        }
                        true
                    }
                    "workspace/follow" -> {
                        workspaceClientStreamId = clientStreamId
                        workspaceOpenPayload = payload
                        for (peer in peers) {
                            if (socketStates[peer.id] == PeerConnectionState.CONNECTED) {
                                openWorkspaceOnPeer(peer)
                            }
                        }
                        true
                    }
                    "session/control" -> {
                        controlClientStreamId = clientStreamId
                        controlOpenPayload = payload
                        for (peer in peers) {
                            if (socketStates[peer.id] == PeerConnectionState.CONNECTED) {
                                openControlOnPeer(peer)
                            }
                        }
                        true
                    }
                    else -> openDirectStream(clientStreamId, endpoint, payload)
                }
            }
            "cancel" -> {
                when (clientStreamId) {
                    eventsClientStreamId -> {
                        eventsClientStreamId = null
                        for ((peerId, pSid) in eventsPeerStreams.entries.toList()) {
                            eventsPeerStreams.remove(peerId)
                            sendToPeer(peerId, buildJsonObject { put("type", "cancel"); put("streamId", pSid) })
                        }
                        true
                    }
                    workspaceClientStreamId -> {
                        workspaceClientStreamId = null
                        for ((peerId, pSid) in workspacePeerStreams.entries.toList()) {
                            workspacePeerStreams.remove(peerId)
                            sendToPeer(peerId, buildJsonObject { put("type", "cancel"); put("streamId", pSid) })
                        }
                        true
                    }
                    controlClientStreamId -> {
                        controlClientStreamId = null
                        for ((peerId, pSid) in controlPeerStreams.entries.toList()) {
                            controlPeerStreams.remove(peerId)
                            sendToPeer(peerId, buildJsonObject { put("type", "cancel"); put("streamId", pSid) })
                        }
                        true
                    }
                    else -> {
                        for (list in pendingDirectOpens.values) {
                            synchronized(list) { list.removeAll { it.clientStreamId == clientStreamId } }
                        }
                        retriedDirectStreamIds.remove(clientStreamId)
                        val route = directByClient.remove(clientStreamId) ?: return true
                        val pKey = "${route.peerId}:${route.peerStreamId}"
                        directOpenWatchdogs.remove(pKey)?.cancel()
                        directByPeerKey.remove(pKey)
                        sendToPeer(route.peerId, buildJsonObject { put("type", "cancel"); put("streamId", route.peerStreamId) })
                    }
                }
            }
            "item", "end" -> {
                val route = directByClient[clientStreamId] ?: return false
                val stripped = if (type == "item" && msg["value"] != null) {
                    JsonObject(msg + ("streamId" to JsonPrimitive(route.peerStreamId)) +
                        ("value" to PeerMeshIds.stripHostIds(msg["value"]!!, route.peerId)))
                } else {
                    JsonObject(msg + ("streamId" to JsonPrimitive(route.peerStreamId)))
                }
                sendToPeer(route.peerId, stripped)
            }
            else -> false
        }
    }

    private fun openEventsOnPeer(peer: PeerEndpoint) {
        if (eventsPeerStreams.containsKey(peer.id)) return
        val pSid = "ev-${nextPeerStreamId.getAndIncrement()}"
        eventsPeerStreams[peer.id] = pSid
        val openMsg = buildJsonObject {
            put("type", "open")
            put("streamId", pSid)
            put("endpoint", REMOTE_EVENT_STREAM_ENDPOINT)
            eventsOpenPayload?.let { put("payload", it) }
        }
        sendToPeer(peer.id, openMsg)
    }

    private fun openWorkspaceOnPeer(peer: PeerEndpoint) {
        if (workspacePeerStreams.containsKey(peer.id)) return
        val pSid = "ws-${nextPeerStreamId.getAndIncrement()}"
        workspacePeerStreams[peer.id] = pSid
        val openMsg = buildJsonObject {
            put("type", "open")
            put("streamId", pSid)
            put("endpoint", "workspace/follow")
            workspaceOpenPayload?.let { put("payload", it) }
        }
        sendToPeer(peer.id, openMsg)
    }

    private fun openControlOnPeer(peer: PeerEndpoint) {
        if (controlPeerStreams.containsKey(peer.id)) return
        val pSid = "ctl-${nextPeerStreamId.getAndIncrement()}"
        controlPeerStreams[peer.id] = pSid
        val openMsg = buildJsonObject {
            put("type", "open")
            put("streamId", pSid)
            put("endpoint", "session/control")
            controlOpenPayload?.let { put("payload", it) }
        }
        sendToPeer(peer.id, openMsg)
    }

    private fun openDirectStream(clientStreamId: String, endpoint: String, payload: JsonElement?): Boolean {
        val targetHostId = PeerMeshIds.extractHostId(payload)
        val targetPeer = if (targetHostId != null) {
            peers.firstOrNull { it.id == targetHostId }
        } else {
            val activeId = activeHostProvider()
            val configuredActive = activeId?.takeIf { it.isNotBlank() }?.let { aid -> peers.firstOrNull { it.id == aid } }
            configuredActive
                ?: peers.firstOrNull { socketStates[it.id] == PeerConnectionState.CONNECTED }
                ?: peers.firstOrNull()
        }
        if (targetPeer == null) {
            emitToClient(buildJsonObject {
                put("type", "error")
                put("streamId", clientStreamId)
                put("error", buildJsonObject {
                    put("code", "peer-mesh/host-offline")
                    put("message", "${targetHostId ?: "Host"} is offline")
                })
            })
            return true
        }
        if (socketStates[targetPeer.id] != PeerConnectionState.CONNECTED) {
            // While a previously-connected peer is inside its silent grace-window reconnect,
            // buffer direct stream opens (e.g. session/follow) so they attach seamlessly on reconnect.
            if (offlineGraceJobs.containsKey(targetPeer.id)) {
                val list = pendingDirectOpens.computeIfAbsent(targetPeer.id) { mutableListOf() }
                synchronized(list) { list.add(PendingDirectOpen(clientStreamId, endpoint, payload)) }
                return true
            }
            emitToClient(buildJsonObject {
                put("type", "error")
                put("streamId", clientStreamId)
                put("error", buildJsonObject {
                    put("code", "peer-mesh/host-offline")
                    put("message", "${targetPeer.label} is offline")
                })
            })
            return true
        }
        return openDirectStreamNow(targetPeer, clientStreamId, endpoint, payload)
    }

    private fun openDirectStreamNow(
        targetPeer: PeerEndpoint,
        clientStreamId: String,
        endpoint: String,
        payload: JsonElement?,
    ): Boolean {
        val pSid = "d-${nextPeerStreamId.getAndIncrement()}"
        val pKey = "${targetPeer.id}:$pSid"
        val route = DirectRoute(targetPeer.id, pSid, clientStreamId)
        directByClient[clientStreamId] = route
        directByPeerKey[pKey] = route
        val strippedPayload = payload?.let { PeerMeshIds.stripHostIds(it, targetPeer.id) }
        val openMsg = buildJsonObject {
            put("type", "open")
            put("streamId", pSid)
            put("endpoint", endpoint)
            if (strippedPayload != null) put("payload", strippedPayload)
        }
        val sent = sendToPeer(targetPeer.id, openMsg)
        if (!sent) {
            directByClient.remove(clientStreamId, route)
            directByPeerKey.remove(pKey, route)
            return false
        }
        // Guard against half-open zombie WebSockets over embedded tsnet: if a direct stream
        // receives zero frames within directOpenTimeoutMs, recycle the peer's socket silently
        // and replay the open once on the fresh connection instead of hanging on a skeleton.
        if (directOpenTimeoutMs > 0L && !route.receivedFirstFrame.get()) {
            val job = scope.launch {
                delay(directOpenTimeoutMs)
                if (closed.get() || route.receivedFirstFrame.get()) return@launch
                if (directByPeerKey[pKey] !== route) return@launch
                directOpenWatchdogs.remove(pKey)
                directByClient.remove(clientStreamId, route)
                directByPeerKey.remove(pKey, route)
                if (retriedDirectStreamIds.add(clientStreamId)) {
                    val list = pendingDirectOpens.computeIfAbsent(targetPeer.id) { mutableListOf() }
                    synchronized(list) { list.add(PendingDirectOpen(clientStreamId, endpoint, payload)) }
                    forceReconnectPeer(targetPeer.id)
                } else {
                    retriedDirectStreamIds.remove(clientStreamId)
                    emitToClient(buildJsonObject {
                        put("type", "error")
                        put("streamId", clientStreamId)
                        put("error", buildJsonObject {
                            put("code", "peer-mesh/stream-timeout")
                            put("message", "${targetPeer.label} stream timed out")
                        })
                    })
                }
            }
            directOpenWatchdogs[pKey] = job
            if (route.receivedFirstFrame.get()) {
                directOpenWatchdogs.remove(pKey, job)
                job.cancel()
            }
        }
        return true
    }

    private fun handlePeerMessage(peer: PeerEndpoint, text: String) {
        val msg = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val type = msg["type"]?.jsonPrimitive?.contentOrNull ?: return
        val peerStreamId = msg["streamId"]?.jsonPrimitive?.contentOrNull ?: return

        // 1. $events fan-out
        if (eventsPeerStreams[peer.id] == peerStreamId) {
            if (type == "item") {
                val frame = msg["value"] as? JsonObject ?: return
                val frameType = frame["type"]?.jsonPrimitive?.contentOrNull
                val cSid = eventsClientStreamId ?: return
                if (frameType == "ready") {
                    val realClientId = frame["clientId"]?.jsonPrimitive?.contentOrNull
                    if (!realClientId.isNullOrBlank()) onPeerClientId(peer.id, realClientId)
                    val peerHome = (frame["host"] as? JsonObject)?.get("home")?.jsonPrimitive?.contentOrNull
                    onPeerHostInfo(peer.id, peerHome)
                    if (emittedReady.compareAndSet(false, true)) {
                        val meshTitle = if (peers.size == 1) peers.first().label else "Tailnet (${peers.size})"
                        val hostObj = (frame["host"] as? JsonObject)?.let { h ->
                            JsonObject(h + ("name" to JsonPrimitive(meshTitle)))
                        }
                        val readyFrame = JsonObject(
                            frame + ("clientId" to JsonPrimitive("mesh-client")) +
                                (if (hostObj != null) mapOf("host" to hostObj) else emptyMap()),
                        )
                        emitToClient(buildJsonObject {
                            put("type", "item")
                            put("streamId", cSid)
                            put("value", readyFrame)
                        })
                    }
                    return
                }
                val tagged = PeerMeshIds.tagRemoteEventFrame(frame, peer.id)
                val taggedEventId = (tagged["eventId"] as? JsonPrimitive)?.contentOrNull
                if (frameType == "waterfall" && !taggedEventId.isNullOrBlank()) {
                    val set = pendingWaterfalls.computeIfAbsent(peer.id) {
                        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
                    }
                    if (set.size >= 64) set.clear()
                    set.add(taggedEventId)
                } else if (frameType == "cancel" && !taggedEventId.isNullOrBlank()) {
                    pendingWaterfalls[peer.id]?.remove(taggedEventId)
                }
                emitToClient(buildJsonObject {
                    put("type", "item")
                    put("streamId", cSid)
                    put("value", tagged)
                })
            }
            return
        }

        // 2. workspace/follow fan-out (merged snapshot across all online peers)
        if (workspacePeerStreams[peer.id] == peerStreamId) {
            if (type == "item") {
                val frame = msg["value"] as? JsonObject ?: return
                handleWorkspaceFrame(peer, frame)
            }
            return
        }

        // 3. session/control fan-out (zero-cache 1:1 tagged pass-through; Baseline carries hostId)
        if (controlPeerStreams[peer.id] == peerStreamId) {
            if (type == "item") {
                val frame = msg["value"] as? JsonObject ?: return
                val cSid = controlClientStreamId ?: return
                val tagged = PeerMeshIds.tagSessionControlFrame(frame, peer.id)
                emitToClient(buildJsonObject {
                    put("type", "item")
                    put("streamId", cSid)
                    put("value", tagged)
                })
            }
            return
        }

        // 4. Direct 1-to-1 stream
        val pKey = "${peer.id}:$peerStreamId"
        val route = directByPeerKey[pKey] ?: return
        route.receivedFirstFrame.set(true)
        directOpenWatchdogs.remove(pKey)?.cancel()
        retriedDirectStreamIds.remove(route.clientStreamId)
        when (type) {
            "item" -> {
                val value = msg["value"] ?: return
                val tagged = PeerMeshIds.attachHostIds(value, peer.id)
                emitToClient(buildJsonObject {
                    put("type", "item")
                    put("streamId", route.clientStreamId)
                    put("value", tagged)
                })
            }
            "end", "error" -> {
                directByClient.remove(route.clientStreamId)
                directByPeerKey.remove(pKey)
                emitToClient(JsonObject(msg + ("streamId" to JsonPrimitive(route.clientStreamId))))
            }
        }
    }

    private fun handleWorkspaceFrame(peer: PeerEndpoint, rawFrame: JsonObject) {
        val cSid = workspaceClientStreamId ?: return
        val tagged = PeerMeshIds.attachHostIds(rawFrame, peer.id) as JsonObject
        val frameType = tagged["type"]?.jsonPrimitive?.contentOrNull ?: return

        var emitMergedBaseline = false
        synchronized(workspaceLock) {
            val st = workspaceStates.computeIfAbsent(peer.id) { PeerWorkspaceState() }
            when (frameType) {
                "baseline", "replace" -> {
                    val container = (tagged["value"] as? JsonObject) ?: tagged
                    val itemsArr = (container["workspaces"] as? JsonArray) ?: (container["items"] as? JsonArray)
                    st.workspaces.clear()
                    st.workspaceOrder.clear()
                    st.archivedSessionIds.clear()
                    st.pinnedSessionIds.clear()
                    val fallbackOrder = mutableListOf<String>()
                    itemsArr?.forEach { item ->
                        val obj = item as? JsonObject ?: return@forEach
                        val wid = obj["workspaceId"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        st.workspaces[wid] = obj
                        fallbackOrder.add(wid)
                    }
                    val orderArr = container["workspaceIds"] as? JsonArray
                    if (orderArr != null) {
                        orderArr.forEach { id -> id.jsonPrimitive.contentOrNull?.let(st.workspaceOrder::add) }
                    } else {
                        st.workspaceOrder.addAll(fallbackOrder)
                    }
                    (container["archivedSessionIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.archivedSessionIds::add)
                    }
                    val pinnedArr = container["pinnedSessionIds"] as? JsonArray
                    if (pinnedArr != null) {
                        st.supportsPinning = true
                        pinnedArr.forEach { id -> id.jsonPrimitive.contentOrNull?.let(st.pinnedSessionIds::add) }
                    } else {
                        st.supportsPinning = false
                    }
                    st.initialized = true
                    emitMergedBaseline = true
                }
                "upsert" -> {
                    val ws = tagged["workspace"] as? JsonObject
                    val wid = ws?.get("workspaceId")?.jsonPrimitive?.contentOrNull
                    if (ws != null && wid != null) {
                        st.workspaces[wid] = ws
                        if (wid !in st.workspaceOrder) st.workspaceOrder.add(wid)
                    }
                }
                "remove" -> {
                    val wid = tagged["workspaceId"]?.jsonPrimitive?.contentOrNull
                    if (wid != null) {
                        st.workspaces.remove(wid)
                        st.workspaceOrder.remove(wid)
                    }
                }
                "order" -> {
                    st.workspaceOrder.clear()
                    (tagged["workspaceIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.workspaceOrder::add)
                    }
                    emitMergedBaseline = true
                }
                "archived" -> {
                    st.archivedSessionIds.clear()
                    (tagged["archivedSessionIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.archivedSessionIds::add)
                    }
                    emitMergedBaseline = true
                }
                "pinned", "pins" -> {
                    st.supportsPinning = true
                    st.pinnedSessionIds.clear()
                    val arr = (tagged["pinnedSessionIds"] as? JsonArray) ?: (tagged["pins"] as? JsonArray)
                    arr?.forEach { id -> id.jsonPrimitive.contentOrNull?.let(st.pinnedSessionIds::add) }
                    emitMergedBaseline = true
                }
            }
            if (emitMergedBaseline) {
                val allItems = mutableListOf<JsonObject>()
                val allOrder = mutableListOf<String>()
                val allArchived = mutableListOf<String>()
                val allPinned = mutableListOf<String>()
                var anySupportsPinning = false
                for (p in peers) {
                    val ps = workspaceStates[p.id] ?: continue
                    if (!ps.initialized) continue
                    allItems.addAll(ps.workspaces.values)
                    allOrder.addAll(ps.workspaceOrder)
                    allArchived.addAll(ps.archivedSessionIds)
                    if (ps.supportsPinning) {
                        anySupportsPinning = true
                        allPinned.addAll(ps.pinnedSessionIds)
                    }
                }
                val merged = buildJsonObject {
                    put("type", "baseline")
                    put("workspaces", JsonArray(allItems))
                    put("workspaceIds", JsonArray(allOrder.map(::JsonPrimitive)))
                    put("archivedSessionIds", JsonArray(allArchived.map(::JsonPrimitive)))
                    if (anySupportsPinning) {
                        put("pinnedSessionIds", JsonArray(allPinned.map(::JsonPrimitive)))
                    }
                }
                emitToClient(buildJsonObject {
                    put("type", "item")
                    put("streamId", cSid)
                    put("value", merged)
                })
                return
            }
        }
        // Incremental upsert / remove can forward directly
        emitToClient(buildJsonObject {
            put("type", "item")
            put("streamId", cSid)
            put("value", tagged)
        })
    }

    private fun sendToPeer(peerId: String, obj: JsonObject): Boolean {
        val sock = peerSockets[peerId] ?: return false
        return sock.send(WireJson.encodeToString(JsonElement.serializer(), obj))
    }

    private fun emitToClient(obj: JsonObject) {
        if (closed.get()) return
        sink.onMessage(WireJson.encodeToString(JsonElement.serializer(), obj))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (job in offlineGraceJobs.values) job.cancel()
        offlineGraceJobs.clear()
        for (job in directOpenWatchdogs.values) job.cancel()
        directOpenWatchdogs.clear()
        retriedDirectStreamIds.clear()
        pendingDirectOpens.clear()
        for (job in peerReconnectJobs.values) job.cancel()
        peerReconnectJobs.clear()
        for ((peerId, sock) in peerSockets.entries.toList()) {
            peerSockets.remove(peerId)
            runCatching { sock.close() }
            socketStates[peerId] = PeerConnectionState.OFFLINE
            updatePeerState(peerId, PeerConnectionState.OFFLINE)
        }
        scope.cancel()
    }

    private companion object {
        const val DEFAULT_OFFLINE_GRACE_FOREGROUND_MS = 4_500L
        const val DEFAULT_OFFLINE_GRACE_BACKGROUND_MS = 12_000L
        const val DEFAULT_DIRECT_OPEN_TIMEOUT_MS = 5_000L
        const val DEFAULT_NETWORK_STALE_MS = 8_000L
    }
}
