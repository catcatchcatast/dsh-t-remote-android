/*
 * DSH T-remote
 * Copyright 2026 DSH Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.network

import com.trilead.ssh2.ProxyData
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * A SOCKS5 [ProxyData] implementation for the old sshlib 2.2.x seam.
 *
 * ConnectBot 1.10.7 consumes [ProxyData.openConnection] and then owns the
 * returned socket as its SSH byte stream. The SOCKS server is expected to be
 * tsnet's loopback SOCKS endpoint; the destination is restricted to a verified
 * Tailnet IP literal before any bytes are sent to the proxy.
 */
class TsnetSocksTransportFactory(
    loopbackHost: String,
    private val loopbackPort: Int,
    username: CharArray,
    password: CharArray,
    private val addressVerifier: TailnetAddressVerifier,
    private val socketFactory: () -> Socket = ::Socket,
) : ProxyData,
    Closeable {
    private val loopbackAddress: InetAddress = parseLoopback(loopbackHost)
    private val usernameChars = username.copyOf()
    private val passwordChars = password.copyOf()
    private val activeSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val handedOffSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    @Volatile
    private var closed = false

    init {
        require(loopbackPort in 1..MAX_PORT) { "SOCKS loopback port must be between 1 and 65535" }
        require(usernameChars.isNotEmpty() && passwordChars.isNotEmpty()) {
            "SOCKS5 username and password must not be empty"
        }
        require(usernameChars.toUtf8Length() in 1..MAX_CREDENTIAL_BYTES) {
            "SOCKS5 username is too long"
        }
        require(passwordChars.toUtf8Length() in 1..MAX_CREDENTIAL_BYTES) {
            "SOCKS5 password is too long"
        }
    }

    /** Convenience overload for callers that have not yet moved credentials to CharArray. */
    constructor(
        loopbackHost: String,
        loopbackPort: Int,
        username: String,
        password: String,
        addressVerifier: TailnetAddressVerifier,
        socketFactory: () -> Socket = ::Socket,
    ) : this(
        loopbackHost,
        loopbackPort,
        username.toCharArray(),
        password.toCharArray(),
        addressVerifier,
        socketFactory,
    )

    /**
     * Opens an SSH socket through the authenticated SOCKS5 endpoint.
     *
     * The method is synchronous because that is the public sshlib 2.2.46
     * [ProxyData] contract. Calling [close] from another thread closes a
     * connecting or handshaking socket and reliably unblocks this method.
     */
    @Throws(IOException::class)
    override fun openConnection(hostname: String, port: Int, connectTimeout: Int): Socket {
        ensureOpen()

        val targetAddress = try {
            TailnetIpLiteral.parse(hostname)
        } catch (_: IllegalArgumentException) {
            throw Socks5TransportException("SOCKS5 destination must be a verified Tailnet IP literal")
        }

        if (targetAddress !is Inet4Address && targetAddress !is Inet6Address) {
            throw Socks5TransportException("SOCKS5 destination must be an IPv4 or IPv6 address")
        }
        if (port !in 1..MAX_PORT) {
            throw Socks5TransportException("SOCKS5 destination port is invalid")
        }
        if (!addressVerifier.isVerified(targetAddress)) {
            throw Socks5TransportException("SOCKS5 destination is not a verified Tailnet address")
        }

        val socket = socketFactory()
        activeSockets += socket
        var handedOff = false
        try {
            ensureOpen()
            socket.connect(InetSocketAddress(loopbackAddress, loopbackPort), connectTimeout.coerceAtLeast(0))
            if (connectTimeout > 0) {
                socket.soTimeout = connectTimeout
            }
            performHandshake(socket, targetAddress, port)
            socket.soTimeout = 0
            synchronized(this) {
                ensureOpen()
                activeSockets -= socket
                handedOffSockets += socket
                handedOff = true
            }
            return socket
        } catch (e: Socks5TransportException) {
            closeQuietly(socket)
            throw e
        } catch (_: IOException) {
            closeQuietly(socket)
            // Do not retain arbitrary socket exception text: a custom socket
            // implementation must never be able to echo credentials.
            throw Socks5TransportException("SOCKS5 connection failed")
        } catch (e: RuntimeException) {
            closeQuietly(socket)
            throw e
        } finally {
            if (!handedOff) {
                activeSockets -= socket
            }
        }
    }

    /** Alias for code that wants to make the old sshlib seam explicit. */
    fun create(): ProxyData = this

    /**
     * Cancels all current handshakes and closes returned sockets. The old
     * sshlib seam has no per-request cancellation token, so cancellation is a
     * terminal operation for this credential-bound factory.
     */
    fun cancel() = close()

    /**
     * Closes all in-flight and successfully returned sockets. A factory is
     * one-shot after close; this avoids reusing a revoked tsnet credential.
     */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        (activeSockets + handedOffSockets).toList().forEach(::closeQuietly)
        activeSockets.clear()
        handedOffSockets.clear()
        usernameChars.fill('\u0000')
        passwordChars.fill('\u0000')
    }

    private fun performHandshake(socket: Socket, target: InetAddress, targetPort: Int) {
        // Do not add a BufferedInputStream here. The SOCKS server may send the
        // SSH banner in the same packet as its CONNECT response; a buffered
        // wrapper can read ahead and strand those bytes when this raw Socket
        // is handed to sshlib, causing a key-exchange timeout.
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())

        output.write(byteArrayOf(SOCKS_VERSION, METHOD_COUNT, METHOD_USERNAME_PASSWORD))
        output.flush()

        if (input.readUnsignedByte().toByte() != SOCKS_VERSION) {
            throw Socks5TransportException("SOCKS5 proxy returned an invalid version")
        }
        when (input.readUnsignedByte().toByte()) {
            METHOD_USERNAME_PASSWORD -> authenticate(input, output)
            METHOD_NO_ACCEPTABLE -> throw Socks5TransportException("SOCKS5 proxy rejected authentication")
            else -> throw Socks5TransportException("SOCKS5 proxy does not support username/password authentication")
        }

        val targetBytes = target.address
        output.writeByte(SOCKS_VERSION.toInt())
        output.writeByte(COMMAND_CONNECT)
        output.writeByte(0)
        when (target) {
            is Inet4Address -> {
                output.writeByte(ADDRESS_IPV4)
                output.write(targetBytes)
            }

            is Inet6Address -> {
                output.writeByte(ADDRESS_IPV6)
                output.write(targetBytes)
            }

            else -> throw Socks5TransportException("SOCKS5 destination must be an IPv4 or IPv6 address")
        }
        output.writeShort(targetPort)
        output.flush()

        val responseVersion = input.readUnsignedByte().toByte()
        val reply = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val boundType = input.readUnsignedByte()
        consumeBoundAddress(input, boundType)
        input.readUnsignedShort() // BND.PORT

        if (responseVersion != SOCKS_VERSION) {
            throw Socks5TransportException("SOCKS5 proxy returned an invalid response")
        }
        if (reply != REPLY_SUCCEEDED) {
            throw Socks5TransportException("SOCKS5 CONNECT failed (reply=$reply)")
        }
    }

    private fun authenticate(input: DataInputStream, output: DataOutputStream) {
        val usernameBytes = usernameChars.toUtf8()
        val passwordBytes = passwordChars.toUtf8()
        try {
            output.writeByte(USERPASS_VERSION.toInt())
            output.writeByte(usernameBytes.size)
            output.write(usernameBytes)
            output.writeByte(passwordBytes.size)
            output.write(passwordBytes)
            output.flush()

            val version = input.readUnsignedByte().toByte()
            val status = input.readUnsignedByte()
            if (version != USERPASS_VERSION || status != AUTH_SUCCEEDED) {
                throw Socks5TransportException("SOCKS5 username/password authentication failed")
            }
        } finally {
            usernameBytes.fill(0)
            passwordBytes.fill(0)
        }
    }

    private fun consumeBoundAddress(input: DataInputStream, type: Int) {
        when (type) {
            ADDRESS_IPV4 -> input.skipBytesFully(4)

            ADDRESS_IPV6 -> input.skipBytesFully(16)

            ADDRESS_DOMAIN -> {
                val length = input.readUnsignedByte()
                input.skipBytesFully(length)
            }

            else -> throw Socks5TransportException("SOCKS5 proxy returned an invalid address type")
        }
    }

    private fun parseLoopback(value: String): InetAddress {
        val address = try {
            TailnetIpLiteral.parse(value)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("SOCKS endpoint must be a loopback IP literal")
        }
        require(address.isLoopbackAddress) { "SOCKS endpoint must be a loopback IP literal" }
        return address
    }

    private fun ensureOpen() {
        if (closed) {
            throw Socks5TransportException("SOCKS transport factory is closed")
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
            // The connection is already being torn down.
        }
    }

    companion object {
        private const val MAX_PORT = 65535
        private const val MAX_CREDENTIAL_BYTES = 255
        private const val SOCKS_VERSION: Byte = 0x05
        private const val METHOD_COUNT: Byte = 0x01
        private const val METHOD_NO_ACCEPTABLE: Byte = 0xFF.toByte()
        private const val METHOD_USERNAME_PASSWORD: Byte = 0x02
        private const val USERPASS_VERSION: Byte = 0x01
        private const val AUTH_SUCCEEDED = 0x00
        private const val COMMAND_CONNECT = 0x01
        private const val ADDRESS_IPV4 = 0x01
        private const val ADDRESS_DOMAIN = 0x03
        private const val ADDRESS_IPV6 = 0x04
        private const val REPLY_SUCCEEDED = 0x00
    }
}

/** Alias documenting the old sshlib name used by ConnectBot's SSH transport. */
typealias TsnetSocksProxyData = TsnetSocksTransportFactory

class Socks5TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

private fun CharArray.toUtf8(): ByteArray = concatToString().toByteArray(StandardCharsets.UTF_8)

private fun CharArray.toUtf8Length(): Int = toUtf8().also { it.fill(0) }.size

private fun DataInputStream.skipBytesFully(count: Int) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skipBytes(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            readUnsignedByte()
            remaining--
        }
    }
}
