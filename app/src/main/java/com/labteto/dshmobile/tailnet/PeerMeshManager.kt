package com.labteto.dshmobile.tailnet

import android.content.Context
import com.labteto.dshmobile.connection.HostConfig
import com.labteto.dshmobile.core.wire.HostBadgeInfo
import com.labteto.dshmobile.core.wire.MuxSocket
import com.labteto.dshmobile.core.wire.PeerConnectionState
import com.labteto.dshmobile.core.wire.PeerEndpoint
import com.labteto.dshmobile.core.wire.PeerMeshMuxSocket
import com.labteto.dshmobile.core.wire.PeerMeshRpcTransport
import com.labteto.dshmobile.core.wire.PeerPairingCodec
import com.labteto.dshmobile.core.wire.PeerPairingPayload
import com.labteto.dshmobile.core.wire.RpcTransport
import com.labteto.dshmobile.core.wire.WsChannelSink
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the phone's dynamic direct 1-hop Tailnet peer list, per-peer live status,
 * active-session host context, QR pairing redemption, and remote DSH restart.
 */
@Singleton
class PeerMeshManager @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val peerClientIds = ConcurrentHashMap<String, String>()
    private val activeHostRef = AtomicReference<String?>(null)
    private val activeMuxRef = AtomicReference<PeerMeshMuxSocket?>(null)
    @Volatile
    private var liveActiveHostProvider: (() -> String?)? = null
    @Volatile
    private var backgroundMode: Boolean = false

    private val _peers = MutableStateFlow(loadPeers())
    val peers: StateFlow<List<PeerEndpoint>> = _peers.asStateFlow()

    private val _peerBadges = MutableStateFlow(initialBadges(_peers.value))
    val peerBadges: StateFlow<Map<String, HostBadgeInfo>> = _peerBadges.asStateFlow()

    private val _peerHomes = MutableStateFlow<Map<String, String>>(emptyMap())
    val peerHomes: StateFlow<Map<String, String>> = _peerHomes.asStateFlow()

    private val _peerConnectedEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val peerConnectedEvents: SharedFlow<String> = _peerConnectedEvents.asSharedFlow()

    private val _peerOfflineEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val peerOfflineEvents: SharedFlow<String> = _peerOfflineEvents.asSharedFlow()

    fun setBackgroundMode(background: Boolean) {
        backgroundMode = background
        activeMuxRef.get()?.setBackgroundMode(background)
    }

    fun nudgeOfflinePeers() {
        activeMuxRef.get()?.nudgeOfflinePeers()
    }

    fun onNetworkChanged(forceAll: Boolean = false) {
        activeMuxRef.get()?.onNetworkChanged(forceAll = forceAll)
    }

    fun hasOfflinePeers(): Boolean {
        val badges = _peerBadges.value
        return badges.isNotEmpty() && badges.values.any { it.state != PeerConnectionState.CONNECTED }
    }

    fun allPeersOffline(): Boolean {
        val badges = _peerBadges.value
        return badges.isNotEmpty() && badges.values.all { it.state != PeerConnectionState.CONNECTED }
    }

    fun clearAllPeers() {
        peerClientIds.clear()
        _peerHomes.value = emptyMap()
        activeHostRef.set(null)
        prefs.edit().remove(KEY_PEERS_JSON).remove(KEY_BEARER_TOKEN).apply()
        _peers.value = emptyList()
        _peerBadges.value = emptyMap()
    }

    fun isMeshHost(config: HostConfig?): Boolean =
        config != null && config.host.equals(MESH_VIRTUAL_HOST, ignoreCase = true)

    fun meshHostConfig(): HostConfig {
        val enabledCount = _peers.value.count { it.enabled }
        val displayName = when (enabledCount) {
            0 -> "Tailnet 多机直连"
            1 -> _peers.value.first { it.enabled }.displayLabel
            else -> "Tailnet ($enabledCount 台电脑)"
        }
        return HostConfig(
            id = MESH_HOST_ID,
            name = displayName,
            host = MESH_VIRTUAL_HOST,
            port = 58942,
            useTls = true,
        )
    }

    fun setActiveHostId(hostId: String?) {
        activeHostRef.set(hostId?.takeIf { it.isNotBlank() })
    }

    fun bindActiveHostProvider(provider: () -> String?) {
        liveActiveHostProvider = provider
    }

    private fun currentActiveHostId(): String? =
        liveActiveHostProvider?.invoke()?.takeIf { it.isNotBlank() } ?: activeHostRef.get()

    fun currentBearerToken(): String = prefs.getString(KEY_BEARER_TOKEN, "").orEmpty().trim()

    fun saveBearerToken(token: String) {
        val cleaned = token.trim()
        prefs.edit().putString(KEY_BEARER_TOKEN, cleaned).apply()
        val updated = _peers.value.map { p ->
            if (p.bearerToken.isBlank()) p.copy(bearerToken = cleaned) else p
        }
        savePeers(updated)
    }

    fun upsertPeer(peer: PeerEndpoint) {
        val normalizedUrl = peer.baseUrl.trim().trimEnd('/')
        val existing = _peers.value.firstOrNull {
            it.id.equals(peer.id.trim(), ignoreCase = true) || it.baseUrl.equals(normalizedUrl, ignoreCase = true)
        }
        val clean = peer.copy(
            id = peer.id.trim(),
            label = peer.label.trim().ifBlank { existing?.label?.takeIf { it.isNotBlank() } ?: humanizeHostId(peer.id.trim()) },
            baseUrl = normalizedUrl,
            bearerToken = peer.bearerToken.trim(),
            shortName = peer.shortName.trim().ifBlank { existing?.shortName.orEmpty() },
        )
        val next = _peers.value.filterNot {
            it.id.equals(clean.id, ignoreCase = true) || it.baseUrl.equals(clean.baseUrl, ignoreCase = true)
        } + clean
        savePeers(next)
    }

    /** Updates a paired host's display name and/or compact abbreviation/codename in-place without re-pairing. */
    fun updatePeerAlias(peerId: String, label: String? = null, shortName: String) {
        val trimmedShort = shortName.trim()
        val trimmedLabel = label?.trim()
        val next = _peers.value.map { peer ->
            if (peer.id == peerId) {
                peer.copy(
                    label = if (!trimmedLabel.isNullOrBlank()) trimmedLabel else peer.label,
                    shortName = trimmedShort,
                )
            } else {
                peer
            }
        }
        savePeers(next)
    }

    fun removePeer(peerId: String) {
        val next = _peers.value.filterNot { it.id == peerId }
        peerClientIds.remove(peerId)
        _peerHomes.update { it - peerId }
        if (activeHostRef.get() == peerId) activeHostRef.set(null)
        savePeers(next)
    }

    fun setPeerEnabled(peerId: String, enabled: Boolean) {
        val next = _peers.value.map { if (it.id == peerId) it.copy(enabled = enabled) else it }
        savePeers(next)
    }

    fun savePeers(next: List<PeerEndpoint>) {
        val arr = JSONArray()
        for (p in next) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("label", p.label)
                    put("baseUrl", p.baseUrl)
                    put("bearerToken", p.bearerToken)
                    put("enabled", p.enabled)
                    if (p.shortName.isNotBlank()) put("shortName", p.shortName)
                },
            )
        }
        prefs.edit().putString(KEY_PEERS_JSON, arr.toString()).apply()
        _peers.value = next
        val prev = _peerBadges.value
        _peerBadges.value = next.filter { it.enabled }.associate { p ->
            p.id to HostBadgeInfo(
                hostId = p.id,
                label = p.label,
                state = prev[p.id]?.state ?: PeerConnectionState.OFFLINE,
                shortName = p.shortName,
            )
        }
    }

    /**
     * Pairs a computer from a scanned QR code or pasted pairing URI (`dsh-peer://pair?...` or `dsh-peer://direct?...`).
     * Redeems one-time pairing codes over the embedded Tailnet [client] and saves the minted peer token.
     */
    suspend fun pairFromQr(rawQr: String, client: OkHttpClient): Result<PeerEndpoint> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = PeerPairingCodec.parse(rawQr)
                ?: error("无效的配对二维码或链接")
            val endpoint = when (payload) {
                is PeerPairingPayload.DirectToken -> PeerEndpoint(
                    id = payload.id,
                    label = payload.label,
                    baseUrl = payload.baseUrl,
                    bearerToken = payload.token,
                    enabled = true,
                )
                is PeerPairingPayload.CodePairing -> {
                    val bodyJson = JSONObject().put("code", payload.code).toString()
                    val req = Request.Builder()
                        .url("${payload.baseUrl.trimEnd('/')}/_gateway/pair")
                        .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val text = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            val errCode = runCatching { JSONObject(text).optString("error") }.getOrNull()
                            error(
                                when {
                                    resp.code == 401 || errCode == "PAIRING_CODE_INVALID" -> "配对码已过期或无效，请在电脑端刷新二维码"
                                    resp.code == 403 -> "Tailnet 节点未获允许（403）"
                                    resp.code == 429 -> "请求过于频繁，请稍后再试"
                                    else -> "配对失败（HTTP ${resp.code}）"
                                },
                            )
                        }
                        val json = JSONObject(text)
                        val secret = json.optString("secret", "").trim()
                        if (secret.length < 16) error("电脑端未返回有效密钥")
                        PeerEndpoint(
                            id = payload.id,
                            label = payload.label,
                            baseUrl = payload.baseUrl,
                            bearerToken = secret,
                            enabled = true,
                        )
                    }
                }
            }
            upsertPeer(endpoint)
            endpoint
        }
    }

    /** Sends an authenticated peer-scoped restart request (`POST /_gateway/restart`) to [peerId]. */
    suspend fun restartPeer(peerId: String, client: OkHttpClient): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val peer = effectivePeers().firstOrNull { it.id == peerId }
                ?: error("未找到该电脑配置")
            val reqBuilder = Request.Builder()
                .url("${peer.baseUrl.trimEnd('/')}/_gateway/restart")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("X-DSH-Gateway-Scope", "local")
            if (peer.bearerToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${peer.bearerToken}")
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    val code = runCatching { JSONObject(text).optString("error") }.getOrNull()
                    error(
                        when {
                            resp.code == 401 || resp.code == 403 -> "无重启权限，请重新扫码配对"
                            resp.code == 501 || code == "RESTART_UNSUPPORTED" -> "该电脑当前运行时不支持远程重启"
                            else -> "重启请求失败（HTTP ${resp.code}）"
                        },
                    )
                }
            }
        }
    }

    fun createTransport(
        client: OkHttpClient,
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
    ): RpcTransport {
        val activePeers = effectivePeers()
        return PeerMeshRpcTransport(
            peers = activePeers,
            client = client,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            peerClientIds = { HashMap(peerClientIds) },
            peerOnlineCheck = { id -> _peerBadges.value[id]?.state == PeerConnectionState.CONNECTED },
            peerStateCheck = { id -> _peerBadges.value[id]?.state ?: PeerConnectionState.OFFLINE },
            activeHostProvider = { currentActiveHostId() },
            onEventResultSent = { hostId, taggedEventId ->
                activeMuxRef.get()?.clearPendingWaterfall(hostId, taggedEventId)
            },
            onNudgePeer = { hostId ->
                activeMuxRef.get()?.nudgePeer(hostId)
            },
        )
    }

    fun createMuxSocket(
        client: OkHttpClient,
        sink: WsChannelSink,
    ): MuxSocket {
        val activePeers = effectivePeers()
        // Use a balanced 20s client pingInterval on peer WebSockets: gives mobile/Tailnet Pongs
        // a full 20s tolerance (avoiding false disconnects on brief jitter) while guaranteeing
        // half-open zombie sockets over loopback tsnet are detected and silently recycled within 20-40s.
        val wsClient = client.newBuilder()
            .pingInterval(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val mux = PeerMeshMuxSocket(
            peers = activePeers,
            client = wsClient,
            sink = sink,
            onPeerStateChange = { hostId, state ->
                val livePeer = _peers.value.firstOrNull { it.id == hostId }
                    ?: activePeers.firstOrNull { it.id == hostId }
                val label = livePeer?.label ?: humanizeHostId(hostId)
                val shortName = livePeer?.shortName.orEmpty()
                val prevState = _peerBadges.value[hostId]?.state
                _peerBadges.update { cur ->
                    cur + (hostId to HostBadgeInfo(hostId = hostId, label = label, state = state, shortName = shortName))
                }
                if (state == PeerConnectionState.CONNECTED && prevState != PeerConnectionState.CONNECTED) {
                    _peerConnectedEvents.tryEmit(hostId)
                } else if (state == PeerConnectionState.OFFLINE && prevState == PeerConnectionState.CONNECTED) {
                    _peerOfflineEvents.tryEmit(hostId)
                }
            },
            onPeerClientId = { hostId, cid ->
                peerClientIds[hostId] = cid
            },
            onPeerHostInfo = { hostId, home ->
                if (!home.isNullOrBlank()) {
                    _peerHomes.update { cur -> cur + (hostId to home) }
                }
            },
            onPeerDisconnected = { hostId ->
                peerClientIds.remove(hostId)
            },
            onPeerSocketReopened = { hostId ->
                _peerConnectedEvents.tryEmit(hostId)
            },
            activeHostProvider = { currentActiveHostId() },
        )
        mux.setBackgroundMode(backgroundMode)
        activeMuxRef.set(mux)
        return mux
    }

    private fun effectivePeers(): List<PeerEndpoint> {
        val fallbackToken = currentBearerToken()
        return _peers.value
            .filter { it.enabled }
            .map { p ->
                if (p.bearerToken.isNotBlank() || fallbackToken.isBlank()) p else p.copy(bearerToken = fallbackToken)
            }
    }

    private fun loadPeers(): List<PeerEndpoint> {
        val raw = prefs.getString(KEY_PEERS_JSON, null)
        val fallbackToken = prefs.getString(KEY_BEARER_TOKEN, "").orEmpty().trim()
        if (!raw.isNullOrBlank()) {
            val parsed = runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id", "").trim()
                        val label = o.optString("label", "").trim().ifBlank { humanizeHostId(id) }
                        val baseUrl = o.optString("baseUrl", "").trim().trimEnd('/')
                        val tok = o.optString("bearerToken", "").trim().ifBlank { fallbackToken }
                        val enabled = o.optBoolean("enabled", true)
                        val shortName = o.optString("shortName", "").trim()
                        if (id.isNotBlank() && baseUrl.isNotBlank()) {
                            add(PeerEndpoint(id = id, label = label, baseUrl = baseUrl, bearerToken = tok, enabled = enabled, shortName = shortName))
                        }
                    }
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return emptyList()
    }

    private fun initialBadges(list: List<PeerEndpoint>): Map<String, HostBadgeInfo> =
        list.filter { it.enabled }.associate { p -> p.id to HostBadgeInfo(p.id, p.label, PeerConnectionState.OFFLINE, p.shortName) }

    companion object {
        const val MESH_VIRTUAL_HOST = "tailnet-mesh"
        const val MESH_HOST_ID = "tailnet-peer-mesh"
        private const val PREFS_NAME = "dsh_peer_mesh"
        private const val KEY_PEERS_JSON = "peers_json"
        private const val KEY_BEARER_TOKEN = "bearer_token"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun humanizeHostId(hostId: String): String =
            hostId.split('-', '_').filter { it.isNotBlank() }
                .joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
                .ifBlank { hostId }
    }
}
