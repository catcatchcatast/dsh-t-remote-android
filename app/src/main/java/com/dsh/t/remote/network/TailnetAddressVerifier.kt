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

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Verifies that a literal address belongs to the currently authenticated Tailnet.
 *
 * This is deliberately an application seam rather than a network lookup. The
 * verifier must be backed by the peer set returned by tsnet; callers must not
 * resolve arbitrary host names before invoking it.
 */
fun interface TailnetAddressVerifier {
    fun isVerified(address: InetAddress): Boolean
}

/**
 * Immutable byte-level allowlist for verified Tailnet IPv4 and IPv6 addresses.
 */
class AllowlistedTailnetAddressVerifier private constructor(
    private val addresses: Set<AddressKey>,
) : TailnetAddressVerifier {
    override fun isVerified(address: InetAddress): Boolean = (address is Inet4Address || address is Inet6Address) && AddressKey(address) in addresses

    companion object {
        /**
         * Builds an allowlist from address literals. Host names and addresses
         * with an IPv6 zone identifier are rejected instead of being resolved.
         */
        fun fromLiterals(literals: Iterable<String>): AllowlistedTailnetAddressVerifier = AllowlistedTailnetAddressVerifier(
            literals.map { TailnetIpLiteral.parse(it) }.map(::AddressKey).toSet(),
        )
    }
}

/** A normalized, value-based representation that does not retain an address object. */
internal class AddressKey(address: InetAddress) {
    private val bytes: List<Byte> = address.address.toList()

    override fun equals(other: Any?): Boolean = other is AddressKey && bytes == other.bytes

    override fun hashCode(): Int = bytes.hashCode()
}

/**
 * Strict parsing for the two address families accepted by the SOCKS5 adapter.
 * This parser never performs DNS resolution.
 */
internal object TailnetIpLiteral {
    fun parse(value: String): InetAddress {
        require(value.isNotEmpty() && value == value.trim()) { "Tailnet address must be a literal IP address" }

        val unbracketed = if (value.startsWith('[') && value.endsWith(']')) {
            value.substring(1, value.length - 1)
        } else {
            value
        }

        require(unbracketed.isNotEmpty() && !unbracketed.contains('%')) {
            "Tailnet address must be a literal IP address"
        }

        return when {
            IPV4_PATTERN.matches(unbracketed) -> parseIpv4(unbracketed)
            unbracketed.contains(':') && IPV6_PATTERN.matches(unbracketed) -> parseIpv6(unbracketed)
            else -> throw IllegalArgumentException("Tailnet address must be a literal IP address")
        }
    }

    private fun parseIpv4(value: String): Inet4Address {
        val bytes = value.split('.').map { octet ->
            require(octet.isNotEmpty() && octet.length <= 3) { "Invalid IPv4 address" }
            val number = octet.toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv4 address")
            require(number in 0..255) { "Invalid IPv4 address" }
            number.toByte()
        }
        return InetAddress.getByAddress(bytes.toByteArray()) as Inet4Address
    }

    private fun parseIpv6(value: String): Inet6Address = try {
        InetAddress.getByName(value) as? Inet6Address
            ?: throw IllegalArgumentException("Invalid IPv6 address")
    } catch (_: Exception) {
        throw IllegalArgumentException("Invalid IPv6 address")
    }

    private val IPV4_PATTERN = Regex("\\d{1,3}(?:\\.\\d{1,3}){3}")
    private val IPV6_PATTERN = Regex("[0-9a-fA-F:.]+")
}
