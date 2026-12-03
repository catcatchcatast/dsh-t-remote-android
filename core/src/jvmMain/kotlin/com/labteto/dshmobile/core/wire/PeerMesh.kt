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
import kotlinx.io.Source
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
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
)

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
    private val activeHostProvider: () -> String? = { null },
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
        peerOrder.firstOrNull { peerOnlineCheck(it.id) }
            ?: peerOrder.firstOrNull()
            ?: throw RpcTransportException(0, "No peer hosts configured")

    private fun resolveContextualPeer(explicitHostId: String?): PeerEndpoint {
        if (!explicitHostId.isNullOrBlank()) {
            return peerOrder.firstOrNull { it.id == explicitHostId }
                ?: throw RpcTransportException(502, "Unknown remote host: $explicitHostId")
        }
        val activeId = activeHostProvider()
        if (!activeId.isNullOrBlank()) {
            val activePeer = peerOrder.firstOrNull { it.id == activeId && peerOnlineCheck(it.id) }
            if (activePeer != null) return activePeer
        }
        return primaryPeer()
    }

    override suspend fun post(path: String, body: String): RpcHttpResponse {
        if (path == "/api/session/list") return fanOutSessionList(path, body)

        val parsed = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val isEventResult = path == "/api/\$events/result"
        val idHost = PeerMeshIds.extractHostId(parsed, includeRequestId = isEventResult)
        val ctxHost = coroutineContext[PeerTargetHost]?.hostId
        val targetPeer = resolveContextualPeer(idHost ?: ctxHost)
        val transport = transports.getValue(targetPeer.id)

        val outboundBody = if (parsed != null) {
            var rewritten = PeerMeshIds.stripHostIds(parsed, targetPeer.id, includeRequestId = isEventResult)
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

        val resp = transport.post(path, outboundBody)
        if (resp.multipart != null || resp.body.isBlank()) return resp

        val respJson = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull()
            ?: return resp
        val resultObj = respJson["result"] as? JsonObject ?: return resp
        val valueEl = resultObj["value"] ?: return resp
        val taggedValue = PeerMeshIds.attachHostIds(valueEl, targetPeer.id)
        val taggedResult = JsonObject(resultObj + ("value" to taggedValue))
        val taggedResp = JsonObject(respJson + ("result" to taggedResult))
        return resp.copy(body = WireJson.encodeToString(JsonElement.serializer(), taggedResp))
    }

    private suspend fun fanOutSessionList(path: String, body: String): RpcHttpResponse = coroutineScope {
        val parsedReq = runCatching { WireJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val rpcId = parsedReq?.get("rpcId")?.jsonPrimitive?.contentOrNull ?: "mesh-session-list"

        val results = peerOrder.map { peer ->
            async {
                peer to runCatching { transports.getValue(peer.id).post(path, body) }
            }
        }.awaitAll()

        val mergedItems = mutableListOf<JsonObject>()
        var succeeded = 0
        var lastError: Throwable? = null
        for ((peer, outcome) in results) {
            val resp = outcome.getOrElse { err ->
                lastError = err
                continue
            }
            val root = runCatching { WireJson.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: continue
            val result = root["result"] as? JsonObject ?: continue
            if (result["ok"]?.jsonPrimitive?.contentOrNull != "true") continue
            succeeded++
            val value = result["value"] as? JsonObject ?: continue
            val items = value["items"] as? JsonArray ?: continue
            for (item in items) {
                val obj = item as? JsonObject ?: continue
                mergedItems += PeerMeshIds.attachHostIds(obj, peer.id) as JsonObject
            }
        }
        if (succeeded == 0 && lastError != null) {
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
                })
            })
        }
        RpcHttpResponse(200, WireJson.encodeToString(JsonElement.serializer(), envelope), "application/json")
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
    private val activeHostProvider: () -> String? = { null },
    private val socketFactory: ((PeerEndpoint, WsChannelSink) -> MuxSocket)? = null,
) : MuxSocket {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val announcedOpen = AtomicBoolean(false)
    private val emittedReady = AtomicBoolean(false)
    private val nextPeerStreamId = AtomicLong(1L)

    private val peerStates = ConcurrentHashMap<String, PeerConnectionState>()
    private val peerSockets = ConcurrentHashMap<String, MuxSocket>()
    private val peerReconnectJobs = ConcurrentHashMap<String, Job>()
    private val peerInitialFailed = ConcurrentHashMap<String, Throwable>()

    // Client-facing fan-out stream IDs
    @Volatile
    private var eventsClientStreamId: String? = null
    @Volatile
    private var eventsOpenPayload: JsonElement? = null
    @Volatile
    private var workspaceClientStreamId: String? = null
    @Volatile
    private var workspaceOpenPayload: JsonElement? = null

    // Per-peer active fan-out stream IDs: peerId -> peerStreamId
    private val eventsPeerStreams = ConcurrentHashMap<String, String>()
    private val workspacePeerStreams = ConcurrentHashMap<String, String>()

    // Merged workspace snapshot per peer so one peer's baseline never wipes another peer's workspaces
    private class PeerWorkspaceState(
        val workspaces: LinkedHashMap<String, JsonObject> = LinkedHashMap(),
        val workspaceOrder: MutableList<String> = mutableListOf(),
        val archivedSessionIds: MutableSet<String> = LinkedHashSet(),
        val pinnedSessionIds: MutableSet<String> = LinkedHashSet(),
        var initialized: Boolean = false,
    )
    private val workspaceStates = ConcurrentHashMap<String, PeerWorkspaceState>()
    private val workspaceLock = Any()

    // Direct 1-to-1 stream routing maps
    private data class DirectRoute(val peerId: String, val peerStreamId: String, val clientStreamId: String)
    private val directByClient = ConcurrentHashMap<String, DirectRoute>()
    private val directByPeerKey = ConcurrentHashMap<String, DirectRoute>() // "$peerId:$peerStreamId"

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        if (peers.isEmpty()) {
            sink.onClosed(RpcTransportException(0, "No peer hosts configured"))
            return
        }
        for (peer in peers) {
            updatePeerState(peer.id, PeerConnectionState.CONNECTING)
            connectPeer(peer, attempt = 0)
        }
    }

    private fun updatePeerState(peerId: String, state: PeerConnectionState) {
        val prev = peerStates.put(peerId, state)
        if (prev != state) onPeerStateChange(peerId, state)
    }

    private fun connectPeer(peer: PeerEndpoint, attempt: Int) {
        if (closed.get()) return
        val peerSink = object : WsChannelSink {
            override fun onOpen() {
                if (closed.get()) return
                peerInitialFailed.remove(peer.id)
                updatePeerState(peer.id, PeerConnectionState.CONNECTED)
                if (announcedOpen.compareAndSet(false, true)) {
                    sink.onOpen()
                }
                // Subscribe this newly-connected peer into active fan-out streams ($events + workspace/follow)
                eventsClientStreamId?.let { openEventsOnPeer(peer) }
                workspaceClientStreamId?.let { openWorkspaceOnPeer(peer) }
            }

            override fun onMessage(text: String) {
                if (closed.get()) return
                handlePeerMessage(peer, text)
            }

            override fun onClosed(cause: Throwable?) {
                if (closed.get()) return
                peerSockets.remove(peer.id)
                eventsPeerStreams.remove(peer.id)
                workspacePeerStreams.remove(peer.id)
                updatePeerState(peer.id, PeerConnectionState.OFFLINE)

                // Fail any direct streams owned by this peer cleanly (other peers stay untouched!)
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
                    peerInitialFailed[peer.id] = cause ?: RpcTransportException(0, "${peer.label} unreachable")
                    if (peerInitialFailed.size >= peers.size) {
                        val firstErr = peerInitialFailed.values.firstOrNull()
                        close()
                        sink.onClosed(firstErr)
                        return
                    }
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
        peerSockets[peer.id] = socket
        socket.start()
    }

    private fun schedulePeerReconnect(peer: PeerEndpoint, nextAttempt: Int) {
        peerReconnectJobs.remove(peer.id)?.cancel()
        if (closed.get()) return
        val backoffMs = (2_000L shl (nextAttempt - 1).coerceAtMost(3)).coerceAtMost(15_000L)
        peerReconnectJobs[peer.id] = scope.launch {
            delay(backoffMs)
            if (closed.get()) return@launch
            updatePeerState(peer.id, PeerConnectionState.CONNECTING)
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
                            if (peerStates[peer.id] == PeerConnectionState.CONNECTED) {
                                openEventsOnPeer(peer)
                            }
                        }
                        true
                    }
                    "workspace/follow" -> {
                        workspaceClientStreamId = clientStreamId
                        workspaceOpenPayload = payload
                        for (peer in peers) {
                            if (peerStates[peer.id] == PeerConnectionState.CONNECTED) {
                                openWorkspaceOnPeer(peer)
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
                    else -> {
                        val route = directByClient.remove(clientStreamId) ?: return true
                        directByPeerKey.remove("${route.peerId}:${route.peerStreamId}")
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

    private fun openDirectStream(clientStreamId: String, endpoint: String, payload: JsonElement?): Boolean {
        val targetHostId = PeerMeshIds.extractHostId(payload)
        val targetPeer = if (targetHostId != null) {
            peers.firstOrNull { it.id == targetHostId }
        } else {
            val activeId = activeHostProvider()
            peers.firstOrNull { it.id == activeId && peerStates[it.id] == PeerConnectionState.CONNECTED }
                ?: peers.firstOrNull { peerStates[it.id] == PeerConnectionState.CONNECTED }
                ?: peers.firstOrNull()
        }
        if (targetPeer == null || peerStates[targetPeer.id] != PeerConnectionState.CONNECTED) {
            emitToClient(buildJsonObject {
                put("type", "error")
                put("streamId", clientStreamId)
                put("error", buildJsonObject {
                    put("code", "peer-mesh/host-offline")
                    put("message", "${targetPeer?.label ?: targetHostId ?: "Host"} is offline")
                })
            })
            return true
        }
        val pSid = "d-${nextPeerStreamId.getAndIncrement()}"
        val route = DirectRoute(targetPeer.id, pSid, clientStreamId)
        directByClient[clientStreamId] = route
        directByPeerKey["${targetPeer.id}:$pSid"] = route
        val strippedPayload = payload?.let { PeerMeshIds.stripHostIds(it, targetPeer.id) }
        val openMsg = buildJsonObject {
            put("type", "open")
            put("streamId", pSid)
            put("endpoint", endpoint)
            if (strippedPayload != null) put("payload", strippedPayload)
        }
        return sendToPeer(targetPeer.id, openMsg)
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
                val tagged = PeerMeshIds.attachHostIds(frame, peer.id, includeRequestId = true)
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

        // 3. Direct 1-to-1 stream
        val route = directByPeerKey["${peer.id}:$peerStreamId"] ?: return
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
                directByPeerKey.remove("${peer.id}:$peerStreamId")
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
                "baseline" -> {
                    val container = (tagged["value"] as? JsonObject) ?: tagged
                    val itemsArr = (container["workspaces"] as? JsonArray) ?: (container["items"] as? JsonArray)
                    st.workspaces.clear()
                    st.workspaceOrder.clear()
                    st.archivedSessionIds.clear()
                    st.pinnedSessionIds.clear()
                    itemsArr?.forEach { item ->
                        val obj = item as? JsonObject ?: return@forEach
                        val wid = obj["workspaceId"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                        st.workspaces[wid] = obj
                    }
                    (container["workspaceIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.workspaceOrder::add)
                    }
                    (container["archivedSessionIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.archivedSessionIds::add)
                    }
                    (container["pinnedSessionIds"] as? JsonArray)?.forEach { id ->
                        id.jsonPrimitive.contentOrNull?.let(st.pinnedSessionIds::add)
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
                for (p in peers) {
                    val ps = workspaceStates[p.id] ?: continue
                    if (!ps.initialized) continue
                    allItems.addAll(ps.workspaces.values)
                    allOrder.addAll(ps.workspaceOrder)
                    allArchived.addAll(ps.archivedSessionIds)
                    allPinned.addAll(ps.pinnedSessionIds)
                }
                val merged = buildJsonObject {
                    put("type", "baseline")
                    put("workspaces", JsonArray(allItems))
                    put("workspaceIds", JsonArray(allOrder.map(::JsonPrimitive)))
                    put("archivedSessionIds", JsonArray(allArchived.map(::JsonPrimitive)))
                    put("pinnedSessionIds", JsonArray(allPinned.map(::JsonPrimitive)))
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
        for (job in peerReconnectJobs.values) job.cancel()
        peerReconnectJobs.clear()
        for ((peerId, sock) in peerSockets.entries.toList()) {
            peerSockets.remove(peerId)
            runCatching { sock.close() }
            updatePeerState(peerId, PeerConnectionState.OFFLINE)
        }
        scope.cancel()
    }
}
