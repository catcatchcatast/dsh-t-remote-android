/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.data


import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.GeneralSecurityException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory

class DshEncryptedBlobStoreTest {
    @Test
    fun namedDecodedReadDecryptsAndDecodesOnlyOnceWhileVerifyingTheRealResolverProof() {
        val root = createTempDirectory("dsh-named-decoded-cache-").toFile()
        val alias = "epoch-cache-${UUID.randomUUID()}"
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val keys = mutableMapOf(alias to key)
        val resolverLookups = AtomicInteger()
        val createCount = AtomicInteger()
        val decryptForReuseCount = AtomicInteger()
        val decoderCount = AtomicInteger()
        val resolver = DshSensitiveKeyResolver(
            existingKey = { keyAlias ->
                resolverLookups.incrementAndGet()
                keys[keyAlias]
            },
            createKey = {
                createCount.incrementAndGet()
                error("read-only epoch access must not create a key")
            },
        )
        val delegate = AesGcmSensitiveBlobCodec(key)
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = delegate.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = delegate.decrypt(ciphertext, associatedData)

            override fun decryptForReuse(ciphertext: ByteArray, associatedData: ByteArray): DshAuthenticatedBlobRead {
                decryptForReuseCount.incrementAndGet()
                return resolver.decryptForReuse(alias, ciphertext, associatedData)
            }
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            store.writeNamed("host-a", "history-epoch-state", "active", "epoch-a".toByteArray())
            val decoderOwner = Any()
            fun read(): String? = store.readNamedDecoded(
                "host-a",
                "history-epoch-state",
                "active",
                decoderOwner,
            ) { bytes ->
                decoderCount.incrementAndGet()
                bytes.toString(Charsets.UTF_8)
            }

            assertEquals("epoch-a", read())
            assertEquals("epoch-a", read())
            assertEquals(1, decryptForReuseCount.get())
            assertEquals(1, decoderCount.get())
            // The initial read authenticates the blob and its canary; the cache hit verifies only
            // the canary again.
            assertEquals(3, resolverLookups.get())
            assertEquals(0, createCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedDecodedCacheEvictsTheFifthHostAndSeparatesDecoderOwners() {
        val root = createTempDirectory("dsh-named-decoded-quota-").toFile()
        val alias = "quota-key-${UUID.randomUUID()}"
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 7).toByte() }, "AES")
        val resolver = DshSensitiveKeyResolver({ key }, { error("cache reads must not create a key") })
        val delegate = AesGcmSensitiveBlobCodec(key)
        val decryptForReuseCount = AtomicInteger()
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = delegate.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = delegate.decrypt(ciphertext, associatedData)

            override fun decryptForReuse(ciphertext: ByteArray, associatedData: ByteArray): DshAuthenticatedBlobRead {
                decryptForReuseCount.incrementAndGet()
                return resolver.decryptForReuse(alias, ciphertext, associatedData)
            }
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            val decoderOwner = Any()
            val hosts = (1..5).map { "host-$it" }
            hosts.forEach { host ->
                store.writeNamed(host, "history-epoch-state", "active", "epoch-$host".toByteArray())
            }
            fun read(host: String, owner: Any, prefix: String): String? = store.readNamedDecoded(
                host,
                "history-epoch-state",
                "active",
                owner,
            ) { bytes -> prefix + bytes.toString(Charsets.UTF_8) }

            hosts.forEach { host -> assertEquals("$host:epoch-$host", read(host, decoderOwner, "$host:")) }
            assertEquals(5, decryptForReuseCount.get())
            // The fifth insert evicts host-1 under the four-entry limit.
            assertEquals("host-1:epoch-host-1", read("host-1", decoderOwner, "host-1:"))
            assertEquals(6, decryptForReuseCount.get())
            // A distinct decoder owner cannot reuse or cast the cached result.
            assertEquals("owner-b:epoch-host-5", read("host-5", Any(), "owner-b:"))
            assertEquals(7, decryptForReuseCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedDecodedReadRevalidatesSameSizeSameMtimeReplacementAndRejectsTampering() {
        val root = createTempDirectory("dsh-named-decoded-fingerprint-").toFile()
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val delegate = AesGcmSensitiveBlobCodec(key)
        var decryptForReuseCount = 0
        var decoderCount = 0
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = delegate.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = delegate.decrypt(ciphertext, associatedData)

            override fun decryptForReuse(ciphertext: ByteArray, associatedData: ByteArray): DshAuthenticatedBlobRead {
                decryptForReuseCount++
                return DshSensitiveKeyResolver({ key }, { error("must not create a key") })
                    .decryptForReuse("unused", ciphertext, associatedData)
            }
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            val writer = DshEncryptedBlobStore(root, delegate)
            val reference = writer.writeNamed("host-a", "history-epoch-state", "active", "epoch-a".toByteArray())
            val file = java.io.File(root, reference)
            val originalMtime = file.lastModified()
            val originalSize = file.length()
            val owner = Any()
            fun read(): String? = store.readNamedDecoded("host-a", "history-epoch-state", "active", owner) { bytes ->
                decoderCount++
                bytes.toString(Charsets.UTF_8)
            }

            assertEquals("epoch-a", read())
            writer.writeNamed("host-a", "history-epoch-state", "active", "epoch-b".toByteArray())
            assertEquals(originalSize, file.length())
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(originalMtime))
            assertEquals("epoch-b", read())
            assertEquals(2, decryptForReuseCount)
            assertEquals(2, decoderCount)

            val tampered = file.readBytes().also { bytes -> bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte() }
            file.writeBytes(tampered)
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(originalMtime))
            assertThrows(GeneralSecurityException::class.java) { read() }
            assertEquals(2, decoderCount)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedDecodedReadFailsClosedAcrossKeyRemovalAndReplacementWithoutCreatingOrWriting() {
        val root = createTempDirectory("dsh-named-decoded-keyproof-").toFile()
        val alias = "epoch-key-${UUID.randomUUID()}"
        val oldKey = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val replacementKey = SecretKeySpec(ByteArray(32) { index -> (index + 41).toByte() }, "AES")
        val keys = mutableMapOf(alias to oldKey)
        val createCount = AtomicInteger()
        val encryptCount = AtomicInteger()
        val resolver = DshSensitiveKeyResolver(
            existingKey = { keyAlias -> keys[keyAlias] },
            createKey = {
                createCount.incrementAndGet()
                error("read-only epoch access must not create a key")
            },
        )
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                encryptCount.incrementAndGet()
                return AesGcmSensitiveBlobCodec(oldKey).encrypt(plaintext, associatedData)
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = AesGcmSensitiveBlobCodec(resolver.resolveForDecryption(alias)).decrypt(ciphertext, associatedData)

            override fun decryptForReuse(ciphertext: ByteArray, associatedData: ByteArray): DshAuthenticatedBlobRead = resolver.decryptForReuse(alias, ciphertext, associatedData)
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            store.writeNamed("host-a", "history-epoch-state", "active", "epoch-a".toByteArray())
            val owner = Any()
            fun read(): String? = store.readNamedDecoded("host-a", "history-epoch-state", "active", owner) { bytes ->
                bytes.toString(Charsets.UTF_8)
            }

            assertEquals("epoch-a", read())
            keys.remove(alias)
            assertThrows(GeneralSecurityException::class.java) { read() }
            keys[alias] = replacementKey
            assertThrows(GeneralSecurityException::class.java) { read() }
            keys[alias] = oldKey
            assertEquals("epoch-a", read())
            assertEquals(0, createCount.get())
            assertEquals(1, encryptCount.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolverRejectsAliasRotationDuringTheInitialReadProofWithoutCreatingAKey() {
        val alias = "rotating-key-${UUID.randomUUID()}"
        val oldKey = SecretKeySpec(ByteArray(32) { index -> (index + 3).toByte() }, "AES")
        val replacementKey = SecretKeySpec(ByteArray(32) { index -> (index + 53).toByte() }, "AES")
        var lookups = 0
        var createCount = 0
        val resolver = DshSensitiveKeyResolver(
            existingKey = {
                lookups++
                if (lookups == 1) oldKey else replacementKey
            },
            createKey = {
                createCount++
                error("read proof must never create a replacement key")
            },
        )
        val associatedData = "host-a".toByteArray(Charsets.UTF_8)
        val ciphertext = AesGcmSensitiveBlobCodec(oldKey).encrypt("epoch-a".toByteArray(), associatedData)
        try {
            assertThrows(GeneralSecurityException::class.java) {
                resolver.decryptForReuse(alias, ciphertext, associatedData)
            }
            assertEquals(2, lookups)
            assertEquals(0, createCount)
        } finally {
            ciphertext.fill(0)
            associatedData.fill(0)
        }
    }

    @Test
    fun codecRoundTripsLargePayloadsWithExactDshBlobLengths() {
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val codec = AesGcmSensitiveBlobCodec(key)
        val associatedData = "host-a".toByteArray(Charsets.UTF_8)
        val payloadSizes = listOf(
            0, 1, 4095, 4096, 4097, 65_535, 65_536, 65_537, 84_034, 131_071, 131_072, 150_000, 300_000,
        )

        payloadSizes.forEach { size ->
            val plaintext = ByteArray(size) { index -> ((index * 31 + 17) and 0xff).toByte() }
            val ciphertext = codec.encrypt(plaintext, associatedData)
            try {
                assertEquals("DSH-BLOB-1".length + 12 + size + 16, ciphertext.size)
                assertArrayEquals(plaintext, codec.decrypt(ciphertext, associatedData))
            } finally {
                ciphertext.fill(0)
            }
        }
    }

    @Test
    fun codecInteroperatesWithLegacyOneShotGcmBlobAndStandardDecrypt() {
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val codec = AesGcmSensitiveBlobCodec(key)
        val associatedData = "host-a".toByteArray(Charsets.UTF_8)
        val plaintext = ByteArray(150_000) { index -> ((index * 13 + 3) and 0xff).toByte() }
        val iv = ByteArray(12) { index -> (index + 5).toByte() }
        val legacyCiphertext = legacyOneShotBlob(key, plaintext, associatedData, iv)

        try {
            assertArrayEquals(plaintext, codec.decrypt(legacyCiphertext, associatedData))

            val currentCiphertext = codec.encrypt(plaintext, associatedData)
            try {
                val currentIv = currentCiphertext.copyOfRange("DSH-BLOB-1".length, "DSH-BLOB-1".length + 12)
                val currentBody = currentCiphertext.copyOfRange("DSH-BLOB-1".length + 12, currentCiphertext.size)
                try {
                    val standardPlaintext = Cipher.getInstance("AES/GCM/NoPadding").apply {
                        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, currentIv))
                        updateAAD(associatedData)
                    }.doFinal(currentBody)
                    assertArrayEquals(plaintext, standardPlaintext)
                } finally {
                    currentIv.fill(0)
                    currentBody.fill(0)
                }
            } finally {
                currentCiphertext.fill(0)
            }
        } finally {
            legacyCiphertext.fill(0)
        }
    }

    @Test
    fun codecRejectsWrongAssociatedDataAndTamperedCiphertext() {
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        val codec = AesGcmSensitiveBlobCodec(key)
        val associatedData = "host-a".toByteArray(Charsets.UTF_8)
        val plaintext = ByteArray(150_000) { index -> ((index * 7 + 11) and 0xff).toByte() }
        val ciphertext = codec.encrypt(plaintext, associatedData)
        val tamperedCiphertext = ciphertext.copyOf().also { copy ->
            copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() xor 1).toByte()
        }

        try {
            assertThrows(GeneralSecurityException::class.java) {
                codec.decrypt(ciphertext, "wrong-host".toByteArray(Charsets.UTF_8))
            }
            assertThrows(GeneralSecurityException::class.java) {
                codec.decrypt(tamperedCiphertext, associatedData)
            }
        } finally {
            ciphertext.fill(0)
            tamperedCiphertext.fill(0)
        }
    }

    @Test
    fun authenticatedSizeUsesEncryptedDiskBytesAndPreservesTamperingForRetry() {
        val root = createTempDirectory("dsh-sized-blob-").toFile()
        try {
            val store = DshEncryptedBlobStore(
                root,
                AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")),
            )
            val reference = store.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)
            val validPayload = file.readBytes()

            assertEquals(file.length(), store.size("host-a", reference))
            file.writeBytes(byteArrayOf(1, 2, 3))

            assertNull(store.size("host-a", reference))
            assertTrue(file.exists())
            file.writeBytes(validPayload)
            assertEquals("plaintext", store.read("host-a", reference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readPreservesInvalidMagicAndCanReadAfterPayloadIsRestored() {
        val root = createTempDirectory("dsh-read-invalid-magic-").toFile()
        try {
            val store = DshEncryptedBlobStore(
                root,
                AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")),
            )
            val reference = store.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)
            val validPayload = file.readBytes()
            file.writeBytes("invalid-magic".toByteArray())

            assertNull(store.read("host-a", reference))
            assertTrue(file.exists())
            file.writeBytes(validPayload)
            assertEquals("plaintext", store.read("host-a", reference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readPreservesTransientDecryptionFailureForRetry() {
        val root = createTempDirectory("dsh-read-decrypt-retry-").toFile()
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        var failDecrypt = true
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = realCodec.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                if (failDecrypt) throw GeneralSecurityException("temporary keystore failure")
                return realCodec.decrypt(ciphertext, associatedData)
            }
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            val reference = store.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)

            assertNull(store.read("host-a", reference))
            assertTrue(file.exists())
            failDecrypt = false
            assertEquals("plaintext", store.read("host-a", reference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readBoundedPreservesShortRead() {
        val root = createTempDirectory("dsh-bounded-short-read-").toFile()
        val codec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        try {
            val writer = DshEncryptedBlobStore(root, codec)
            val reference = writer.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)
            val validPayload = file.readBytes()
            val store = DshEncryptedBlobStore(root, codec) { _ ->
                val delegate = ByteArrayInputStream(validPayload)
                object : InputStream() {
                    private var firstRead = true

                    override fun read(): Int = delegate.read()

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (!firstRead) return -1
                        firstRead = false
                        return delegate.read(buffer, offset, (length / 2).coerceAtLeast(1))
                    }

                    override fun close() = delegate.close()
                }
            }

            assertTrue(store.readBounded("host-a", reference, validPayload.size.toLong()) is DshBoundedBlobRead.MissingOrUnreadable)
            assertTrue(file.exists())
            assertEquals("plaintext", writer.read("host-a", reference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readBoundedPreservesTransientDecryptionFailureForRetry() {
        val root = createTempDirectory("dsh-bounded-decrypt-retry-").toFile()
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        var failDecrypt = true
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = realCodec.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                if (failDecrypt) throw GeneralSecurityException("temporary keystore failure")
                return realCodec.decrypt(ciphertext, associatedData)
            }
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            val reference = store.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)
            val maxBytes = file.length()

            assertTrue(store.readBounded("host-a", reference, maxBytes) is DshBoundedBlobRead.MissingOrUnreadable)
            assertTrue(file.exists())
            failDecrypt = false
            val result = store.readBounded("host-a", reference, maxBytes)
            assertArrayEquals("plaintext".toByteArray(), (result as DshBoundedBlobRead.Value).bytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun physicalSizeReadsScopedMetadataWithoutDecryptingOrQuarantiningPayload() {
        val root = createTempDirectory("dsh-physical-sized-blob-").toFile()
        try {
            val store = DshEncryptedBlobStore(
                root,
                AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")),
            )
            val reference = store.write("host-a", "fixture", "plaintext".toByteArray())
            val file = java.io.File(root, reference)
            file.writeBytes(byteArrayOf(1, 2, 3))

            assertEquals(3L, store.physicalSize("host-a", reference))
            assertTrue(file.exists())
            assertNull(store.physicalSize("host-b", reference))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedPhysicalScanStreamsEachExactToolNamespaceAcrossHosts() {
        val root = createTempDirectory("dsh-named-physical-scan-").toFile()
        try {
            val store = DshEncryptedBlobStore(
                root,
                AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")),
            )
            val detail = store.writeNamed("host-a", "tool-detail", "detail", "detail".toByteArray())
            val page = store.writeNamed("host-a", "tool-detail-page", "page", "page".toByteArray())
            val manifest = store.writeNamed("host-b", "tool-detail-manifest", "manifest", "manifest".toByteArray())
            val index = store.writeNamed(
                "__dsh_tool_details_lru__",
                "tool-detail-cache-manifest",
                "lru",
                "index".toByteArray(),
            )
            val unrelated = store.writeNamed("host-a", "history-preview", "preview", "preview".toByteArray())
            java.io.File(root, "$detail.tmp").writeText("temporary")

            val found = mutableMapOf<String, MutableList<Pair<String, String>>>()
            listOf(
                "tool-detail",
                "tool-detail-page",
                "tool-detail-manifest",
                "tool-detail-cache-manifest",
            ).forEach { kind ->
                store.forEachNamedPhysicalFile(kind) { hostId, reference, bytes, lastModified ->
                    assertTrue(bytes > 0L)
                    assertTrue(lastModified > 0L)
                    found.getOrPut(kind) { mutableListOf() } += hostId to reference
                }
            }

            assertEquals(listOf("host-a" to detail), found["tool-detail"])
            assertEquals(listOf("host-a" to page), found["tool-detail-page"])
            assertEquals(listOf("host-b" to manifest), found["tool-detail-manifest"])
            assertEquals(listOf("__dsh_tool_details_lru__" to index), found["tool-detail-cache-manifest"])
            assertFalse(found.values.flatten().any { (_, reference) -> reference == unrelated })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedReplacementKeepsOneFileAndFailedEncryptionPreservesPreviousValue() {
        val root = createTempDirectory("dsh-named-blob-").toFile()
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        var failWrites = false
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                check(!failWrites) { "fixture encryption unavailable" }
                return realCodec.encrypt(plaintext, associatedData)
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = realCodec.decrypt(ciphertext, associatedData)
        }
        try {
            val store = DshEncryptedBlobStore(root, codec)
            val reference = store.writeNamed("host-a", "manifest", "fixture", "old".toByteArray())
            assertEquals(reference, store.writeNamed("host-a", "manifest", "fixture", "new".toByteArray()))
            assertEquals("new", store.read("host-a", reference)?.toString(Charsets.UTF_8))
            failWrites = true
            assertTrue(runCatching { store.writeNamed("host-a", "manifest", "fixture", "failed".toByteArray()) }.isFailure)
            assertEquals("new", store.read("host-a", reference)?.toString(Charsets.UTF_8))
            assertEquals(1, root.walkTopDown().count { it.isFile })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun referencesCannotTraverseIntoAnotherHostsDirectory() {
        val root = createTempDirectory("dsh-scoped-blob-").toFile()
        try {
            val store = DshEncryptedBlobStore(root, AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32), "AES")))
            val a = store.write("host-a", "fixture", "a".toByteArray())
            val b = store.write("host-b", "fixture", "b".toByteArray())
            val traversal = a.substringBeforeLast('/') + "/../" + b.removePrefix("dsh/v1/")
            assertFalse(store.contains("host-a", traversal))
            assertNull(store.read("host-a", traversal))
            store.delete("host-a", traversal)
            assertTrue(store.contains("host-b", b))
            assertEquals("b", store.read("host-b", b)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun keyResolverSerializesFirstCreationAcrossInstances() {
        val alias = "test-${UUID.randomUUID()}"
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val stored = java.util.concurrent.ConcurrentHashMap<String, javax.crypto.SecretKey>()
        val createCount = AtomicInteger()
        val existingKey = { keyAlias: String -> stored[keyAlias] }
        val createKey = { keyAlias: String ->
            createCount.incrementAndGet()
            Thread.sleep(25)
            stored[keyAlias] = key
            key
        }
        val firstResolver = DshSensitiveKeyResolver(existingKey, createKey)
        val secondResolver = DshSensitiveKeyResolver(existingKey, createKey)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<javax.crypto.SecretKey> {
                start.await()
                firstResolver.resolveForEncryption(alias)
            }
            val second = executor.submit<javax.crypto.SecretKey> {
                start.await()
                secondResolver.resolveForEncryption(alias)
            }
            start.countDown()

            assertSame(key, first.get(5, TimeUnit.SECONDS))
            assertSame(key, second.get(5, TimeUnit.SECONDS))
            assertEquals(1, createCount.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun keyResolverDecryptDoesNotCreateMissingKeyAndPreservesExistingKey() {
        val alias = "test-${UUID.randomUUID()}"
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val createCount = AtomicInteger()
        val missingResolver = DshSensitiveKeyResolver(
            existingKey = { null },
            createKey = {
                createCount.incrementAndGet()
                key
            },
        )

        assertThrows(GeneralSecurityException::class.java) {
            missingResolver.resolveForDecryption(alias)
        }
        assertEquals(0, createCount.get())

        val existingResolver = DshSensitiveKeyResolver(
            existingKey = { key },
            createKey = { error("existing key must not be replaced") },
        )
        assertSame(key, existingResolver.resolveForEncryption(alias))
        assertSame(key, existingResolver.resolveForDecryption(alias))
    }

    private fun legacyOneShotBlob(
        key: SecretKeySpec,
        plaintext: ByteArray,
        associatedData: ByteArray,
        iv: ByteArray,
    ): ByteArray {
        val encrypted = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            updateAAD(associatedData)
        }.doFinal(plaintext)
        return "DSH-BLOB-1".toByteArray(Charsets.US_ASCII) + iv + encrypted
    }
}
