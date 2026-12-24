package com.labteto.dshmobile.tailnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Proxy as AndroidProxy
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

data class TsnetProxy(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
)

data class TailnetPeerItem(
    val stableId: String,
    val hostname: String,
    val dnsName: String?,
    val os: String?,
    val ips: List<String>,
    val online: Boolean,
)

data class TailnetUiState(
    val state: String = "stopped",
    val backendState: String? = null,
    val version: String? = null,
    val loggedIn: Boolean = false,
    val ips: List<String> = emptyList(),
    val authUrl: String? = null,
    val peers: List<TailnetPeerItem> = emptyList(),
    val proxyReady: Boolean = false,
    val busy: Boolean = false,
    val autoStart: Boolean = false,
    val error: String? = null,
)

/**
 * Self-contained embedded Tailscale (tsnet) lifecycle manager backed by `dsh-tsnet.aar`.
 * Runs entirely in-process via a loopback SOCKS5 proxy — zero Android VPN permission required.
 */
@Singleton
class TailnetManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val stateDir = File(context.noBackupFilesDir, "dsh-tsnet")

    private var bridge: ReflectiveBridge? = null
    @Volatile
    private var activeProxy: TsnetProxy? = null

    private val _uiState = MutableStateFlow(
        TailnetUiState(autoStart = prefs.getBoolean(KEY_AUTO_START, false)),
    )
    val uiState: StateFlow<TailnetUiState> = _uiState.asStateFlow()

    init {
        if (prefs.getBoolean(KEY_AUTO_START, false)) {
            scope.launch { start() }
        }
    }

    fun currentProxy(): TsnetProxy? = activeProxy

    /**
     * Resolves a Tailscale MagicDNS name (`*.ts.net`) or peer short hostname directly from
     * in-process tsnet peer state so OkHttp can perform real HTTPS/WSS TLS+SNI verification
     * against `tailscale cert` certificates without requiring system Tailscale VPN.
     */
    fun resolveTailnetAddresses(hostname: String): List<java.net.InetAddress>? {
        if (activeProxy == null) return null
        val q = hostname.trim().lowercase().removeSuffix(".")
        if (q.isEmpty()) return null
        val peer = _uiState.value.peers.firstOrNull { p ->
            val dns = p.dnsName?.trim()?.lowercase()?.removeSuffix(".")
            val shortDns = dns?.substringBefore('.')
            dns == q || shortDns == q || p.hostname.trim().lowercase() == q
        } ?: return null
        val ordered = peer.ips.sortedBy { if (it.contains(':')) 1 else 0 }
        val resolved = ordered.mapNotNull { ip -> runCatching { java.net.InetAddress.getByName(ip) }.getOrNull() }
        return resolved.takeIf { it.isNotEmpty() }
    }

    /**
     * Blocking DNS helper for OkHttp's background thread: if a `*.ts.net` lookup arrives while
     * embedded tsnet is still starting up (or stopped with saved credentials), waits briefly
     * for `running` + peers so OkHttp never falls back to system/Clash Fake-IP DNS.
     */
    fun resolveTailnetAddressesBlocking(hostname: String, waitMs: Long = 15_000L): List<java.net.InetAddress>? {
        resolveTailnetAddresses(hostname)?.let { return it }
        val q = hostname.trim().lowercase().removeSuffix(".")
        if (!q.endsWith(".ts.net")) return null
        if (_uiState.value.state == "stopped" && stateDir.exists()) {
            scope.launch { start() }
        }
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            resolveTailnetAddresses(q)?.let { return it }
            val st = _uiState.value.state
            if (st == "needs_login") return null
            if (st == "no_state" || st == "starting" || st == "running") {
                runCatching { kotlinx.coroutines.runBlocking { refresh() } }
                resolveTailnetAddresses(q)?.let { return it }
            }
            try {
                Thread.sleep(80L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return resolveTailnetAddresses(q)
    }

    fun setAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        _uiState.value = _uiState.value.copy(autoStart = enabled)
    }

    suspend fun start() = mutex.withLock {
        _uiState.value = _uiState.value.copy(busy = true, error = null)
        try {
            val handle = bridge ?: createBridge().also { bridge = it }
            val startRaw = handle.start(buildStartConfigJson())
            parseError(startRaw)?.let { throw IllegalStateException(it) }
            refreshLocked(handle)
            // Poll tightly while tsnet transitions from `no_state`/`starting` -> `running` so activeProxy & peers are ready ASAP.
            var attempts = 0
            while ((_uiState.value.state == "no_state" || _uiState.value.state == "starting") && attempts < 180) {
                attempts++
                kotlinx.coroutines.delay(80L)
                refreshLocked(handle)
            }
        } catch (t: Throwable) {
            _uiState.value = _uiState.value.copy(
                busy = false,
                error = t.message ?: "Failed to start embedded Tailscale",
            )
        }
    }

    suspend fun refresh() = mutex.withLock {
        val handle = bridge ?: return@withLock
        try {
            refreshLocked(handle)
        } catch (t: Throwable) {
            _uiState.value = _uiState.value.copy(
                busy = false,
                error = t.message ?: "Failed to refresh Tailscale status",
            )
        }
    }

    /**
     * Pushes a fresh Android network-interface & default-route snapshot into the running embedded
     * tsnet bridge and triggers an immediate DERP break + UDP rebind + ReSTUN so connectivity
     * recovers within ~1–2s after a Wi-Fi <-> cellular / VPN handoff.
     */
    suspend fun notifyNetworkChanged(): Boolean = mutex.withLock {
        val handle = bridge ?: return@withLock false
        if (_uiState.value.state != "running" && _uiState.value.state != "starting") {
            return@withLock false
        }
        val t0 = System.currentTimeMillis()
        try {
            val cfgJson = buildStartConfigJson()
            val startRaw = handle.start(cfgJson)
            parseError(startRaw)?.let { err ->
                android.util.Log.w("TailnetManager", "notifyNetworkChanged bridge warning: $err")
            }
            refreshLocked(handle)
            val elapsed = System.currentTimeMillis() - t0
            android.util.Log.i(
                "TailnetManager",
                "notifyNetworkChanged completed in ${elapsed}ms (state=${_uiState.value.state}, peers=${_uiState.value.peers.size})",
            )
            true
        } catch (t: Throwable) {
            android.util.Log.w("TailnetManager", "notifyNetworkChanged failed: ${t.message}")
            false
        }
    }

    suspend fun stop() = mutex.withLock {
        _uiState.value = _uiState.value.copy(busy = true, error = null)
        activeProxy = null
        val handle = bridge
        bridge = null
        try {
            handle?.close()
        } catch (_: Throwable) {
            // best-effort teardown
        }
        _uiState.value = TailnetUiState(
            state = "stopped",
            autoStart = prefs.getBoolean(KEY_AUTO_START, false),
        )
    }

    suspend fun logout() = mutex.withLock {
        _uiState.value = _uiState.value.copy(busy = true, error = null)
        activeProxy = null
        val handle = bridge
        bridge = null
        try {
            handle?.logout()
            handle?.close()
        } catch (_: Throwable) {
            // best-effort logout
        }
        try {
            stateDir.deleteRecursively()
            deleteWrappingKey()
        } catch (_: Throwable) {
            // best-effort state wipe
        }
        setAutoStart(false)
        _uiState.value = TailnetUiState(state = "stopped", autoStart = false)
    }

    private fun refreshLocked(handle: ReflectiveBridge) {
        val statusObj = JSONObject(handle.statusJson())
        parseErrorObj(statusObj)?.let { throw IllegalStateException(it) }

        val state = statusObj.optString("state", "unknown").trim().lowercase()
        val backendState = statusObj.optString("backendState", "").trim().ifBlank { null }
        val version = statusObj.optString("version", "").trim().ifBlank { null }
        val loggedIn = statusObj.optBoolean("loggedIn", false)
        val authUrl = statusObj.optString("authUrl", "").trim().ifBlank { null }
        val ips = readStringArray(statusObj.optJSONArray("tailscaleIps"))

        var proxy: TsnetProxy? = null
        val peers = mutableListOf<TailnetPeerItem>()
        if (state == "running") {
            val proxyObj = JSONObject(handle.loopbackProxyJson())
            if (parseErrorObj(proxyObj) == null) {
                val addrStr = proxyObj.optString("addr", "").trim()
                var host = proxyObj.optString("host", "").trim()
                var port = proxyObj.optInt("port", 0)
                if ((host.isEmpty() || port !in 1..65535) && addrStr.isNotEmpty()) {
                    val lastColon = addrStr.lastIndexOf(':')
                    if (lastColon > 0 && lastColon < addrStr.length - 1) {
                        host = addrStr.substring(0, lastColon).trim().removePrefix("[").removeSuffix("]")
                        port = addrStr.substring(lastColon + 1).trim().toIntOrNull() ?: 0
                    }
                }
                val user = proxyObj.optString("username", "").ifBlank { "tsnet" }
                val pass = proxyObj.optString("proxyCred", "").ifBlank { proxyObj.optString("password", "") }
                if ((host == "127.0.0.1" || host == "::1") && port in 1..65535 && user.isNotEmpty() && pass.isNotEmpty()) {
                    proxy = TsnetProxy(host, port, user, pass)
                }
            }
            val peersRaw = handle.listPeersJson().trim()
            val arr = when {
                peersRaw.startsWith("[") -> JSONArray(peersRaw)
                peersRaw.startsWith("{") -> JSONObject(peersRaw).optJSONArray("peers")
                else -> null
            }
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val peerIps = readStringArray(item.optJSONArray("tailscaleIps"))
                    val hostname = item.optString("hostname", "").trim().ifBlank {
                        item.optString("dnsName", "").trim().substringBefore('.').ifBlank { "peer-${i + 1}" }
                    }
                    peers += TailnetPeerItem(
                        stableId = item.optString("stableId", hostname),
                        hostname = hostname,
                        dnsName = item.optString("dnsName", "").trim().ifBlank { null },
                        os = item.optString("os", "").trim().ifBlank { null },
                        ips = peerIps,
                        online = item.optBoolean("online", false),
                    )
                }
            }
            peers.sortWith(compareByDescending<TailnetPeerItem> { it.online }.thenBy { it.hostname.lowercase() })
        }
        activeProxy = proxy
        _uiState.value = TailnetUiState(
            state = state,
            backendState = backendState,
            version = version,
            loggedIn = loggedIn,
            ips = ips,
            authUrl = authUrl,
            peers = peers,
            proxyReady = proxy != null,
            busy = false,
            autoStart = prefs.getBoolean(KEY_AUTO_START, false),
            error = null,
        )
    }

    @Suppress("DEPRECATION")
    private fun buildStartConfigJson(): String {
        val root = JSONObject()
        // Optional loopback HTTP proxy detection (e.g., local proxy on Android)
        runCatching {
            val host = AndroidProxy.getDefaultHost()?.trim()?.lowercase()
            val port = AndroidProxy.getDefaultPort()
            if (host in setOf("127.0.0.1", "::1", "localhost") && port in 1..65535) {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 250)
                    if (s.isConnected) {
                        val authority = if (host == "::1") "[::1]" else host
                        root.put("proxyUrl", "http://$authority:$port")
                    }
                }
            }
        }
        val ifaces = JSONArray()
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { !it.name.isNullOrBlank() && it.index > 0 }
                .sortedBy { it.index }
                .forEach { ni ->
                    runCatching {
                        val addrs = JSONArray()
                        ni.interfaceAddresses.forEach { ia ->
                            val raw = ia.address?.hostAddress?.substringBefore('%') ?: return@forEach
                            val prefix = ia.networkPrefixLength.toInt()
                            if (prefix >= 0) addrs.put("$raw/$prefix")
                        }
                        ifaces.put(
                            JSONObject().apply {
                                put("name", ni.name.trim())
                                put("index", ni.index)
                                put("mtu", ni.mtu.coerceAtLeast(0))
                                put("up", ni.isUp)
                                put("loopback", ni.isLoopback)
                                put("pointToPoint", ni.isPointToPoint)
                                put("supportsMulticast", ni.supportsMulticast())
                                put("addresses", addrs)
                            },
                        )
                    }
                }
        }
        root.put("networkInterfaces", ifaces)
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val lp = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
            lp?.interfaceName?.trim()?.takeIf { it.isNotBlank() }?.let { root.put("defaultInterface", it) }
        }
        return root.toString()
    }

    private fun createBridge(): ReflectiveBridge {
        stateDir.mkdirs()
        val key = getOrCreateStateKey()
        val cls = try {
            Class.forName(BRIDGE_CLASS)
        } catch (t: Throwable) {
            throw IllegalStateException("dsh-tsnet.aar runtime not bundled", t)
        }
        val ctor = cls.getConstructor(String::class.java, ByteArray::class.java)
        val instance = try {
            ctor.newInstance(stateDir.absolutePath, key)
        } finally {
            key.fill(0)
        }
        return ReflectiveBridge(instance, cls)
    }

    private fun getOrCreateStateKey(): ByteArray {
        val keyFile = File(stateDir, "state-key.bin")
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val secretKey = (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey) ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            gen.generateKey()
        }
        if (keyFile.isFile) {
            val raw = keyFile.readBytes()
            if (raw.size > 16) {
                val iv = raw.copyOfRange(0, 12)
                val ct = raw.copyOfRange(12, raw.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(ct)
                if (plain.size == 32) return plain
            }
        }
        val plain = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        stateDir.mkdirs()
        keyFile.writeBytes(iv + ct)
        return plain
    }

    private fun deleteWrappingKey() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEYSTORE_ALIAS)) ks.deleteEntry(KEYSTORE_ALIAS)
    }

    private class ReflectiveBridge(private val delegate: Any, cls: Class<*>) {
        private val startM = cls.getMethod("start", String::class.java)
        private val statusM = cls.getMethod("statusJSON")
        private val peersM = cls.getMethod("listPeersJSON")
        private val proxyM = cls.getMethod("loopbackProxyJSON")
        private val logoutM = cls.getMethod("logout")
        private val closeM = cls.getMethod("close")

        fun start(cfg: String): String = invoke(startM, cfg)
        fun statusJson(): String = invoke(statusM)
        fun listPeersJson(): String = invoke(peersM)
        fun loopbackProxyJson(): String = invoke(proxyM)
        fun logout(): String = invoke(logoutM)
        fun close(): String = invoke(closeM)

        private fun invoke(m: Method, vararg args: Any): String = try {
            m.invoke(delegate, *args) as? String ?: "{}"
        } catch (e: InvocationTargetException) {
            throw IllegalStateException("tsnet call failed: ${m.name}", e.targetException)
        }
    }

    private fun parseError(raw: String): String? = try {
        parseErrorObj(JSONObject(raw))
    } catch (_: Throwable) {
        null
    }

    private fun parseErrorObj(obj: JSONObject): String? {
        val code = obj.optString("code", "").trim()
        if (code.isEmpty()) return null
        return obj.optString("message", code).trim().ifBlank { code }
    }

    private fun readStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    companion object {
        private const val BRIDGE_CLASS = "dshbridge.Bridge"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "dsh_mobile_tsnet_state_key_v1"
        private const val PREFS_NAME = "dsh_mobile_embedded_tailnet"
        private const val KEY_AUTO_START = "auto_start"
    }
}
