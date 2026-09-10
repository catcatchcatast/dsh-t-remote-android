/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.data


import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory

/** Verifies encrypted bounded text pages and complete-manifest publication semantics. */
@RunWith(RobolectricTestRunner::class)
class DshTextBodyStoreTest {
    private val ref = DshDetailsRef(42, 3, "message.content")

    @Test
    fun storesUtf8PagesWithoutPlaintextAndReadsAfterStoreRecreation() = runBlocking {
        val root = tempRoot()
        val firstText = "第一块-你好-".repeat(40)
        val secondText = "第二块-世界-".repeat(40)
        val thirdText = "第三块-完成-".repeat(40)
        val pages = pages(firstText, secondText, thirdText)
        val session = DshSessionRef(HostId("host-a"), "session-1")
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(session, ref, pages.first()) { offset ->
                pages.single { it.offset == offset }
            }

            val completeText = listOf(firstText, secondText, thirdText).joinToString("")
            assertEquals(1, body.chunkCount)
            assertEquals(completeText.toByteArray(Charsets.UTF_8).size, body.totalBytes)
            val recreated = DshTextBodyStore(blobStore(root))
            assertEquals(completeText, recreated.readChunk(session, body, 0))
            assertTrue(
                root.walkTopDown().filter(File::isFile).all { file ->
                    val raw = file.readBytes().toString(Charsets.UTF_8)
                    !raw.contains(firstText) && !raw.contains(secondText) && !raw.contains(thirdText)
                },
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sameTextUsesStableUtf8ChunksAcrossRemotePageBoundaries() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "session-1")
        val unit = "甲a😀乙中\n"
        val completeText = unit.repeat(9_000)
        val firstRemotePaging = partitionedPages(session, completeText, unit.length * 1_000)
        val secondRemotePaging = partitionedPages(session, completeText, unit.length * 1_300)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val firstBody = store.store(session, ref, firstRemotePaging.first()) { offset ->
                firstRemotePaging.single { it.offset == offset }
            }
            val firstChunks = readChunks(store, session, firstBody)
            val secondBody = store.store(session, ref, secondRemotePaging.first()) { offset ->
                secondRemotePaging.single { it.offset == offset }
            }
            val secondChunks = readChunks(store, session, secondBody)

            assertTrue(firstBody.chunkCount > 1)
            assertEquals(firstBody, secondBody)
            assertEquals(firstChunks, secondChunks)
            assertEquals(completeText, firstChunks.joinToString(""))
            assertTrue(
                firstChunks.all { chunk ->
                    chunk.toByteArray(Charsets.UTF_8).size <= 64 * 1024 &&
                        (chunk.firstOrNull()?.let { !Character.isLowSurrogate(it) } ?: true) &&
                        (chunk.lastOrNull()?.let { !Character.isHighSurrogate(it) } ?: true)
                },
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failureOrCancellationNeverPublishesPartialManifestOrDamagesCompleteBody() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "session-1")
        val first = page(session, "old-first", 0, hasMore = true, nextOffset = 9, totalBytes = 17)
        val last = page(session, "old-last", 9, hasMore = false, nextOffset = 17, totalBytes = 17)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(session, ref, first) { last }
            assertEquals("old-firstold-last", store.readChunk(session, body, 0))
            val completeFileCount = root.walkTopDown().count(File::isFile)

            val replacement = page(
                session,
                "n".repeat(64 * 1024),
                0,
                hasMore = true,
                nextOffset = 64 * 1024,
                totalBytes = 64 * 1024 + 2,
            )
            val replacementTail = page(
                session,
                "x",
                64 * 1024,
                hasMore = true,
                nextOffset = 64 * 1024 + 1,
                totalBytes = 64 * 1024 + 2,
            )
            try {
                store.store(session, ref, replacement) { offset ->
                    if (offset == 64 * 1024) replacementTail else throw IllegalStateException("remote failed")
                }
                throw AssertionError("store unexpectedly succeeded")
            } catch (expected: IllegalStateException) {
                assertEquals("remote failed", expected.message)
            }
            assertEquals("old-firstold-last", store.readChunk(session, body, 0))
            assertEquals(completeFileCount, root.walkTopDown().count(File::isFile))

            val cancelledRef = DshDetailsRef(43, 1, "message.content")
            val cancelledFirst = page(
                session,
                "c".repeat(64 * 1024),
                0,
                hasMore = true,
                nextOffset = 64 * 1024,
                totalBytes = 64 * 1024 + 2,
                ref = cancelledRef,
            )
            val cancelledTail = page(
                session,
                "y",
                64 * 1024,
                hasMore = true,
                nextOffset = 64 * 1024 + 1,
                totalBytes = 64 * 1024 + 2,
                ref = cancelledRef,
            )
            try {
                store.store(session, cancelledRef, cancelledFirst) { offset ->
                    if (offset == 64 * 1024) cancelledTail else throw CancellationException("cancelled")
                }
                throw AssertionError("store unexpectedly succeeded")
            } catch (expected: CancellationException) {
                assertEquals("cancelled", expected.message)
            }
            val noBody = DshCachedTextBody(cancelledRef, 1, 64 * 1024 + 1)
            val missing = try {
                store.readChunk(session, noBody, 0)
                null
            } catch (error: Exception) {
                error
            }
            assertTrue(missing is IllegalStateException)
            assertTrue(missing?.message.orEmpty().contains("manifest"))
            assertEquals(completeFileCount, root.walkTopDown().count(File::isFile))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sameSessionAndSequenceRemainHostScoped() = runBlocking {
        val root = tempRoot()
        val hostA = DshSessionRef(HostId("host-a"), "same-session")
        val hostB = DshSessionRef(HostId("host-b"), "same-session")
        val pageA = page(hostA, "host-a-body", 0, hasMore = false, nextOffset = 11, totalBytes = 11)
        val pageB = page(hostB, "host-b-body", 0, hasMore = false, nextOffset = 11, totalBytes = 11)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val bodyA = store.store(hostA, ref, pageA) { error("not called") }
            val bodyB = store.store(hostB, ref, pageB) { error("not called") }
            assertEquals("host-a-body", store.readChunk(hostA, bodyA, 0))
            assertEquals("host-b-body", store.readChunk(hostB, bodyB, 0))
            assertFalse(store.readChunk(hostA, bodyA, 0) == store.readChunk(hostB, bodyB, 0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun completeManifestIsReusedAndConcurrentLoadsShareOneFetch() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        val firstText = "第一块：你好"
        val secondText = "第二块：完成"
        val firstBytes = firstText.toByteArray(Charsets.UTF_8).size
        val totalBytes = firstBytes + secondText.toByteArray(Charsets.UTF_8).size
        val pages = listOf(
            page(session, firstText, 0, hasMore = true, nextOffset = firstBytes, totalBytes = totalBytes),
            page(session, secondText, firstBytes, hasMore = false, nextOffset = totalBytes, totalBytes = totalBytes),
        )
        val firstCalls = AtomicInteger()
        try {
            val store = DshTextBodyStore(blobStore(root))
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val firstLoad = async(Dispatchers.Default) {
                store.loadOrStore(
                    session = session,
                    ref = ref,
                    loadFirst = {
                        firstCalls.incrementAndGet()
                        entered.complete(Unit)
                        gate.await()
                        pages.first()
                    },
                    loadNext = { offset -> pages.single { it.offset == offset } },
                )
            }
            entered.await()
            val secondLoad = async(Dispatchers.Default) {
                store.loadOrStore(
                    session = session,
                    ref = ref,
                    loadFirst = {
                        firstCalls.incrementAndGet()
                        pages.first()
                    },
                    loadNext = { offset -> pages.single { it.offset == offset } },
                )
            }
            gate.complete(Unit)
            assertTrue(firstLoad.await() is DshTextBodyLoadResult.Cached)
            assertTrue(secondLoad.await() is DshTextBodyLoadResult.Cached)
            assertEquals(1, firstCalls.get())

            val cacheHit = store.loadOrStore(
                session = session,
                ref = ref,
                loadFirst = { error("complete cache should avoid HTTP") },
                loadNext = { error("complete cache should avoid HTTP") },
            )
            assertTrue(cacheHit is DshTextBodyLoadResult.Cached)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun successfulReplacementReclaimsOnlyPreviousChunks() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        val oldFirst = page(session, "old-first", 0, hasMore = true, nextOffset = 9, totalBytes = 17)
        val oldLast = page(session, "old-last", 9, hasMore = false, nextOffset = 17, totalBytes = 17)
        val newFirst = page(session, "new-first", 0, hasMore = true, nextOffset = 9, totalBytes = 17)
        val newLast = page(session, "new-last", 9, hasMore = false, nextOffset = 17, totalBytes = 17)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val oldBody = store.store(session, ref, oldFirst) { oldLast }
            val completeFileCount = root.walkTopDown().count(File::isFile)
            val newBody = store.store(session, ref, newFirst) { newLast }

            assertEquals(oldBody, newBody)
            assertEquals(completeFileCount, root.walkTopDown().count(File::isFile))
            assertEquals("new-firstnew-last", store.readChunk(session, newBody, 0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptChunkInvalidatesManifestWithPreciseUnavailableError() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(
                session,
                ref,
                page(session, "only-page", 0, hasMore = false, nextOffset = 9, totalBytes = 9),
            ) { error("not called") }
            val invalidIndex = try {
                store.readChunk(session, body, body.chunkCount)
                null
            } catch (error: Exception) {
                error
            }
            assertTrue(invalidIndex is IllegalArgumentException)
            assertFalse(invalidIndex is CachedTextBodyUnavailableException)
            root.walkTopDown()
                .first { it.isFile && it.name.startsWith("text-body-chunk-") }
                .delete()

            val unavailable = try {
                store.readChunk(session, body, 0)
                null
            } catch (error: Exception) {
                error
            }
            assertTrue(unavailable is CachedTextBodyUnavailableException)
            assertTrue(root.walkTopDown().none { it.isFile && it.name.startsWith("text-body-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalBodyReadsEveryChunkWithoutAnyRemoteRepairSeam() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        val text = "0123456789".repeat(15_000)
        val pages = partitionedPages(session, text, charsPerPage = 20_000)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(session, ref, pages.first()) { offset ->
                pages.single { it.offset == offset }
            }
            assertTrue(body.chunkCount > 1)

            val result = store.verifyLocalBody(session, body)

            assertEquals(
                DshLocalBodyVerificationResult.Complete(body.chunkCount, body.totalBytes),
                result,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalBodyReturnsIncompleteAndInvalidatesWhenChunkIsMissing() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        val pages = partitionedPages(session, "missing-chunk-".repeat(15_000), charsPerPage = 20_000)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(session, ref, pages.first()) { offset ->
                pages.single { it.offset == offset }
            }
            assertTrue(body.chunkCount > 1)
            val chunk = root.walkTopDown().first { it.isFile && it.name.startsWith("text-body-chunk-") }
            assertTrue(chunk.delete())

            val result = store.verifyLocalBody(session, body)

            assertTrue(result is DshLocalBodyVerificationResult.Incomplete)
            assertTrue(result.verifiedChunkCount < body.chunkCount)
            assertTrue(result.verifiedBytes < body.totalBytes)
            assertTrue(root.walkTopDown().none { it.isFile && it.name.startsWith("text-body-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalBodyReturnsIncompleteAndInvalidatesWhenChunkIsCorrupt() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        val pages = partitionedPages(session, "corrupt-chunk-".repeat(15_000), charsPerPage = 20_000)
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(session, ref, pages.first()) { offset ->
                pages.single { it.offset == offset }
            }
            assertTrue(body.chunkCount > 1)
            val chunk = root.walkTopDown().first { it.isFile && it.name.startsWith("text-body-chunk-") }
            chunk.writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            val result = store.verifyLocalBody(session, body)

            assertTrue(result is DshLocalBodyVerificationResult.Incomplete)
            assertTrue(result.verifiedChunkCount < body.chunkCount)
            assertTrue(root.walkTopDown().none { it.isFile && it.name.startsWith("text-body-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalBodyRejectsOversizedCiphertextBeforeAllocatingIt() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(
                session,
                ref,
                page(session, "small", 0, hasMore = false, nextOffset = 5, totalBytes = 5),
            ) { error("not called") }
            val chunk = root.walkTopDown().first { it.isFile && it.name.startsWith("text-body-chunk-") }
            chunk.writeBytes(ByteArray(128 * 1024))

            val result = store.verifyLocalBody(session, body)

            assertTrue(result is DshLocalBodyVerificationResult.Incomplete)
            assertEquals(0, result.verifiedChunkCount)
            assertEquals(0, result.verifiedBytes)
            assertTrue(root.walkTopDown().none { it.isFile && it.name.startsWith("text-body-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalBodyPropagatesCancellationWhileWaitingForBodyLock() = runBlocking {
        val root = tempRoot()
        val session = DshSessionRef(HostId("host-a"), "same-session")
        try {
            val store = DshTextBodyStore(blobStore(root))
            val body = store.store(
                session,
                ref,
                page(session, "old", 0, hasMore = false, nextOffset = 3, totalBytes = 3),
            ) { error("not called") }
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val replacementFirst = page(session, "new-first", 0, hasMore = true, nextOffset = 9, totalBytes = 17)
            val replacementLast = page(session, "new-last", 9, hasMore = false, nextOffset = 17, totalBytes = 17)
            val writer = async(Dispatchers.Default) {
                store.store(session, ref, replacementFirst) {
                    entered.complete(Unit)
                    gate.await()
                    replacementLast
                }
            }
            try {
                entered.await()
                val verification = async(start = CoroutineStart.UNDISPATCHED) {
                    store.verifyLocalBody(session, body)
                }
                verification.cancel()
                val failure = runCatching { verification.await() }.exceptionOrNull()

                assertTrue(failure is CancellationException)
            } finally {
                gate.complete(Unit)
                writer.await()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cachedBodyJsonRejectsMalformedNumbersAndRoundTrips() {
        val body = DshCachedTextBody(ref, chunkCount = 3, totalBytes = 99)
        assertEquals(body, DshCachedTextBody.fromJson(body.toJson()))
        assertEquals(null, DshCachedTextBody.fromJson(JSONObject(body.toJson().toString()).put("seq", -1)))
        assertEquals(null, DshCachedTextBody.fromJson(JSONObject(body.toJson().toString()).put("totalBytes", -1)))
        assertEquals(null, DshCachedTextBody.fromJson(JSONObject(body.toJson().toString()).put("chunkCount", 0)))
        assertEquals(null, DshCachedTextBody.fromJson(JSONObject(body.toJson().toString()).put("seq", 1.5)))
    }

    private suspend fun readChunks(
        store: DshTextBodyStore,
        session: DshSessionRef,
        body: DshCachedTextBody,
    ): List<String> = buildList {
        repeat(body.chunkCount) { index ->
            add(store.readChunk(session, body, index))
        }
    }

    private fun partitionedPages(
        session: DshSessionRef,
        text: String,
        charsPerPage: Int,
        ref: DshDetailsRef = this.ref,
    ): List<DshSessionSyncV3DetailChunk> {
        val pieces = buildList {
            var start = 0
            while (start < text.length) {
                var end = minOf(text.length, start + charsPerPage)
                if (end < text.length && text[end] in '\uDC00'..'\uDFFF') end++
                add(text.substring(start, end))
                start = end
            }
        }
        val totalBytes = text.toByteArray(Charsets.UTF_8).size
        var offset = 0
        return pieces.mapIndexed { index, piece ->
            val bytes = piece.toByteArray(Charsets.UTF_8).size
            page(
                session = session,
                text = piece,
                offset = offset,
                hasMore = index < pieces.lastIndex,
                nextOffset = offset + bytes,
                totalBytes = totalBytes,
                ref = ref,
            ).also { offset += bytes }
        }
    }

    private fun pages(vararg text: String): List<DshSessionSyncV3DetailChunk> {
        val session = DshSessionRef(HostId("host-a"), "session-1")
        val total = text.joinToString("").toByteArray(Charsets.UTF_8).size
        var offset = 0
        return text.mapIndexed { index, value ->
            val bytes = value.toByteArray(Charsets.UTF_8).size
            val page = page(session, value, offset, index < text.lastIndex, offset + bytes, total, ref)
            offset += bytes
            page
        }
    }

    private fun page(
        session: DshSessionRef,
        text: String,
        offset: Int,
        hasMore: Boolean,
        nextOffset: Int,
        totalBytes: Int,
        ref: DshDetailsRef = this.ref,
    ): DshSessionSyncV3DetailChunk = DshSessionSyncV3DetailChunk(
        sessionId = session.sessionId,
        ref = ref,
        offset = offset,
        limit = 64 * 1024,
        text = text,
        totalBytes = totalBytes,
        nextOffset = nextOffset,
        hasMore = hasMore,
    )

    private fun blobStore(root: File): DshEncryptedBlobStore = DshEncryptedBlobStore(
        root,
        AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")),
    )

    private fun tempRoot(): File = createTempDirectory("dsh-text-body-").toFile().also { it.deleteOnExit() }
}
