/*
 * DSH T-remote: narrow bridge boundary for the embedded tsnet runtime.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.tailnet

import java.lang.reflect.InvocationTargetException

/**
 * Testable representation of the generated gomobile Bridge API.
 *
 * The production implementation is reflective on purpose: the OSS Android
 * source can still compile without a generated AAR in a clean checkout, while
 * the runtime fails closed if the bundled `dshbridge.Bridge` class is absent.
 * The reflection surface is fixed to the six methods below; no arbitrary Go
 * method or command is exposed.
 */
interface TsnetBridgeHandle {
    fun start(configJson: String): String

    fun statusJson(): String

    fun listPeersJson(): String

    fun loopbackProxyJson(): String

    fun logout(): String

    fun close(): String
}

fun interface TsnetBridgeFactory {
    fun create(stateDir: String, stateKey: ByteArray): TsnetBridgeHandle
}

/** The generated AAR adapter used by [TsnetRuntime] in production. */
object DefaultTsnetBridgeFactory : TsnetBridgeFactory {
    private const val BRIDGE_CLASS = "dshbridge.Bridge"

    override fun create(stateDir: String, stateKey: ByteArray): TsnetBridgeHandle {
        require(stateKey.size == STATE_KEY_BYTES) { "tsnet state key must be exactly 32 bytes" }
        val constructor = try {
            Class.forName(BRIDGE_CLASS).getConstructor(String::class.java, ByteArray::class.java)
        } catch (_: ReflectiveOperationException) {
            throw TsnetBridgeUnavailableException()
        } catch (_: LinkageError) {
            throw TsnetBridgeUnavailableException()
        }
        val delegate = try {
            constructor.newInstance(stateDir, stateKey)
        } catch (_: InvocationTargetException) {
            throw TsnetBridgeCreationException()
        } catch (_: ReflectiveOperationException) {
            throw TsnetBridgeCreationException()
        }
        return ReflectiveTsnetBridgeHandle(delegate, constructor.declaringClass)
    }

    private const val STATE_KEY_BYTES = 32
}

private class ReflectiveTsnetBridgeHandle(
    private val delegate: Any,
    bridgeClass: Class<*>,
) : TsnetBridgeHandle {
    private val startMethod = bridgeClass.getMethod("start", String::class.java)
    private val statusMethod = bridgeClass.getMethod("statusJSON")
    private val peersMethod = bridgeClass.getMethod("listPeersJSON")
    private val proxyMethod = bridgeClass.getMethod("loopbackProxyJSON")
    private val logoutMethod = bridgeClass.getMethod("logout")
    private val closeMethod = bridgeClass.getMethod("close")

    override fun start(configJson: String): String = call(startMethod, configJson)

    override fun statusJson(): String = call(statusMethod)

    override fun listPeersJson(): String = call(peersMethod)

    override fun loopbackProxyJson(): String = call(proxyMethod)

    override fun logout(): String = call(logoutMethod)

    override fun close(): String = call(closeMethod)

    private fun call(method: java.lang.reflect.Method, vararg args: Any): String {
        try {
            return method.invoke(delegate, *args) as? String ?: throw TsnetBridgeProtocolException()
        } catch (error: InvocationTargetException) {
            // Never surface the generated binding's exception text: it may
            // include an endpoint, state path, or a runtime credential.
            throw TsnetBridgeCallException(error)
        } catch (error: ReflectiveOperationException) {
            throw TsnetBridgeCallException(error)
        } catch (error: ClassCastException) {
            throw TsnetBridgeProtocolException(error)
        }
    }
}

open class TsnetBridgeException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class TsnetBridgeUnavailableException : TsnetBridgeException("embedded Tailscale runtime is unavailable")

class TsnetBridgeCreationException : TsnetBridgeException("embedded Tailscale runtime could not be created")

class TsnetBridgeCallException(cause: Throwable? = null) : TsnetBridgeException("embedded Tailscale runtime call failed", cause)

class TsnetBridgeProtocolException(cause: Throwable? = null) : TsnetBridgeException("embedded Tailscale runtime returned an invalid response", cause)

internal const val TSNET_STATE_KEY_BYTES = 32
