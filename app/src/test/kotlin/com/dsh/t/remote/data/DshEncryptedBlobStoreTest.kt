/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.data


import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.GeneralSecurityException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory

class DshEncryptedBlobStoreTest {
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
}
