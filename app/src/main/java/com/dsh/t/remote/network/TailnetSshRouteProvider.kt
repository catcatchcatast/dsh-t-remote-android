/*
 * DSH T-remote: Tailnet SSH route boundary.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.network

import java.io.Closeable
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The only route seam the SSH layer needs for a Tailnet host.
 *
 * Implementations must resolve [peerStableId] against a current tsnet peer
 * snapshot. Callers must close the returned route when the SSH connection is
 * closed; that clears its proxy credential and any factories it created.
 */
fun interface TailnetSshRouteProvider {
    suspend fun resolve(peerStableId: String, targetPort: Int): TailnetSshRouteResult

    companion object {
        const val DEFAULT_SSH_PORT = 22
    }
}

/** Convenience overload for the standard SSH port. */
suspend fun TailnetSshRouteProvider.resolve(peerStableId: String): TailnetSshRouteResult = resolve(peerStableId, TailnetSshRouteProvider.DEFAULT_SSH_PORT)

/** A route lookup result with intentionally non-sensitive failure details. */
sealed interface TailnetSshRouteResult {
    data class Success(val route: TailnetSshRoute) : TailnetSshRouteResult

    data class Failure(
        val code: Code,
        val message: String,
    ) : TailnetSshRouteResult {
        enum class Code {
            NOT_STARTED,
            NOT_LOGGED_IN,
            PEER_NOT_FOUND,
            PEER_OFFLINE,
            NO_TAILNET_ADDRESS,
            PROXY_UNAVAILABLE,
            INVALID_REQUEST,
            CLOSED,
        }
    }
}

/**
 * A single host-scoped Tailnet route.
 *
 * The password is never included in [toString], equality, or a public getter.
 * [openProxyData] copies the credentials into the one-shot SOCKS adapter; the
 * route owns those adapters and closes them when this object is closed.
 */
class TailnetSshRoute internal constructor(
    val peerStableId: String,
    val targetAddress: String,
    val targetPort: Int,
    private val socksHost: String,
    private val socksPort: Int,
    username: CharArray,
    password: CharArray,
    private val addressVerifier: TailnetAddressVerifier,
) : Closeable {
    private val usernameChars = username.copyOf()
    private val passwordChars = password.copyOf()
    private val factories = Collections.newSetFromMap(ConcurrentHashMap<TsnetSocksTransportFactory, Boolean>())

    @Volatile
    private var closed = false

    init {
        require(peerStableId.isNotBlank()) { "peerStableId must not be blank" }
        require(targetAddress.isNotBlank()) { "targetAddress must not be blank" }
        require(targetPort in 1..MAX_PORT) { "targetPort must be between 1 and 65535" }
        require(socksPort in 1..MAX_PORT) { "SOCKS port must be between 1 and 65535" }
        require(usernameChars.isNotEmpty()) { "SOCKS username must not be empty" }
        require(passwordChars.isNotEmpty()) { "SOCKS password must not be empty" }
    }

    /**
     * Creates the old cbssh/sshlib [ProxyData] seam for this route.
     *
     * The returned factory is owned by this route and is closed by [close].
     */
    @Synchronized
    fun openProxyData(): TsnetSocksTransportFactory {
        check(!closed) { "Tailnet SSH route is closed" }
        val factory = TsnetSocksTransportFactory(
            loopbackHost = socksHost,
            loopbackPort = socksPort,
            username = usernameChars,
            password = passwordChars,
            addressVerifier = addressVerifier,
        )
        factories += factory
        return factory
    }

    /** Closes SOCKS adapters and zeroes all route-held credential copies. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        factories.toList().forEach { it.close() }
        factories.clear()
        usernameChars.fill('\u0000')
        passwordChars.fill('\u0000')
    }

    override fun toString(): String = "TailnetSshRoute(peerStableId=$peerStableId, targetAddress=$targetAddress, targetPort=$targetPort)"

    companion object {
        private const val MAX_PORT = 65535
    }
}
