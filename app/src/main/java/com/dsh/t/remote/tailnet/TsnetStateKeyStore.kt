/*
 * DSH T-remote: Android Keystore wrapping for the tsnet state key.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.tailnet

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the 32-byte tsnet key without ever writing it in plaintext. */
interface TsnetStateKeyProtector {
    /** Returns a fresh byte array containing the unwrapped 32-byte key. */
    fun getOrCreate(): ByteArray

    /** Deletes the wrapped key file and its Keystore wrapping key. */
    fun delete()
}

/** A Keystore-backed implementation whose state file lives below noBackupFilesDir. */
class AndroidTsnetStateKeyProtector(
    context: Context,
    stateDirectoryName: String = DEFAULT_STATE_DIRECTORY,
    keyAlias: String = DEFAULT_KEY_ALIAS,
) : TsnetStateKeyProtector {
    private val stateDirectory = File(context.noBackupFilesDir, stateDirectoryName)
    private val wrappedKeyFile = File(stateDirectory, WRAPPED_KEY_FILE_NAME)
    private val delegate = FileBackedTsnetStateKeyProtector(
        wrappedKeyFile = wrappedKeyFile,
        wrappingKey = AndroidKeystoreWrappingKey(keyAlias),
    )

    override fun getOrCreate(): ByteArray = delegate.getOrCreate()

    override fun delete() = delegate.delete()

    companion object {
        const val DEFAULT_STATE_DIRECTORY = "dsh-tsnet"
        private const val DEFAULT_KEY_ALIAS = "dsh_t_remote_tsnet_state_key"
        private const val WRAPPED_KEY_FILE_NAME = "state-key.bin"
    }
}

/**
 * Small seam for JVM/Robolectric tests. The implementation must protect the
 * supplied bytes and must not expose its wrapping key to callers.
 */
interface TsnetWrappingKey {
    fun wrap(plaintext: ByteArray): ByteArray

    fun unwrap(ciphertext: ByteArray): ByteArray

    fun delete()
}

/**
 * File format is magic || GCM-IV || GCM-ciphertext. The file contains no
 * state key bytes outside the authenticated ciphertext.
 */
class FileBackedTsnetStateKeyProtector(
    private val wrappedKeyFile: File,
    private val wrappingKey: TsnetWrappingKey,
    private val random: SecureRandom = SecureRandom(),
) : TsnetStateKeyProtector {
    private val lock = Any()

    override fun getOrCreate(): ByteArray = synchronized(lock) {
        if (wrappedKeyFile.isFile) {
            val encoded = try {
                FileInputStream(wrappedKeyFile).use { input -> input.readBytes() }
            } catch (_: IOException) {
                throw TsnetStateKeyException("could not read wrapped tsnet state key")
            }
            if (encoded.size !in MIN_ENVELOPE_BYTES..MAX_ENVELOPE_BYTES) {
                throw TsnetStateKeyException("wrapped tsnet state key is invalid")
            }
            if (!encoded.copyOfRange(0, KEY_MAGIC.size).contentEquals(KEY_MAGIC)) {
                throw TsnetStateKeyException("wrapped tsnet state key is invalid")
            }
            val cipherText = encoded.copyOfRange(KEY_MAGIC.size, encoded.size)
            val plain = try {
                wrappingKey.unwrap(cipherText)
            } catch (_: Exception) {
                throw TsnetStateKeyException("could not unwrap tsnet state key")
            }
            if (plain.size != TSNET_STATE_KEY_BYTES) {
                plain.fill(0)
                throw TsnetStateKeyException("unwrapped tsnet state key is invalid")
            }
            return@synchronized plain
        }

        val plain = ByteArray(TSNET_STATE_KEY_BYTES)
        random.nextBytes(plain)
        try {
            val wrapped = wrappingKey.wrap(plain)
            if (wrapped.size !in MIN_WRAPPED_BYTES..MAX_WRAPPED_BYTES) {
                throw TsnetStateKeyException("wrapped tsnet state key is invalid")
            }
            writeAtomically(wrapped)
            plain.copyOf()
        } catch (error: TsnetStateKeyException) {
            throw error
        } catch (_: IOException) {
            throw TsnetStateKeyException("could not persist tsnet state key")
        } catch (_: Exception) {
            throw TsnetStateKeyException("could not persist tsnet state key")
        } finally {
            plain.fill(0)
        }
    }

    override fun delete() = synchronized(lock) {
        if (wrappedKeyFile.exists() && !wrappedKeyFile.delete()) {
            throw TsnetStateKeyException("could not delete wrapped tsnet state key")
        }
        wrappedKeyFile.parentFile?.let { parent ->
            if (parent.isDirectory && parent.listFiles().isNullOrEmpty()) parent.delete()
        }
        try {
            wrappingKey.delete()
        } catch (_: RuntimeException) {
            throw TsnetStateKeyException("could not delete tsnet Keystore key")
        }
    }

    private fun writeAtomically(wrapped: ByteArray) {
        val parent = wrappedKeyFile.parentFile ?: throw TsnetStateKeyException("wrapped key path has no parent")
        if (!parent.exists() && !parent.mkdirs()) {
            throw TsnetStateKeyException("could not create tsnet key directory")
        }
        val temporary = File(parent, "${wrappedKeyFile.name}.tmp-${random.nextLong().toString(16)}")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(KEY_MAGIC)
                output.write(wrapped)
                output.fd.sync()
            }
            if (!temporary.renameTo(wrappedKeyFile)) {
                throw TsnetStateKeyException("could not commit wrapped tsnet state key")
            }
        } finally {
            if (temporary.exists()) temporary.delete()
            wrapped.fill(0)
        }
    }

    companion object {
        private val KEY_MAGIC = "DSH-TSNET-KEY\u0001".toByteArray(Charsets.UTF_8)
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val MIN_WRAPPED_BYTES = GCM_IV_BYTES + TSNET_STATE_KEY_BYTES + GCM_TAG_BYTES
        private const val MAX_WRAPPED_BYTES = 1024
        private val MIN_ENVELOPE_BYTES = KEY_MAGIC.size + MIN_WRAPPED_BYTES
        private val MAX_ENVELOPE_BYTES = KEY_MAGIC.size + MAX_WRAPPED_BYTES
    }
}

/** Android Keystore AES-256-GCM implementation of [TsnetWrappingKey]. */
class AndroidKeystoreWrappingKey(
    private val alias: String,
) : TsnetWrappingKey {
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    override fun wrap(plaintext: ByteArray): ByteArray {
        require(plaintext.size == TSNET_STATE_KEY_BYTES) { "tsnet state key must be exactly 32 bytes" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plaintext)
        return cipher.iv + encrypted
    }

    override fun unwrap(ciphertext: ByteArray): ByteArray {
        if (ciphertext.size < GCM_IV_BYTES + GCM_TAG_BYTES) {
            throw TsnetStateKeyException("wrapped tsnet state key is invalid")
        }
        val iv = ciphertext.copyOfRange(0, GCM_IV_BYTES)
        val encrypted = ciphertext.copyOfRange(GCM_IV_BYTES, ciphertext.size)
        return try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            }.doFinal(encrypted)
        } catch (_: Exception) {
            throw TsnetStateKeyException("could not unwrap tsnet state key")
        } finally {
            iv.fill(0)
            encrypted.fill(0)
        }
    }

    override fun delete() {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val GCM_TAG_BITS = 128
    }
}

class TsnetStateKeyException(message: String) : IllegalStateException(message)
