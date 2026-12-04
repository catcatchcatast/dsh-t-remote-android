package com.labteto.dshmobile.core.wire

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Explicit target host override carried through Kotlin coroutine context for session-less RPCs. */
class PeerTargetHost(val hostId: String) : AbstractCoroutineContextElement(PeerTargetHost) {
    companion object Key : CoroutineContext.Key<PeerTargetHost>
}

/** Parsed QR/link payload for one-tap mobile peer pairing (`dsh-peer://pair?...` or `dsh-peer://direct?...`). */
sealed class PeerPairingPayload {
    abstract val id: String
    abstract val label: String
    abstract val baseUrl: String

    data class CodePairing(
        override val id: String,
        override val label: String,
        override val baseUrl: String,
        val code: String,
    ) : PeerPairingPayload()

    data class DirectToken(
        override val id: String,
        override val label: String,
        override val baseUrl: String,
        val token: String,
    ) : PeerPairingPayload()
}

object PeerPairingCodec {
    fun parse(raw: String): PeerPairingPayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("dsh-peer://", ignoreCase = true)) {
            val qIdx = text.indexOf('?')
            if (qIdx < 0) return null
            val action = text.substring("dsh-peer://".length, qIdx).trim('/').lowercase()
            val params = parseQuery(text.substring(qIdx + 1))
            val url = params["url"]?.trim()?.trimEnd('/') ?: return null
            if (!url.startsWith("https://") && !url.startsWith("http://")) return null
            val id = sanitizeHostId(params["id"], url)
            val label = params["label"]?.trim().takeUnless { it.isNullOrBlank() } ?: humanize(id)
            return when (action) {
                "pair" -> {
                    val code = params["code"]?.trim().orEmpty()
                    if (code.length < 8) null else PeerPairingPayload.CodePairing(id, label, url, code)
                }
                "direct" -> {
                    val token = params["token"]?.trim().orEmpty()
                    if (token.length < 8) null else PeerPairingPayload.DirectToken(id, label, url, token)
                }
                else -> null
            }
        }
        if (text.startsWith("{")) {
            val obj = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val url = (obj["url"] ?: obj["baseUrl"])?.let { (it as? JsonPrimitive)?.contentOrNull }?.trim()?.trimEnd('/')
                ?: return null
            if (!url.startsWith("https://") && !url.startsWith("http://")) return null
            val id = sanitizeHostId((obj["id"] as? JsonPrimitive)?.contentOrNull, url)
            val label = (obj["label"] as? JsonPrimitive)?.contentOrNull?.trim().takeUnless { it.isNullOrBlank() } ?: humanize(id)
            val code = (obj["code"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val token = ((obj["token"] ?: obj["secret"]) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            return when {
                code.length >= 8 -> PeerPairingPayload.CodePairing(id, label, url, code)
                token.length >= 8 -> PeerPairingPayload.DirectToken(id, label, url, token)
                else -> null
            }
        }
        return null
    }

    private fun parseQuery(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) percentDecode(part.substring(0, eq)) else percentDecode(part)
            val value = if (eq >= 0) percentDecode(part.substring(eq + 1)) else ""
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun percentDecode(input: String): String {
        val bytes = ArrayList<Byte>(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                ch == '+' -> {
                    bytes.add(' '.code.toByte())
                    i++
                }
                ch == '%' && i + 2 < input.length -> {
                    val hex = input.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        bytes.add(hex.toByte())
                        i += 3
                    } else {
                        bytes.add(ch.code.toByte())
                        i++
                    }
                }
                else -> {
                    for (b in ch.toString().encodeToByteArray()) bytes.add(b)
                    i++
                }
            }
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun sanitizeHostId(rawId: String?, baseUrl: String): String {
        val candidate = rawId?.trim().orEmpty()
        if (candidate.isNotEmpty() && PeerMeshIds.isValidHostId(candidate)) return candidate
        val hostPart = baseUrl.substringAfter("://").substringBefore('/').substringBefore(':').substringBefore('.')
        val slug = hostPart.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_')
        return if (slug.isNotEmpty() && PeerMeshIds.isValidHostId(slug)) slug else "peer-host"
    }

    private fun humanize(hostId: String): String =
        hostId.split('-', '_').filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
            .ifBlank { hostId }
}

/** Live connection state of a single peer host in the direct multi-host mesh. */
enum class PeerConnectionState {
    CONNECTED,
    CONNECTING,
    OFFLINE,
}

/** Display badge shown on sidebar project headers and session rows. */
data class HostBadgeInfo(
    val hostId: String,
    val label: String,
    val state: PeerConnectionState,
)

/**
 * Shared readable composite ID codec (`<rawId>__<hostId>`), identical to Desktop's
 * `browser-host-hub-rc1` (`SESSION_ID_RE` safe) with backward-compatible decoding for `@` and `rh1.`.
 */
object PeerMeshIds {
    private val HOST_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$")

    private val SCALAR_ID_KEYS = setOf(
        "sessionId",
        "agentId",
        "parentSessionId",
        "childSessionId",
        "workspaceId",
        "beforeWorkspaceId",
        "beforeSessionId",
        "workspaceFileScopeId",
    )

    private val EVENT_CORRELATION_KEYS = setOf(
        "requestId",
        "eventId",
    )

    private val SESSION_FIRST_ARG_EVENTS = setOf(
        "api-session/removed",
        "api-session/status",
        "api-session/activity",
        "api-session/error",
    )

    private val ARRAY_ID_KEYS = setOf(
        "sessionIds",
        "workspaceIds",
        "archivedSessionIds",
        "pinnedSessionIds",
        "involvedSessionIds",
        "pins",
    )

    fun isValidHostId(hostId: String): Boolean =
        HOST_ID_RE.matches(hostId) && !hostId.contains("__")

    fun encode(hostId: String, rawId: String): String {
        if (rawId.isEmpty() || !isValidHostId(hostId)) return rawId
        val existing = decode(rawId)
        if (existing != null && existing.first == hostId) return rawId
        if (rawId.contains("__") || rawId.startsWith("rh1.")) return rawId
        return "${rawId}__${hostId}"
    }

    /** Returns `(hostId, rawId)` when [value] carries a composite host identity, else null. */
    fun decode(value: String): Pair<String, String>? {
        if (value.isEmpty()) return null
        if (value.startsWith("rh1.")) {
            val secondDot = value.indexOf('.', 4)
            if (secondDot <= 4 || secondDot >= value.length - 1 || value.indexOf('.', secondDot + 1) != -1) return null
            val hostId = decodeBase64UrlUtf8(value.substring(4, secondDot)) ?: return null
            val rawId = decodeBase64UrlUtf8(value.substring(secondDot + 1)) ?: return null
            if (hostId.isEmpty() || rawId.isEmpty() || !isValidHostId(hostId)) return null
            return hostId to rawId
        }
        val dunder = value.indexOf("__")
        if (dunder > 0 && dunder < value.length - 2 && value.indexOf("__", dunder + 2) == -1) {
            val rawId = value.substring(0, dunder)
            val hostId = value.substring(dunder + 2)
            if (isValidHostId(hostId) && !rawId.startsWith("rh1.")) return hostId to rawId
        }
        val at = value.indexOf('@')
        if (at > 0 && at < value.length - 1 && value.indexOf('@', at + 1) == -1) {
            val rawId = value.substring(0, at)
            val hostId = value.substring(at + 1)
            if (isValidHostId(hostId) && !rawId.startsWith("rh1.")) return hostId to rawId
        }
        return null
    }

    fun hostIdOf(value: String?): String? = value?.let(::decode)?.first

    /** Walks a JSON tree and returns the first composite `hostId` found in any known ID field. */
    fun extractHostId(element: JsonElement?, includeRequestId: Boolean = false): String? {
        when (element) {
            is JsonObject -> {
                for ((key, v) in element) {
                    if (key in SCALAR_ID_KEYS || (includeRequestId && key in EVENT_CORRELATION_KEYS)) {
                        val s = (v as? JsonPrimitive)?.contentOrNull
                        if (s != null) {
                            decode(s)?.let { return it.first }
                        }
                    } else if (key in ARRAY_ID_KEYS && v is JsonArray) {
                        for (item in v) {
                            val s = (item as? JsonPrimitive)?.contentOrNull
                            if (s != null) {
                                decode(s)?.let { return it.first }
                            }
                        }
                    }
                }
                for ((_, v) in element) {
                    if (v is JsonObject || v is JsonArray) {
                        extractHostId(v, includeRequestId)?.let { return it }
                    }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    if (item is JsonObject || item is JsonArray) {
                        extractHostId(item, includeRequestId)?.let { return it }
                    }
                }
            }
            else -> Unit
        }
        return null
    }

    /** Strips `__<hostId>` from all known ID fields when dispatching a request 1-hop to [hostId]. */
    fun stripHostIds(element: JsonElement, hostId: String, includeRequestId: Boolean = false): JsonElement =
        rewrite(element, includeRequestId) { s ->
            val decoded = decode(s)
            if (decoded != null && decoded.first == hostId) decoded.second else s
        }

    /** Attaches `__<hostId>` to all known ID fields on responses / stream frames coming from [hostId]. */
    fun attachHostIds(element: JsonElement, hostId: String, includeRequestId: Boolean = false): JsonElement =
        rewrite(element, includeRequestId) { s -> encode(hostId, s) }

    /**
     * Tags a `$events` stream frame from [hostId], including both named ID fields
     * (`sessionId`, `agentId`, `eventId`, `requestId`) and positional `args[0]` session IDs
     * carried by `emit` notifications such as `api-session/status`, `api-session/activity`,
     * `api-session/removed`, and `api-session/error`.
     */
    fun tagRemoteEventFrame(frame: JsonObject, hostId: String): JsonObject {
        val tagged = attachHostIds(frame, hostId, includeRequestId = true) as JsonObject
        if (tagged["type"]?.let { (it as? JsonPrimitive)?.contentOrNull } != "emit") return tagged
        val eventName = tagged["event"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: return tagged
        if (eventName !in SESSION_FIRST_ARG_EVENTS) return tagged
        val args = tagged["args"] as? JsonArray ?: return tagged
        val first = args.firstOrNull() as? JsonPrimitive ?: return tagged
        if (!first.isString || first.content.isEmpty()) return tagged
        val rewrittenArgs = JsonArray(
            buildList(args.size) {
                add(JsonPrimitive(encode(hostId, first.content)))
                for (i in 1 until args.size) add(args[i])
            },
        )
        return JsonObject(tagged + ("args" to rewrittenArgs))
    }

    private fun rewrite(element: JsonElement, includeRequestId: Boolean, transform: (String) -> String): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(
                element.mapValues { (key, value) ->
                    when {
                        (key in SCALAR_ID_KEYS || (includeRequestId && key in EVENT_CORRELATION_KEYS)) &&
                            value is JsonPrimitive && value.isString ->
                            JsonPrimitive(transform(value.content))
                        key in ARRAY_ID_KEYS && value is JsonArray ->
                            JsonArray(
                                value.map { item ->
                                    if (item is JsonPrimitive && item.isString) JsonPrimitive(transform(item.content))
                                    else rewrite(item, includeRequestId, transform)
                                },
                            )
                        value is JsonObject || value is JsonArray ->
                            rewrite(value, includeRequestId, transform)
                        else -> value
                    }
                },
            )
            is JsonArray -> JsonArray(element.map { rewrite(it, includeRequestId, transform) })
            else -> element
        }

    private fun decodeBase64UrlUtf8(input: String): String? {
        if (input.isEmpty()) return null
        val table = IntArray(128) { -1 }
        for (i in 0..25) {
            table['A'.code + i] = i
            table['a'.code + i] = 26 + i
        }
        for (i in 0..9) table['0'.code + i] = 52 + i
        table['-'.code] = 62
        table['_'.code] = 63
        val out = ByteArray((input.length * 3) / 4 + 2)
        var outLen = 0
        var buf = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) return null
            val v = table[code]
            if (v < 0) return null
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outLen++] = ((buf ushr bits) and 0xFF).toByte()
            }
        }
        return runCatching { out.copyOf(outLen).decodeToString() }.getOrNull()
    }
}
