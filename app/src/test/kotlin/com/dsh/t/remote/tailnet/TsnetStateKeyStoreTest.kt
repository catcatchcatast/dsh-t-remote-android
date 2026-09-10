/*
 * DSH T-remote: tsnet state-key storage tests.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.tailnet

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class TsnetStateKeyStoreTest {
    private val temporaryDirectories = mutableListOf<File>()

    @After
    fun cleanup() {
        temporaryDirectories.forEach { it.deleteRecursively() }
    }

    @Test
    fun stateKeyIsRoundTrippedOnlyThroughEncryptedEnvelope() {
        val directory = Files.createTempDirectory("dsh-tsnet-key").toFile().also(temporaryDirectories::add)
        val file = File(directory, "state-key.bin")
        val wrappingKey = JvmAesGcmWrappingKey(ByteArray(32) { it.toByte() })
        val first = FileBackedTsnetStateKeyProtector(file, wrappingKey, SecureRandom())

        val key = first.getOrCreate()
        assertTrue(key.size == TSNET_STATE_KEY_BYTES)
        val encoded = file.readBytes()
        assertFalse("raw state key must not be written to disk", encoded.contentEquals(key))

        val reopened = FileBackedTsnetStateKeyProtector(
            file,
            JvmAesGcmWrappingKey(ByteArray(32) { it.toByte() }),
        )
        assertArrayEquals(key, reopened.getOrCreate())

        first.delete()
        assertFalse(file.exists())
    }

    @Test
    fun wrongWrappingKeyIsRejected() {
        val directory = Files.createTempDirectory("dsh-tsnet-key").toFile().also(temporaryDirectories::add)
        val file = File(directory, "state-key.bin")
        FileBackedTsnetStateKeyProtector(
            file,
            JvmAesGcmWrappingKey(ByteArray(32) { it.toByte() }),
        ).getOrCreate()

        assertThrows(TsnetStateKeyException::class.java) {
            FileBackedTsnetStateKeyProtector(
                file,
                JvmAesGcmWrappingKey(ByteArray(32) { (it + 1).toByte() }),
            ).getOrCreate()
        }
    }

    @Test
    fun malformedEnvelopeIsRejectedBeforeUnwrap() {
        val directory = Files.createTempDirectory("dsh-tsnet-key").toFile().also(temporaryDirectories::add)
        val file = File(directory, "state-key.bin")
        file.writeBytes(ByteArray(128) { 0x41 })

        assertThrows(TsnetStateKeyException::class.java) {
            FileBackedTsnetStateKeyProtector(
                file,
                JvmAesGcmWrappingKey(ByteArray(32)),
            ).getOrCreate()
        }
    }

    private class JvmAesGcmWrappingKey(key: ByteArray) : TsnetWrappingKey {
        private val secretKey = SecretKeySpec(key.copyOf(), "AES")
        private val random = SecureRandom()

        override fun wrap(plaintext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            return cipher.iv + cipher.doFinal(plaintext)
        }

        override fun unwrap(ciphertext: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(0, 12)
            val encrypted = ciphertext.copyOfRange(12, ciphertext.size)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            }.doFinal(encrypted)
        }

        override fun delete() = Unit
    }
}
