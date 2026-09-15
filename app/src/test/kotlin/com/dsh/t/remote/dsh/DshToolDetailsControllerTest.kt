/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.AesGcmSensitiveBlobCodec
import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory

/**
 * Verifies complete encrypted detail paging, host/session isolation, cancellation, and offline
 * cache fallback.
 */
@RunWith(RobolectricTestRunner::class)
class DshToolDetailsControllerTest {
    private val host = HostId("host-a")
    private val session = DshSessionRef(host, "s-1")
    private val ref = DshDetailsRef(5, 1, "tool.result")

    @Test
    fun pagesAreFetchedOnDemandAndPersistedAsEncryptedSegments() = runBlocking {
        val root = tempRoot()
        val cache = cache(root)
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(200, chunk("part", offset = 0, next = 4, done = false)),
                HttpTransportResponse(200, chunk("rest", offset = 4, next = 8, done = true)),
            ),
        )
        val api = api(transport)
        val controllerScope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(api, cache, Dispatchers.Unconfined, controllerScope)
        val key = DshToolDetailsKey(session, ref)

        try {
            controller.load(key).join()
            val first = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertEquals("part", first.text)
            assertTrue(first.hasMore)
            controller.loadMore(key)?.join()

            val state = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertEquals("rest", state.text)
            assertEquals(4, state.offset)
            assertEquals(0, state.previousOffset)
            assertEquals("partrest", cache.read(key))
            assertTrue(root.walkTopDown().filter(File::isFile).all { !it.readBytes().toString(Charsets.UTF_8).contains("partrest") })
            assertEquals(2, transport.paths.size)
            assertTrue(transport.paths[0].contains("offset=0"))
            assertTrue(transport.paths[1].contains("offset=4"))
            controller.load(key).join()
            val cachedState = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertTrue(cachedState.fromCache)
            assertEquals("part", cachedState.text)
            assertEquals(0, cachedState.offset)
            assertEquals(2, transport.paths.size)
            controller.loadMore(key)?.join()
            controller.loadPrevious(key)?.join()
            val previous = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertEquals("part", previous.text)
            assertTrue(previous.fromCache)
            controller.release(key)
            assertTrue(controller.states.value.isEmpty())
            assertEquals("partrest", cache.read(key))
            controller.load(key).join()
            assertEquals("part", (controller.states.value[key] as DshToolDetailsLoadState.Ready).text)
            assertEquals(2, transport.paths.size)
        } finally {
            controller.close()
            controllerScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun cachedDetailsAreHostScopedAndServerFailureIsNotOffline() = runBlocking {
        val root = tempRoot()
        val cache = cache(root)
        val key = DshToolDetailsKey(session, ref)
        cache.writePage(
            key,
            DshSessionSyncV3DetailChunk(
                sessionId = "s-1",
                ref = ref,
                offset = 0,
                limit = 64,
                text = "cached",
                nextOffset = 6,
                hasMore = true,
            ),
        )
        val otherHostKey = DshToolDetailsKey(DshSessionRef(HostId("host-b"), "s-1"), ref)
        assertEquals("cached", cache.read(key))
        assertEquals(null, cache.read(otherHostKey))
        cache.invalidate(key)
        val transport = QueueHttpTransport(listOf(HttpTransportResponse(503, "temporary")))
        val controllerScope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(api(transport), cache, Dispatchers.Unconfined, controllerScope)

        try {
            controller.load(key).join()

            val state = controller.states.value[key] as DshToolDetailsLoadState.Failed
            assertEquals(null, state.cachedText)
        } finally {
            controller.close()
            controllerScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationDoesNotReplaceCachedBodyWithPartialContent() = runBlocking {
        val root = tempRoot()
        val cache = cache(root)
        val key = DshToolDetailsKey(session, ref)
        cache.writePage(
            key,
            DshSessionSyncV3DetailChunk(
                sessionId = "s-1",
                ref = ref,
                offset = 0,
                limit = 64,
                text = "cached",
                nextOffset = 6,
                hasMore = true,
            ),
        )
        val controllerScope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(
            api = DshMobileApiClient(host, NeverHttpTransport, EmptySseTransport, Dispatchers.Unconfined),
            cache = cache,
            ioDispatcher = Dispatchers.Unconfined,
            scope = controllerScope,
        )

        try {
            controller.load(key).join()
            val job = controller.loadMore(key)
            controller.cancel(key)
            job?.join()
            val state = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertEquals("cached", state.text)
            assertTrue(state.fromCache)
            assertEquals("cached", cache.read(key))
        } finally {
            controller.close()
            controllerScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun delayedCancellationRestoreCannotRepinAfterRelease() = runBlocking {
        val root = tempRoot()
        val ioDispatcher = QueuedDispatcher()
        // Two pages plus encrypted manifests/index exceed this budget, so the old page must be
        // evictable.
        val cache = cache(root, maxBytes = 900)
        val key = DshToolDetailsKey(session, ref)
        cache.writePage(key, page("one", 0, 6, hasMore = true, nextOffset = 3))
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(
            api = DshMobileApiClient(host, NeverHttpTransport, EmptySseTransport, Dispatchers.Unconfined),
            cache = cache,
            ioDispatcher = ioDispatcher,
            scope = scope,
        )
        try {
            val first = controller.load(key)
            ioDispatcher.runAll()
            first.join()

            val pending = controller.loadMore(key) ?: error("expected a second page request")
            ioDispatcher.runAll()
            controller.cancel(key)
            controller.release(key)
            ioDispatcher.runAll()
            pending.join()

            cache.writePage(key, page("two", 3, 6, hasMore = false, nextOffset = 6))
            assertNull(cache.readPage(key, 0))
            assertEquals("two", cache.readPage(key, 3)?.text)
        } finally {
            controller.close()
            ioDispatcher.runAll()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun releasingControllerUnpinsTheDisplayedPageForEviction() = runBlocking {
        val root = tempRoot()
        // Metadata is part of the same quota: one page, its per-key manifest, and the global LRU
        // manifest occupy roughly 532 encrypted bytes with this key shape.
        val cache = cache(root, maxBytes = 1_000)
        val transport = QueueHttpTransport(
            listOf(HttpTransportResponse(200, chunk("one", 0, 3, true))),
        )
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(api(transport), cache, Dispatchers.Unconfined, scope)
        val key = DshToolDetailsKey(session, ref)
        try {
            controller.load(key).join()
            controller.release(key)
            yield()
            cache.writePage(key, page("two", 3, 9, hasMore = true, nextOffset = 6))
            cache.writePage(key, page("tri", 6, 9, hasMore = false, nextOffset = 9))

            assertNull(cache.readPage(key, 0))
            assertEquals("tri", cache.readPage(key, 6)?.text)
        } finally {
            controller.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun delayedReleaseCannotUnpinNewlyDisplayedPage() = runBlocking {
        val root = tempRoot()
        val unpinDispatcher = QueuedDispatcher()
        val cache = cache(root, maxBytes = 1_000)
        val transport = QueueHttpTransport(listOf(HttpTransportResponse(200, chunk("one", 0, 3, true))))
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(
            api = api(transport),
            cache = cache,
            ioDispatcher = Dispatchers.Unconfined,
            scope = scope,
            unpinDispatcher = unpinDispatcher,
        )
        val key = DshToolDetailsKey(session, ref)
        try {
            controller.load(key).join()
            controller.release(key)
            controller.load(key).join()
            // The leave callback is intentionally delivered after the same page is displayed by
            // a new generation. Its revision must make this delayed unpin a no-op.
            unpinDispatcher.runAll()

            cache.writePage(key, page("two", 3, 9, hasMore = true, nextOffset = 6))
            cache.writePage(key, page("tri", 6, 9, hasMore = false, nextOffset = 9))

            assertEquals("one", cache.readPage(key, 0)?.text)
            assertNull(cache.readPage(key, 3))
        } finally {
            controller.close()
            unpinDispatcher.runAll()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun closeEventuallyUnpinsDisplayedPageForEviction() = runBlocking {
        val root = tempRoot()
        val unpinDispatcher = QueuedDispatcher()
        val cache = cache(root, maxBytes = 1_000)
        val transport = QueueHttpTransport(listOf(HttpTransportResponse(200, chunk("one", 0, 3, true))))
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(
            api = api(transport),
            cache = cache,
            ioDispatcher = Dispatchers.Unconfined,
            scope = scope,
            unpinDispatcher = unpinDispatcher,
        )
        val key = DshToolDetailsKey(session, ref)
        try {
            controller.load(key).join()
            controller.close()
            unpinDispatcher.runAll()

            cache.writePage(key, page("two", 3, 9, hasMore = true, nextOffset = 6))
            cache.writePage(key, page("tri", 6, 9, hasMore = false, nextOffset = 9))

            assertNull(cache.readPage(key, 0))
            assertEquals("tri", cache.readPage(key, 6)?.text)
        } finally {
            unpinDispatcher.runAll()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun retryTargetsFailedPageAndDoesNotDiscardDownloadedPages() = runBlocking<Unit> {
        val root = tempRoot()
        val cache = cache(root)
        val transport = QueueHttpTransport(
            listOf(
                HttpTransportResponse(200, chunk("part", 0, 4, false)),
                HttpTransportResponse(503, "temporary"),
                HttpTransportResponse(200, chunk("rest", 4, 8, true)),
            ),
        )
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val controller = DshToolDetailsController(api(transport), cache, Dispatchers.Unconfined, scope)
        val key = DshToolDetailsKey(session, ref)
        try {
            controller.load(key).join()
            controller.loadMore(key)?.join()
            val failure = controller.states.value[key] as DshToolDetailsLoadState.Failed
            assertEquals(4, failure.requestedOffset)
            assertEquals("part", cache.read(key))
            controller.retry(key).join()
            val ready = controller.states.value[key] as DshToolDetailsLoadState.Ready
            assertEquals("rest", ready.text)
            assertEquals(4, ready.offset)
            assertEquals(3, transport.paths.size)
            assertTrue(transport.paths.last().contains("offset=4"))
        } finally {
            controller.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun compatibilityReadJoinsAvailableTailPageWhenMoreIsStillAvailable() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        try {
            cache(root).writePage(
                key,
                page("tail", offset = 4, total = 8, hasMore = true, nextOffset = 8),
            )

            assertEquals("tail", cache(root).read(key))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun diskLruEvictsOnlyUnpinnedToolPagesWithinInjectedBudget() {
        val root = tempRoot()
        // Three-byte plaintext pages occupy 41 encrypted bytes with the test AES-GCM codec;
        // leave room for exactly two pages plus both encrypted metadata layers and verify the
        // quota against every tool-detail file below.
        val cache = cache(root, maxBytes = 1_000)
        val key = DshToolDetailsKey(session, ref)
        val keepReference = blobStore(root).write(
            host.value,
            "body-cache",
            "keep-me".toByteArray(Charsets.UTF_8),
        )
        try {
            cache.writePage(key, page("one", 0, 12, hasMore = true, nextOffset = 3))
            cache.pin(key, 0)
            cache.writePage(key, page("two", 3, 12, hasMore = true, nextOffset = 6))
            cache.writePage(key, page("tri", 6, 12, hasMore = true, nextOffset = 9))

            assertTrue(encryptedToolCacheBytes(root) <= cache.maxBytes)
            assertEquals("one", cache.readPage(key, 0)?.text)
            assertNull(cache.readPage(key, 3))
            assertEquals("tri", cache.readPage(key, 6)?.text)
            assertEquals("keep-me", blobStore(root).read(host.value, keepReference)?.toString(Charsets.UTF_8))

            cache.unpin(key, 0)
            cache.writePage(key, page("fou", 9, 12, hasMore = false, nextOffset = 12))
            assertTrue(encryptedToolCacheBytes(root) <= cache.maxBytes)
            assertNull(cache.readPage(key, 0))
            assertEquals("fou", cache.readPage(key, 9)?.text)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fullPinnedCapacityRejectsNewPageWithoutEvictingDisplayedPage() {
        val root = tempRoot()
        // One maximum-sized page fits with both encrypted manifests; two pages exceed this budget.
        val cache = cache(root, maxBytes = 100_000)
        val key = DshToolDetailsKey(session, ref)
        val first = "x".repeat(64 * 1024)
        val second = "y".repeat(64 * 1024)
        try {
            cache.writePage(
                key,
                page(first, offset = 0, total = 128 * 1024, hasMore = true, nextOffset = 64 * 1024),
                pinned = true,
            )
            cache.writePage(
                key,
                page(second, offset = 64 * 1024, total = 128 * 1024, hasMore = false, nextOffset = 128 * 1024),
                pinned = true,
            )

            assertEquals(first, cache.readPage(key, 0)?.text)
            assertNull(cache.readPage(key, 64 * 1024))
            assertTrue(encryptedToolCacheBytes(root) <= cache.maxBytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptLruManifestIsReconciledWithoutDeletingToolPage() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        try {
            cache(root).writePage(key, page("cached", 0, 6, hasMore = false, nextOffset = 6))
            val index = root.walkTopDown().first { it.isFile && it.name == "tool-detail-cache-manifest-lru.bin" }
            index.writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            val reopened = cache(root)
            assertEquals("cached", reopened.readPage(key, 0)?.text)
            assertTrue(index.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingGlobalIndexKeepsUnderBudgetPageReadableAndReindexesOnHit() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        try {
            cache(root).writePage(key, page("legacy", 0, 6, hasMore = false, nextOffset = 6))
            root.walkTopDown().first { it.isFile && it.name == "tool-detail-cache-manifest-lru.bin" }.delete()

            val reopened = cache(root)
            assertEquals("legacy", reopened.readPage(key, 0)?.text)
            assertTrue(root.walkTopDown().any { it.isFile && it.name == "tool-detail-cache-manifest-lru.bin" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun orphanedToolFilesAreReclaimedWithoutDeletingOtherCacheNamespaces() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        val otherReference = blobStore(root).write(
            host.value,
            "attachment-cache",
            "keep".toByteArray(Charsets.UTF_8),
        )
        try {
            val writer = cache(root, maxBytes = Long.MAX_VALUE)
            writer.writePage(
                key,
                page("x".repeat(64 * 1024), 0, 128 * 1024, hasMore = true, nextOffset = 64 * 1024),
            )
            writer.writePage(
                key,
                page("y".repeat(64 * 1024), 64 * 1024, 128 * 1024, hasMore = false, nextOffset = 128 * 1024),
            )
            root.walkTopDown().first { it.isFile && it.name == "tool-detail-cache-manifest-lru.bin" }.delete()

            val reopened = cache(root, maxBytes = 100_000)
            reopened.readPage(key, 0)
            assertTrue(encryptedToolCacheBytes(root) <= reopened.maxBytes)
            assertEquals("keep", blobStore(root).read(host.value, otherReference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingPerKeyManifestIsRebuiltFromAtomicLruRecord() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        try {
            cache(root).writePage(key, page("recovered", 0, 9, hasMore = false, nextOffset = 9))
            root.walkTopDown()
                .first { it.isFile && it.name.startsWith("tool-detail-manifest-") }
                .delete()

            val reopened = cache(root)
            assertEquals("recovered", reopened.readPage(key, 0)?.text)
            assertTrue(root.walkTopDown().any { it.isFile && it.name.startsWith("tool-detail-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingHistoryEpochInLruRecordStillRebuildsLegacyPageAfterReopen() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        try {
            cache(root).writePage(key, page("missing-epoch", 0, 13, hasMore = false, nextOffset = 13))
            rewriteLruEntry(root) { it.remove("historyEpoch") }
            root.walkTopDown()
                .first { it.isFile && it.name.startsWith("tool-detail-manifest-") }
                .delete()

            val reopened = cache(root)
            assertEquals("missing-epoch", reopened.readPage(key, 0)?.text)
            assertTrue(root.walkTopDown().any { it.isFile && it.name.startsWith("tool-detail-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun nonLegacyHistoryEpochRoundTripRebuildsPageWithoutCrossEpochRead() {
        val root = tempRoot()
        val epochRef = DshDetailsRef(ref.seq, ref.version, ref.field, "epoch-a")
        val key = DshToolDetailsKey(session, epochRef)
        val epochPage = DshSessionSyncV3DetailChunk(
            sessionId = session.sessionId,
            ref = epochRef,
            offset = 0,
            limit = 64 * 1024,
            text = "epoch-body",
            totalBytes = 10,
            nextOffset = 10,
            hasMore = false,
        )
        try {
            cache(root).writePage(key, epochPage)
            root.walkTopDown()
                .first { it.isFile && it.name.startsWith("tool-detail-manifest-") }
                .delete()

            val reopened = cache(root)
            assertEquals("epoch-body", reopened.readPage(key, 0)?.text)
            assertNull(reopened.readPage(DshToolDetailsKey(session, DshDetailsRef(ref.seq, ref.version, ref.field, "epoch-b")), 0))
            assertTrue(root.walkTopDown().any { it.isFile && it.name.startsWith("tool-detail-manifest-") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptToolPageIsDroppedWithoutTouchingOtherCacheNamespaces() {
        val root = tempRoot()
        val key = DshToolDetailsKey(session, ref)
        val blobStore = blobStore(root)
        val otherReference = blobStore.write(host.value, "attachment-cache", "keep".toByteArray(Charsets.UTF_8))
        try {
            cache(root).writePage(key, page("corrupt-me", 0, 10, hasMore = false, nextOffset = 10))
            root.walkTopDown()
                .first { it.isFile && it.name.startsWith("tool-detail-page-") }
                .writeBytes(byteArrayOf(0x01, 0x02, 0x03))

            assertNull(cache(root).readPage(key, 0))
            assertEquals("keep", blobStore.read(host.value, otherReference)?.toString(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun api(transport: HttpTransport): DshMobileApiClient = DshMobileApiClient(host, transport, EmptySseTransport, Dispatchers.Unconfined)

    private fun cache(root: File, maxBytes: Long = DSH_TOOL_DETAILS_CACHE_MAX_BYTES): DshToolDetailsCache = DshToolDetailsCache(
        DshEncryptedBlobStore(
            root,
            AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")),
        ),
        maxBytes,
    )

    private fun blobStore(root: File): DshEncryptedBlobStore = DshEncryptedBlobStore(
        root,
        AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")),
    )

    private fun rewriteLruEntry(root: File, rewrite: (org.json.JSONObject) -> Unit) {
        val blobs = blobStore(root)
        val bytes = checkNotNull(blobs.readNamed("__dsh_tool_details_lru__", "tool-detail-cache-manifest", "lru"))
        try {
            val document = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
            rewrite(document.getJSONArray("entries").getJSONObject(0))
            val plaintext = document.toString().toByteArray(Charsets.UTF_8)
            try {
                blobs.writeNamed("__dsh_tool_details_lru__", "tool-detail-cache-manifest", "lru", plaintext)
            } finally {
                plaintext.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun page(text: String, offset: Int, total: Int, hasMore: Boolean, nextOffset: Int): DshSessionSyncV3DetailChunk = DshSessionSyncV3DetailChunk(
        sessionId = session.sessionId,
        ref = ref,
        offset = offset,
        limit = 64 * 1024,
        text = text,
        totalBytes = total,
        nextOffset = nextOffset,
        hasMore = hasMore,
    )

    private fun chunk(text: String, offset: Int, next: Int, done: Boolean): String = """{"sessionId":"s-1","seq":5,"version":1,"field":"tool.result","contentType":"text/plain","offset":$offset,"nextOffset":$next,"totalBytes":8,"done":$done,"text":"$text"}"""

    private fun tempRoot(): File = createTempDirectory("dsh-v3-detail-").toFile().also { it.deleteOnExit() }

    private fun encryptedToolCacheBytes(root: File): Long = root.walkTopDown()
        .filter { it.isFile && it.name.startsWith("tool-detail") }
        .sumOf(File::length)

    private class QueueHttpTransport(private val responses: List<HttpTransportResponse>) : HttpTransport {
        val paths = mutableListOf<String>()
        private var index = 0

        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse {
            paths += path
            return responses[index++]
        }

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse = responses[index++]
    }

    private class QueuedDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private object NeverHttpTransport : HttpTransport {
        override suspend fun get(path: String, headers: Map<String, String>): HttpTransportResponse = awaitCancellation()

        override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpTransportResponse = HttpTransportResponse(500, "not called")
    }

    private object EmptySseTransport : SseTransport {
        override fun open(path: String, headers: Map<String, String>): Flow<String> = flowOf()
    }
}
