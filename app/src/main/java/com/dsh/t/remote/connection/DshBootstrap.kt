/*
 * DSH T-remote: trusted SSH bootstrap material.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.connection


import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * The only process material accepted from the server-owned bootstrap helper.
 *
 * The root URL contains a process-scoped launch credential. The client exchanges it once per
 * runtime session. It is intentionally not included in [toString] so accidental diagnostic
 * logging cannot disclose it.
 */
data class DshBootstrapMaterial(
    val version: Int,
    val port: Int,
    val pid: Long,
    val instanceId: String,
    val authenticatedRootUrl: String,
) {
    override fun toString(): String =
        "DshBootstrapMaterial(version=$version, port=$port, pid=$pid, instanceId=<redacted>, authenticatedRootUrl=<redacted>)"
}

/** Strict parser for the bounded stdout emitted by read-bootstrap.cjs. */
object DshBootstrapMaterialParser {
    const val MAX_STDOUT_BYTES = 4 * 1024

    private val EXPECTED_FIELDS = setOf("version", "port", "pid", "instanceId", "authenticatedRootUrl")
    private val TOKEN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"

    /**
     * Parses one helper response and binds it to the requested remote DSH port.
     *
     * This method consumes no files, logs no payload, and rejects JSON values that are not the
     * exact numeric/string shape of the fixed rc.1 contract.
     */
    fun parse(stdout: String, expectedPort: Int): DshBootstrapMaterial {
        require(expectedPort in 1..65535) { "dshPort must be between 1 and 65535" }
        if (stdout.toByteArray(StandardCharsets.UTF_8).size > MAX_STDOUT_BYTES) invalid()

        val root = try {
            val tokener = JSONTokener(stdout)
            val value = tokener.nextValue()
            if (value !is JSONObject || tokener.nextClean() != '\u0000') invalid()
            value
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (_: Throwable) {
            invalid()
        }

        val fields = root.keys().asSequence().toSet()
        if (fields != EXPECTED_FIELDS) invalid()

        val version = integer(root, "version")
        val port = integer(root, "port")
        val pid = integer(root, "pid")
        if (version != 1L || port != expectedPort.toLong() || pid <= 0L) invalid()

        val instanceId = string(root, "instanceId")
        if (instanceId.length > MAX_INSTANCE_ID_CHARS || instanceId.any(Char::isISOControl)) invalid()

        val authenticatedRootUrl = string(root, "authenticatedRootUrl")
        if (authenticatedRootUrl.toByteArray(StandardCharsets.UTF_8).size > MAX_URL_BYTES) invalid()
        validateAuthenticatedRootUrl(authenticatedRootUrl)

        return DshBootstrapMaterial(
            version = version.toInt(),
            port = port.toInt(),
            pid = pid,
            instanceId = instanceId,
            authenticatedRootUrl = authenticatedRootUrl,
        )
    }

    private fun integer(root: JSONObject, name: String): Long {
        val value = root.opt(name)
        return when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> invalid()
        }
    }

    private fun string(root: JSONObject, name: String): String {
        val value = root.opt(name)
        return (value as? String)?.takeIf { it.isNotBlank() } ?: invalid()
    }

    private fun validateAuthenticatedRootUrl(value: String) {
        val uri = try {
            URI(value)
        } catch (_: Throwable) {
            invalid()
        }
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
        if (
            (scheme != "http" && scheme != "https") ||
            uri.host == null ||
            uri.userInfo != null ||
            uri.rawFragment != null ||
            (uri.rawPath != null && uri.rawPath != "" && uri.rawPath != "/")
        ) {
            invalid()
        }
        val query = uri.rawQuery ?: invalid()
        val separator = query.indexOf('=')
        if (separator <= 0 || query.indexOf('&') >= 0 || query.substring(0, separator) != "token") invalid()
        val token = query.substring(separator + 1)
        if (token.isEmpty() || token.any { it !in TOKEN_CHARS }) invalid()
    }

    private fun invalid(): Nothing = throw IllegalArgumentException("invalid DSH bootstrap material")

    private const val MAX_INSTANCE_ID_CHARS = 256
    private const val MAX_URL_BYTES = 2 * 1024
}

/** Reads one server-owned bootstrap response over the already authenticated SSH connection. */
fun interface DshBootstrapReader {
    suspend fun read(remotePort: Int): DshBootstrapMaterial?
}
