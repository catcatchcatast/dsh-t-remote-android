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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TsnetSocksTransportFactoryTest {

    @Test
    fun openConnection_authenticatesAndConnectsIpv4ThroughSocks5() {
        val server = ScriptedSocksServer { input, output ->
            assertEquals(5, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertEquals(2, input.readUnsignedByte())
            output.write(byteArrayOf(5, 2))
            output.flush()

            assertEquals(1, input.readUnsignedByte())
            val usernameLength = input.readUnsignedByte()
            val username = ByteArray(usernameLength).also(input::readFully)
            val passwordLength = input.readUnsignedByte()
            val password = ByteArray(passwordLength).also(input::readFully)
            assertArrayEquals("alice".toByteArray(), username)
            assertArrayEquals("secret".toByteArray(), password)
            output.write(byteArrayOf(1, 0))
            output.flush()

            assertEquals(5, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertArrayEquals(byteArrayOf(100, 64, 0, 1), ByteArray(4).also(input::readFully))
            assertEquals(22, input.readUnsignedShort())
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
        }
        val factory = factory(server.port, "100.64.0.1")

        val socket = factory.openConnection("100.64.0.1", 22, 1_000)

        assertTrue(socket.isConnected)
        assertTrue(server.awaitCompletion())
        factory.close()
        assertTrue(socket.isClosed)
        server.assertNoFailure()
    }

    @Test
    fun openConnection_preservesSshBannerCoalescedWithSocksReply() {
        val sshBanner = "SSH-2.0-test-server\r\n".toByteArray()
        val server = ScriptedSocksServer { input, output ->
            input.skipBytes(3)
            output.write(byteArrayOf(5, 2))
            output.flush()
            input.skipAuth("alice", "secret")
            output.write(byteArrayOf(1, 0))
            output.flush()

            assertEquals(5, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            input.skipBytes(4)
            assertEquals(22, input.readUnsignedShort())

            // A real SSH server may send its banner in the same TCP packet as the
            // SOCKS CONNECT response. The transport must not read ahead and lose it.
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0) + sshBanner)
            output.flush()
        }
        val factory = factory(server.port, "100.64.0.1")

        val socket = factory.openConnection("100.64.0.1", 22, 1_000)
        socket.soTimeout = 1_000
        val received = socket.getInputStream().readNBytes(sshBanner.size)

        assertArrayEquals(sshBanner, received)
        assertTrue(server.awaitCompletion())
        factory.close()
        server.assertNoFailure()
    }

    @Test
    fun openConnection_sendsIpv6ConnectRequest() {
        val target = "fd7a:115c:a1e0::1"
        val server = ScriptedSocksServer { input, output ->
            input.skipBytes(3)
            output.write(byteArrayOf(5, 2))
            output.flush()
            input.skipAuth("alice", "secret")
            output.write(byteArrayOf(1, 0))
            output.flush()

            assertEquals(5, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(4, input.readUnsignedByte())
            val address = ByteArray(16).also(input::readFully)
            assertEquals(TailnetIpLiteral.parse(target), InetAddress.getByAddress(address))
            assertEquals(443, input.readUnsignedShort())
            output.write(byteArrayOf(5, 0, 0, 4) + ByteArray(16) + byteArrayOf(1, 187.toByte()))
            output.flush()
        }
        val factory = factory(server.port, target)

        val socket = factory.openConnection(target, 443, 1_000)

        assertTrue(socket.isConnected)
        assertTrue(server.awaitCompletion())
        factory.close()
        server.assertNoFailure()
    }

    @Test
    fun openConnection_rejectsAuthenticationFailureWithoutCredentialsInException() {
        val username = "private-user"
        val password = "private-password"
        val server = ScriptedSocksServer { input, output ->
            input.skipBytes(3)
            output.write(byteArrayOf(5, 2))
            output.flush()
            input.skipAuth(username, password)
            output.write(byteArrayOf(1, 1))
            output.flush()
        }
        val factory = factory(server.port, "100.64.0.1", username, password)

        val failure = assertThrows(Socks5TransportException::class.java) {
            factory.openConnection("100.64.0.1", 22, 1_000)
        }

        assertFalse(failure.message.orEmpty().contains(username))
        assertFalse(failure.message.orEmpty().contains(password))
        assertTrue(server.awaitCompletion())
        factory.close()
        server.assertNoFailure()
    }

    @Test
    fun openConnection_rejectsDomainInvalidPortAndUnverifiedAddressBeforeSocketCreation() {
        var socketCreated = false
        val factory = TsnetSocksTransportFactory(
            loopbackHost = "127.0.0.1",
            loopbackPort = 1,
            username = "alice",
            password = "secret",
            addressVerifier = AllowlistedTailnetAddressVerifier.fromLiterals(listOf("100.64.0.1")),
            socketFactory = {
                socketCreated = true
                Socket()
            },
        )

        assertThrows(Socks5TransportException::class.java) {
            factory.openConnection("tailnet-host.example", 22, 100)
        }
        assertThrows(Socks5TransportException::class.java) {
            factory.openConnection("100.64.0.1", 0, 100)
        }
        assertThrows(Socks5TransportException::class.java) {
            factory.openConnection("100.64.0.2", 22, 100)
        }
        assertFalse(socketCreated)
        factory.close()
    }

    @Test
    fun close_unblocksAnInFlightHandshakeAndClosesReturnedSockets() {
        val accepted = CountDownLatch(1)
        val server = ScriptedSocksServer({ input, _ ->
            input.skipBytes(3)
            accepted.countDown()
            // The client-side close must interrupt this blocked handshake.
            try {
                input.readByte()
            } catch (_: java.io.IOException) {
                // Expected when TsnetSocksTransportFactory closes the socket.
            }
        })
        val factory = factory(server.port, "100.64.0.1")
        val outcome = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                factory.openConnection("100.64.0.1", 22, 0)
            } catch (error: Throwable) {
                outcome.set(error)
            }
        }
        thread.start()
        assertTrue(accepted.await(2, TimeUnit.SECONDS))

        factory.close()
        thread.join(2_000)

        assertFalse(thread.isAlive)
        assertNotNull(outcome.get())
        server.close()
        server.assertNoFailure()
    }

    @Test
    fun allowlist_matchesBytesAndRejectsNonIpLiterals() {
        val verifier = AllowlistedTailnetAddressVerifier.fromLiterals(
            listOf("100.64.0.1", "fd7a:115c:a1e0::1"),
        )

        assertTrue(verifier.isVerified(TailnetIpLiteral.parse("100.64.0.1")))
        assertTrue(verifier.isVerified(TailnetIpLiteral.parse("fd7a:115c:a1e0::1")))
        assertFalse(verifier.isVerified(TailnetIpLiteral.parse("100.64.0.2")))
        assertThrows(IllegalArgumentException::class.java) { TailnetIpLiteral.parse("example.com") }
        assertThrows(IllegalArgumentException::class.java) { TailnetIpLiteral.parse("fd7a:115c:a1e0::1%wlan0") }
    }

    private fun factory(
        port: Int,
        target: String,
        username: String = "alice",
        password: String = "secret",
    ): TsnetSocksTransportFactory = TsnetSocksTransportFactory(
        loopbackHost = "127.0.0.1",
        loopbackPort = port,
        username = username,
        password = password,
        addressVerifier = AllowlistedTailnetAddressVerifier.fromLiterals(listOf(target)),
    )
}

private class ScriptedSocksServer(
    private val script: (DataInputStream, DataOutputStream) -> Unit,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val failure = AtomicReference<Throwable?>()
    private val completed = CountDownLatch(1)
    private val thread = Thread {
        try {
            serverSocket.accept().use { socket ->
                script(DataInputStream(socket.getInputStream()), DataOutputStream(socket.getOutputStream()))
            }
        } catch (error: Throwable) {
            if (error !is java.net.SocketException || !serverSocket.isClosed) {
                failure.set(error)
            }
        } finally {
            completed.countDown()
        }
    }

    val port: Int
        get() = serverSocket.localPort

    init {
        thread.start()
    }

    fun awaitCompletion(): Boolean = completed.await(2, TimeUnit.SECONDS)

    fun assertNoFailure() {
        failure.get()?.let { throw AssertionError("SOCKS server failed", it) }
    }

    override fun close() {
        serverSocket.close()
        thread.join(2_000)
    }
}

private fun DataInputStream.skipAuth(expectedUsername: String, expectedPassword: String) {
    assertEquals(1, readUnsignedByte())
    val username = ByteArray(readUnsignedByte()).also(::readFully)
    val password = ByteArray(readUnsignedByte()).also(::readFully)
    assertArrayEquals(expectedUsername.toByteArray(), username)
    assertArrayEquals(expectedPassword.toByteArray(), password)
}
