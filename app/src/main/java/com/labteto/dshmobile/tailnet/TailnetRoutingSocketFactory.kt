package com.labteto.dshmobile.tailnet

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import javax.net.SocketFactory

/**
 * Drop-in [SocketFactory] for OkHttpClient:
 * - Non-Tailnet addresses (LAN, 127.0.0.1, relays, public web) connect directly with zero overhead.
 * - Tailnet addresses (`100.64.0.0/10` IPv4 or `fd7a:115c:a1e0::/48` IPv6) transparently tunnel
 *   through the in-process `dsh-tsnet` authenticated loopback SOCKS5 proxy.
 */
class TailnetRoutingSocketFactory(
    private val tailnetManager: TailnetManager,
) : SocketFactory() {

    override fun createSocket(): Socket = TailnetAwareSocket(tailnetManager)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }

    companion object {
        /** Fast syntactic check for Tailnet IP literals (100.64.0.0/10 or fd7a:115c:a1e0::/48) without DNS lookup. */
        fun isTailnetHostLiteral(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (h.startsWith("fd7a:115c:a1e0:")) return true
            val parts = h.split('.')
            if (parts.size == 4) {
                val a = parts[0].toIntOrNull() ?: return false
                val b = parts[1].toIntOrNull() ?: return false
                val c = parts[2].toIntOrNull() ?: return false
                val d = parts[3].toIntOrNull() ?: return false
                return a == 100 && b in 64..127 && c in 0..255 && d in 0..255
            }
            return false
        }

        /** Returns true iff [address] belongs to Tailscale's CGNAT IPv4 (100.64.0.0/10) or ULA IPv6 range. */
        fun isTailnetAddress(address: InetAddress?): Boolean {
            if (address == null) return false
            val bytes = address.address
            return when (address) {
                is Inet4Address -> bytes.size == 4 &&
                    (bytes[0].toInt() and 0xFF) == 100 &&
                    ((bytes[1].toInt() and 0xC0) == 64)
                is Inet6Address -> bytes.size == 16 &&
                    (bytes[0].toInt() and 0xFF) == 0xFD &&
                    (bytes[1].toInt() and 0xFF) == 0x7A &&
                    (bytes[2].toInt() and 0xFF) == 0x11 &&
                    (bytes[3].toInt() and 0xFF) == 0x5C &&
                    (bytes[4].toInt() and 0xFF) == 0xA1 &&
                    (bytes[5].toInt() and 0xFF) == 0xE0
                else -> false
            }
        }
    }
}

private class TailnetAwareSocket(
    private val tailnetManager: TailnetManager,
) : Socket() {

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as? InetSocketAddress
        val targetAddr = target?.address
        if (target == null || !TailnetRoutingSocketFactory.isTailnetAddress(targetAddr)) {
            super.connect(endpoint, timeout)
            return
        }
        val proxy = tailnetManager.currentProxy()
            ?: throw IOException("Embedded Tailscale is not running. Start it in Settings → Tailscale.")

        val prevSoTimeout = soTimeout
        try {
            super.connect(InetSocketAddress(proxy.host, proxy.port), timeout)
            if (timeout > 0) soTimeout = timeout
            socks5Handshake(targetAddr!!, target.port, proxy)
        } catch (e: IOException) {
            runCatching { close() }
            throw e
        } finally {
            runCatching { if (!isClosed) soTimeout = prevSoTimeout }
        }
    }

    private fun socks5Handshake(targetAddr: InetAddress, targetPort: Int, proxy: TsnetProxy) {
        val out = DataOutputStream(getOutputStream())
        val inp = DataInputStream(getInputStream())

        // 1. Greeting: VER=5, NMETHODS=1, METHOD=0x02 (Username/Password RFC 1929)
        out.write(byteArrayOf(0x05, 0x01, 0x02))
        out.flush()
        val ver = inp.readUnsignedByte()
        val method = inp.readUnsignedByte()
        if (ver != 0x05 || method != 0x02) {
            throw IOException("tsnet SOCKS5 auth negotiation failed (ver=$ver, method=$method)")
        }

        // 2. Username/Password auth (RFC 1929)
        val userBytes = proxy.username.toByteArray(StandardCharsets.UTF_8)
        val passBytes = proxy.password.toByteArray(StandardCharsets.UTF_8)
        if (userBytes.size > 255 || passBytes.size > 255) {
            throw IOException("tsnet SOCKS5 credential exceeds RFC 1929 limit")
        }
        out.writeByte(0x01)
        out.writeByte(userBytes.size)
        out.write(userBytes)
        out.writeByte(passBytes.size)
        out.write(passBytes)
        out.flush()
        val authVer = inp.readUnsignedByte()
        val authStatus = inp.readUnsignedByte()
        if (authVer != 0x01 || authStatus != 0x00) {
            throw IOException("tsnet SOCKS5 authentication rejected (status=$authStatus)")
        }

        // 3. CONNECT request to verified Tailnet IP literal
        val addrBytes = targetAddr.address
        val atyp = when (targetAddr) {
            is Inet4Address -> 0x01
            is Inet6Address -> 0x04
            else -> throw IOException("Unsupported Tailnet address family")
        }
        out.writeByte(0x05)
        out.writeByte(0x01) // CONNECT
        out.writeByte(0x00) // RSV
        out.writeByte(atyp)
        out.write(addrBytes)
        out.writeShort(targetPort)
        out.flush()

        val repVer = inp.readUnsignedByte()
        val repCode = inp.readUnsignedByte()
        inp.readUnsignedByte() // RSV
        val repAtyp = inp.readUnsignedByte()
        val skipLen = when (repAtyp) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> inp.readUnsignedByte()
            else -> throw IOException("Invalid SOCKS5 reply ATYP=$repAtyp")
        }
        val discard = ByteArray(skipLen + 2)
        inp.readFully(discard)
        if (repVer != 0x05 || repCode != 0x00) {
            throw IOException("tsnet SOCKS5 CONNECT failed (reply=$repCode) for ${targetAddr.hostAddress}:$targetPort")
        }
    }
}
