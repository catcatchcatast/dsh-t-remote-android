/*
 * DSH T-remote: sanitized tsnet JSON views.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.tailnet

import android.net.Uri
import com.dsh.t.remote.network.TailnetIpLiteral
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** Coarse tsnet backend state returned by the Go bridge. */
enum class TsnetBackendState {
    STOPPED,
    STARTING,
    RUNNING,
    NEEDS_LOGIN,
    NEEDS_MACHINE_AUTH,
    NO_STATE,
    UNKNOWN,
}

data class TsnetStatus(
    val state: TsnetBackendState,
    val backendState: String?,
    val version: String?,
    val loggedIn: Boolean,
    val tailscaleIps: List<String>,
    /** Sensitive interactive URL; callers must not log, persist, or analyze it. */
    val authUrl: String?,
    val healthCount: Int,
    val peerCount: Int,
)

data class TsnetPeer(
    val stableId: String,
    val hostname: String?,
    val dnsName: String?,
    val os: String?,
    val tailscaleIps: List<String>,
    val online: Boolean,
    val active: Boolean,
    val lastHandshake: String?,
)

class TsnetProxyEndpoint(
    val host: String,
    val port: Int,
    internal val username: CharArray,
    internal val password: CharArray,
) {
    init {
        require(username.isNotEmpty()) { "proxy username must not be empty" }
        require(password.isNotEmpty()) { "proxy password must not be empty" }
    }

    fun clear() {
        username.fill('\u0000')
        password.fill('\u0000')
    }

    override fun toString(): String = "TsnetProxyEndpoint(host=$host, port=$port)"
}

internal data class TsnetBridgeError(
    val code: String,
    val message: String,
)

internal object TsnetJsonParser {
    private const val MAX_STATUS_VERSION_LENGTH = 128
    private const val MAX_AUTH_URL_LENGTH = 4096
    private const val MAX_PEER_FIELD_LENGTH = 512
    private const val MAX_PROXY_CREDENTIAL_LENGTH = 4096
    private const val MAX_PEER_COUNT = 4096
    private const val MAX_IP_COUNT = 64

    fun parseError(raw: String): TsnetBridgeError? {
        val json = objectOrProtocolError(raw)
        val code = json.optString("code", "").trim()
        if (code.isEmpty()) return null
        val message = json.optString("message", "embedded Tailscale operation failed").trim()
        return TsnetBridgeError(
            code = code.take(MAX_PEER_FIELD_LENGTH),
            message = message.take(MAX_PEER_FIELD_LENGTH).ifBlank { "embedded Tailscale operation failed" },
        )
    }

    fun parseStatus(raw: String): TsnetStatus {
        val json = objectOrProtocolError(raw)
        parseErrorObject(json)?.let { throw TsnetJsonException(it.code) }

        val state = json.optString("state", "unknown").trim()
        val backendState = json.optString("backendState", "").trim().ifBlank { null }
        val tailscaleIps = parseIpList(json.optJSONArray("tailscaleIps"))
        val authUrl = json.optString("authUrl", "").trim().ifBlank { null }?.also(::validateAuthUrl)
        return TsnetStatus(
            state = parseBackendState(state),
            backendState = backendState?.take(MAX_STATUS_VERSION_LENGTH),
            version = json.optString("version", "").trim().ifBlank { null }?.take(MAX_STATUS_VERSION_LENGTH),
            loggedIn = json.optBoolean("loggedIn", false),
            tailscaleIps = tailscaleIps,
            authUrl = authUrl,
            healthCount = nonNegativeInt(json, "healthCount"),
            peerCount = nonNegativeInt(json, "peerCount"),
        )
    }

    fun parsePeers(raw: String): List<TsnetPeer> {
        val json = jsonArrayOrProtocolError(raw)
        if (json.length() > MAX_PEER_COUNT) throw TsnetJsonException("peer_count")
        val seenIds = HashSet<String>(json.length())
        return buildList(json.length()) {
            repeat(json.length()) { index ->
                val item = json.optJSONObject(index) ?: throw TsnetJsonException("peer_entry")
                val stableId = item.optString("stableId", "").trim()
                if (stableId.isBlank() || stableId.length > MAX_PEER_FIELD_LENGTH) {
                    throw TsnetJsonException("peer_id")
                }
                if (!seenIds.add(stableId)) throw TsnetJsonException("duplicate_peer_id")
                add(
                    TsnetPeer(
                        stableId = stableId,
                        hostname = boundedOptional(item, "hostname"),
                        dnsName = boundedOptional(item, "dnsName"),
                        os = boundedOptional(item, "os"),
                        tailscaleIps = parseIpList(item.optJSONArray("tailscaleIps")),
                        online = item.optBoolean("online", false),
                        active = item.optBoolean("active", false),
                        lastHandshake = boundedOptional(item, "lastHandshake"),
                    ),
                )
            }
        }
    }

    fun parseProxy(raw: String): TsnetProxyEndpoint {
        val json = objectOrProtocolError(raw)
        parseErrorObject(json)?.let { throw TsnetJsonException(it.code) }
        val endpoint = parseLoopbackEndpoint(json.optString("addr", ""))
        val username = json.optString("username", "")
        val password = json.optString("proxyCred", "")
        if (username.isBlank() || username.length > MAX_PROXY_CREDENTIAL_LENGTH) {
            throw TsnetJsonException("proxy_username")
        }
        if (password.isBlank() || password.length > MAX_PROXY_CREDENTIAL_LENGTH) {
            throw TsnetJsonException("proxy_credential")
        }
        return TsnetProxyEndpoint(endpoint.first, endpoint.second, username.toCharArray(), password.toCharArray())
    }

    private fun parseErrorObject(json: JSONObject): TsnetBridgeError? {
        val code = json.optString("code", "").trim()
        if (code.isEmpty()) return null
        val message = json.optString("message", "embedded Tailscale operation failed").trim()
        return TsnetBridgeError(
            code = code.take(MAX_PEER_FIELD_LENGTH),
            message = message.take(MAX_PEER_FIELD_LENGTH).ifBlank { "embedded Tailscale operation failed" },
        )
    }

    private fun parseBackendState(value: String): TsnetBackendState = when (value) {
        "stopped" -> TsnetBackendState.STOPPED
        "starting" -> TsnetBackendState.STARTING
        "running" -> TsnetBackendState.RUNNING
        "needs_login" -> TsnetBackendState.NEEDS_LOGIN
        "needs_machine_auth" -> TsnetBackendState.NEEDS_MACHINE_AUTH
        "no_state" -> TsnetBackendState.NO_STATE
        else -> TsnetBackendState.UNKNOWN
    }

    private fun parseIpList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        if (array.length() > MAX_IP_COUNT) throw TsnetJsonException("ip_count")
        return buildList(array.length()) {
            repeat(array.length()) { index ->
                val value = array.optString(index, "").trim()
                val parsed = try {
                    TailnetIpLiteral.parse(value)
                } catch (_: IllegalArgumentException) {
                    throw TsnetJsonException("ip_literal")
                }
                if (parsed !is Inet4Address && parsed !is Inet6Address) {
                    throw TsnetJsonException("ip_family")
                }
                add(parsed.hostAddress ?: value)
            }
        }
    }

    private fun parseLoopbackEndpoint(raw: String): Pair<String, Int> {
        val value = raw.trim()
        if (value.isEmpty() || value.length > 128) throw TsnetJsonException("proxy_address")
        val host: String
        val portText: String
        if (value.startsWith('[')) {
            val end = value.indexOf(']')
            if (end <= 1 || end + 2 > value.length || value[end + 1] != ':') {
                throw TsnetJsonException("proxy_address")
            }
            host = value.substring(1, end)
            portText = value.substring(end + 2)
        } else {
            val separator = value.lastIndexOf(':')
            if (separator <= 0 || separator == value.lastIndex) throw TsnetJsonException("proxy_address")
            host = value.substring(0, separator)
            portText = value.substring(separator + 1)
            if (host.contains(':')) throw TsnetJsonException("proxy_address")
        }
        val address = try {
            TailnetIpLiteral.parse(host)
        } catch (_: IllegalArgumentException) {
            throw TsnetJsonException("proxy_address")
        }
        if (!address.isLoopbackAddress) throw TsnetJsonException("proxy_not_loopback")
        val port = portText.toIntOrNull() ?: throw TsnetJsonException("proxy_port")
        if (port !in 1..65535) throw TsnetJsonException("proxy_port")
        return (address.hostAddress ?: host) to port
    }

    private fun boundedOptional(json: JSONObject, key: String): String? = json.optString(key, "").trim().ifBlank { null }?.also {
        if (it.length > MAX_PEER_FIELD_LENGTH) throw TsnetJsonException("peer_field")
    }

    private fun nonNegativeInt(json: JSONObject, key: String): Int {
        val value = json.optInt(key, 0)
        if (value < 0) throw TsnetJsonException("negative_count")
        return value
    }

    private fun validateAuthUrl(value: String) {
        if (value.length > MAX_AUTH_URL_LENGTH) throw TsnetJsonException("auth_url")
        val uri = Uri.parse(value)
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) {
            throw TsnetJsonException("auth_url")
        }
    }

    private fun objectOrProtocolError(raw: String): JSONObject = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        throw TsnetJsonException("object")
    }

    private fun jsonArrayOrProtocolError(raw: String): JSONArray = try {
        JSONArray(raw)
    } catch (_: JSONException) {
        throw TsnetJsonException("array")
    }
}

class TsnetJsonException(val reason: String) : IllegalArgumentException("invalid tsnet response: $reason")
