/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.AesGcmSensitiveBlobCodec
import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.data.DshTextBodyStore
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
class DshCachedBodyReaderTest {
    private val session = DshSessionRef(HostId("host-a"), "same-session")
    private val body = DshCachedTextBody(DshDetailsRef(8, 1, "message.content.0"), 1, 6)

    @Test
    fun missingBodyIsRepairedWithoutReloadingHistoryAndSubsequentReadsAreOffline() = runBlocking {
        val root = createTempDirectory("dsh-body-repair-").toFile()
        try {
            val store = DshTextBodyStore(DshEncryptedBlobStore(root, AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32), "AES"))))
            val offsets = mutableListOf<Int>()
            val text = readCachedBodyChunk(store, session, body, 0) { ref, details, offset, limit ->
                assertEquals(session, ref)
                assertEquals(body.ref, details)
                assertEquals(64 * 1024, limit)
                offsets += offset
                DshApiResult.Success(
                    DshSessionSyncV3DetailChunk(
                        sessionId = ref.sessionId,
                        ref = details,
                        offset = offset,
                        limit = limit,
                        text = if (offset == 0) "one" else "two",
                        totalBytes = 6,
                        nextOffset = offset + 3,
                        hasMore = offset == 0,
                    ),
                )
            }
            assertEquals("onetwo", text)
            assertEquals(listOf(0, 3), offsets)
            assertEquals("onetwo", readCachedBodyChunk(store, session, body, 0) { _, _, _, _ -> error("must not use network") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun repairFromSingleRemotePageStillPersistsOfflineBody() = runBlocking {
        val root = createTempDirectory("dsh-body-inline-repair-").toFile()
        try {
            val store = DshTextBodyStore(DshEncryptedBlobStore(root, AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32), "AES"))))
            val text = readCachedBodyChunk(store, session, body, 0) { ref, details, offset, limit ->
                assertEquals(0, offset)
                DshApiResult.Success(DshSessionSyncV3DetailChunk(ref.sessionId, details, 0, limit, "onetwo", totalBytes = 6, hasMore = false))
            }
            assertEquals("onetwo", text)
            assertEquals("onetwo", readCachedBodyChunk(store, session, body, 0) { _, _, _, _ -> error("must remain available offline") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun staleReaderDoesNotDeleteReplacementManifest() = runBlocking {
        val root = createTempDirectory("dsh-body-stale-reader-").toFile()
        try {
            val store = DshTextBodyStore(DshEncryptedBlobStore(root, AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32), "AES"))))
            val first = DshSessionSyncV3DetailChunk(session.sessionId, body.ref, 0, 64 * 1024, "next", totalBytes = 8, nextOffset = 4, hasMore = true)
            val last = DshSessionSyncV3DetailChunk(session.sessionId, body.ref, 4, 64 * 1024, "body", totalBytes = 8, nextOffset = 8, hasMore = false)
            val replacement = store.store(session, body.ref, first) { last }
            assertTrue(runCatching { store.readChunk(session, body, 0) }.isFailure)
            assertEquals("nextbody", store.readChunk(session, replacement, 0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineFailureAndCancellationRemainFailuresAndNeverBecomePreviewText() = runBlocking {
        val root = createTempDirectory("dsh-body-unavailable-").toFile()
        try {
            val store = DshTextBodyStore(DshEncryptedBlobStore(root, AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32), "AES"))))
            val failure = runCatching {
                readCachedBodyChunk(store, session, body, 0) { _, _, _, _ ->
                    DshApiResult.Failure(DshApiError.Transport(message = "fixture host offline"))
                }
            }.exceptionOrNull()
            assertTrue(failure is MobileSyncReadException)
            val cancellation = runCatching {
                readCachedBodyChunk(store, session, body, 0) { _, _, _, _ -> throw CancellationException("fixture cancelled") }
            }.exceptionOrNull()
            assertTrue(cancellation is CancellationException)
            val invalidIndex = runCatching {
                readCachedBodyChunk(store, session, body, 2) { _, _, _, _ -> error("invalid index must not use network") }
            }.exceptionOrNull()
            assertTrue(invalidIndex is IllegalArgumentException)
        } finally {
            root.deleteRecursively()
        }
    }
}
