/*
 * DSH T-remote: encrypted, bounded text-body cache.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.data


import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.HashMap

/**
 * Persists one detail body as independently encrypted, UTF-8-safe chunks. The manifest is published only
 * after every chunk has been written; a failed refill therefore leaves the previous complete
 * manifest (if any) untouched and never exposes a partial body.
 */
sealed interface DshTextBodyLoadResult {
    data class Cached(val body: DshCachedTextBody) : DshTextBodyLoadResult

    data class Inline(val text: String) : DshTextBodyLoadResult
}

sealed interface DshLocalBodyVerificationResult {
    val verifiedChunkCount: Int
    val verifiedBytes: Int

    data class Complete(
        override val verifiedChunkCount: Int,
        override val verifiedBytes: Int,
    ) : DshLocalBodyVerificationResult

    data class Incomplete(
        override val verifiedChunkCount: Int,
        override val verifiedBytes: Int,
    ) : DshLocalBodyVerificationResult
}

class CachedTextBodyUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class DshTextBodyStore(
    private val blobs: DshEncryptedBlobStore,
) {
    private data class BodyKey(
        val session: DshSessionRef,
        val ref: DshDetailsRef,
    )

    private class ActiveKey(val key: BodyKey) {
        val mutex = Mutex()
        var users: Int = 0
    }

    private data class ManifestRecord(
        val body: DshCachedTextBody,
        val chunkReferences: List<String>,
    )

    private data class StoredBody(
        val body: DshCachedTextBody,
        val chunkReferences: List<String>,
    )

    private val activeKeys = HashMap<BodyKey, ActiveKey>()
    private val activeKeysMonitor = Any()

    /** Returns a complete local body or performs one serialized fetch for this exact ref. */
    suspend fun loadOrStore(
        session: DshSessionRef,
        ref: DshDetailsRef,
        loadFirst: suspend () -> DshSessionSyncV3DetailChunk,
        loadNext: suspend (offset: Int) -> DshSessionSyncV3DetailChunk,
    ): DshTextBodyLoadResult = withKeyLock(BodyKey(session, ref)) {
        completeManifest(session, ref)?.let { return@withKeyLock DshTextBodyLoadResult.Cached(it.body) }
        val previous = readManifestRecord(session, ref)
        val first = loadFirst()
        val firstByteCount = validatePage(
            session = session,
            ref = ref,
            page = first,
            expectedOffset = 0,
            accumulatedBytes = 0,
            declaredTotal = null,
        )
        if (!first.hasMore) {
            first.nextOffset?.let { next ->
                require(next == firstByteCount) {
                    "detail final nextOffset mismatch"
                }
            }
            first.totalBytes?.let { total ->
                require(total == firstByteCount) {
                    "detail totalBytes mismatch"
                }
            }
            if (previous != null) {
                invalidateManifest(session, ref, previous)
            }
            return@withKeyLock DshTextBodyLoadResult.Inline(first.text)
        }
        val stored = storeUnlocked(session, ref, first, loadNext)
        cleanupPrevious(session, previous, stored.chunkReferences)
        DshTextBodyLoadResult.Cached(stored.body)
    }

    /** Downloads and stores a complete body without ever concatenating its pages in memory. */
    suspend fun store(
        session: DshSessionRef,
        ref: DshDetailsRef,
        first: DshSessionSyncV3DetailChunk,
        loadNext: suspend (offset: Int) -> DshSessionSyncV3DetailChunk,
    ): DshCachedTextBody = withKeyLock(BodyKey(session, ref)) {
        val previous = readManifestRecord(session, ref)
        val stored = storeUnlocked(session, ref, first, loadNext)
        cleanupPrevious(session, previous, stored.chunkReferences)
        stored.body
    }

    private suspend fun storeUnlocked(
        session: DshSessionRef,
        ref: DshDetailsRef,
        first: DshSessionSyncV3DetailChunk,
        loadNext: suspend (offset: Int) -> DshSessionSyncV3DetailChunk,
    ): StoredBody {
        var page = first
        var expectedOffset = 0
        var totalBytes = 0L
        var declaredTotal: Int? = null
        val chunkReferences = ArrayList<String>()
        val chunkWriter = Utf8ChunkWriter { plaintext ->
            chunkReferences += blobs.write(
                hostId = session.hostId.value,
                kind = CHUNK_KIND,
                plaintext = plaintext,
            )
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val pageByteCount = validatePage(
                    session = session,
                    ref = ref,
                    page = page,
                    expectedOffset = expectedOffset,
                    accumulatedBytes = totalBytes,
                    declaredTotal = declaredTotal,
                )
                page.totalBytes?.let { declared ->
                    declaredTotal = declaredTotal?.also { require(it == declared) { "detail totalBytes changed" } } ?: declared
                }
                val nextTotal = totalBytes + pageByteCount
                require(nextTotal <= Int.MAX_VALUE) { "detail body exceeds supported byte count" }
                chunkWriter.append(page.text)
                totalBytes = nextTotal

                if (!page.hasMore) {
                    page.nextOffset?.let { next ->
                        require(next == nextTotal.toInt()) { "detail final nextOffset mismatch" }
                    }
                    declaredTotal?.let { total ->
                        require(total == nextTotal.toInt()) { "detail totalBytes mismatch" }
                    }
                    break
                }

                val nextOffset = page.nextOffset
                    ?: error("detail page with hasMore has no nextOffset")
                require(nextOffset == nextTotal.toInt()) { "detail nextOffset is not UTF-8 contiguous" }
                expectedOffset = nextOffset
                page = loadNext(nextOffset)
            }

            chunkWriter.finish()
            require(chunkWriter.byteCount == totalBytes) {
                "local UTF-8 chunk byte count mismatch"
            }
            val body = DshCachedTextBody(
                ref = ref,
                chunkCount = chunkWriter.chunkCount,
                totalBytes = totalBytes.toInt(),
            )
            currentCoroutineContext().ensureActive()
            val manifest = body.toJson()
                .put("format", MANIFEST_FORMAT)
                .put("complete", true)
                .put("chunks", JSONArray(chunkReferences))
            val stored = StoredBody(body, chunkReferences.toList())
            // writeNamed uses a temporary encrypted file and stable key; publishing is the only step
            // that makes all immutable chunks visible to readChunk.
            blobs.writeNamed(
                hostId = session.hostId.value,
                kind = MANIFEST_KIND,
                name = stableName(session, ref),
                plaintext = manifest.toString().toByteArray(Charsets.UTF_8),
            )
            return stored
        } catch (error: Throwable) {
            // Only this attempt's immutable references are removed; a previous complete manifest
            // still points at its own references and is never rewritten on a failed refill.
            chunkReferences.forEach { reference ->
                runCatching { blobs.delete(session.hostId.value, reference) }
            }
            throw error
        } finally {
            chunkWriter.clear()
        }
    }

    /** Decrypts only the requested local chunk after validating the complete manifest. */
    suspend fun readChunk(session: DshSessionRef, body: DshCachedTextBody, index: Int): String {
        require(index in 0 until body.chunkCount) { "cached text chunk index out of range" }
        return withKeyLock(BodyKey(session, body.ref)) {
            val manifest = readManifestRecord(session, body.ref)
            if (manifest == null) {
                invalidateManifest(session, body.ref, manifest)
                throw CachedTextBodyUnavailableException(
                    "cached text body manifest is missing",
                )
            }
            if (manifest.body != body) {
                // A reader retaining older metadata must not invalidate a newer complete body.
                throw CachedTextBodyUnavailableException("cached text body manifest is mismatched")
            }
            val reference = manifest.chunkReferences.getOrNull(index)
                ?: run {
                    invalidateManifest(session, body.ref, manifest)
                    throw CachedTextBodyUnavailableException(
                        "cached text chunk reference is missing",
                    )
                }
            try {
                readAndValidateChunk(session, reference)
            } catch (error: Exception) {
                invalidateManifest(session, body.ref, manifest)
                if (error is CachedTextBodyUnavailableException) {
                    throw error
                }
                throw CachedTextBodyUnavailableException(
                    "cached text chunk is corrupted or unavailable",
                    error,
                )
            }
        }
    }

    /**
     * Verifies every chunk of one body using only its local encrypted manifest and payloads.
     * The manifest is parsed once; each decoded chunk is discarded before the next one starts.
     * Missing or damaged local data returns [DshLocalBodyVerificationResult.Incomplete] and keeps
     * the existing damaged-body invalidation semantics. No remote loader is available here.
     */
    suspend fun verifyLocalBody(
        session: DshSessionRef,
        body: DshCachedTextBody,
    ): DshLocalBodyVerificationResult = withKeyLock(BodyKey(session, body.ref)) {
        currentCoroutineContext().ensureActive()
        val manifest = readManifestRecord(session, body.ref)
        currentCoroutineContext().ensureActive()
        if (manifest == null) {
            invalidateManifest(session, body.ref, null)
            return@withKeyLock DshLocalBodyVerificationResult.Incomplete(0, 0)
        }
        // A newer complete body may legitimately replace the metadata retained by this reader;
        // match readChunk by leaving that replacement untouched.
        if (manifest.body != body) {
            return@withKeyLock DshLocalBodyVerificationResult.Incomplete(0, 0)
        }

        var verifiedChunkCount = 0
        var verifiedBytes = 0L
        try {
            for (reference in manifest.chunkReferences) {
                currentCoroutineContext().ensureActive()
                val chunkBytes = utf8ByteCount(readAndValidateChunk(session, reference))
                val nextBytes = verifiedBytes + chunkBytes.toLong()
                require(nextBytes <= body.totalBytes.toLong()) {
                    "cached text body exceeds declared byte count"
                }
                verifiedBytes = nextBytes
                verifiedChunkCount++
                currentCoroutineContext().ensureActive()
            }
            require(verifiedChunkCount == body.chunkCount) {
                "cached text body chunk count changed"
            }
            require(verifiedBytes == body.totalBytes.toLong()) {
                "cached text body byte count changed"
            }
            DshLocalBodyVerificationResult.Complete(
                verifiedChunkCount = verifiedChunkCount,
                verifiedBytes = verifiedBytes.toInt(),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalidateManifest(session, body.ref, manifest)
            DshLocalBodyVerificationResult.Incomplete(
                verifiedChunkCount = verifiedChunkCount,
                verifiedBytes = verifiedBytes.toInt(),
            )
        }
    }

    private fun readAndValidateChunk(session: DshSessionRef, reference: String): String {
        val encryptedText = when (
            val result = blobs.readBounded(
                hostId = session.hostId.value,
                reference = reference,
                maxEncryptedBytes = MAX_CHUNK_BYTES.toLong() + ENCRYPTED_BLOB_OVERHEAD_BYTES,
            )
        ) {
            is DshBoundedBlobRead.Value -> result.bytes

            is DshBoundedBlobRead.TooLarge -> throw CachedTextBodyUnavailableException(
                "cached text chunk exceeds bounded encrypted size",
            )

            DshBoundedBlobRead.MissingOrUnreadable -> throw CachedTextBodyUnavailableException(
                "cached text chunk is missing or unreadable",
            )
        }
        return decodeUtf8(encryptedText).also {
            require(it.toByteArray(Charsets.UTF_8).size <= MAX_CHUNK_BYTES) {
                "cached text chunk exceeds 64 KiB"
            }
        }
    }

    /** Counts UTF-8 bytes without allocating a page-sized byte array. */
    private fun utf8ByteCount(value: String): Int {
        var total = 0L
        var index = 0
        while (index < value.length) {
            val first = value[index]
            val width = when {
                first <= '\u007F' -> 1

                first <= '\u07FF' -> 2

                first in '\uD800'..'\uDBFF' -> {
                    require(index + 1 < value.length && value[index + 1] in '\uDC00'..'\uDFFF') {
                        "detail response contains an unpaired UTF-16 surrogate"
                    }
                    index++
                    4
                }

                first in '\uDC00'..'\uDFFF' -> {
                    error("detail response contains an unpaired UTF-16 surrogate")
                }

                else -> 3
            }
            total += width
            require(total <= Int.MAX_VALUE) { "detail body exceeds supported byte count" }
            index++
        }
        return total.toInt()
    }

    /** Writes deterministic 64 KiB UTF-8 chunks independent of remote page boundaries. */
    private class Utf8ChunkWriter(
        private val emit: (ByteArray) -> Unit,
    ) {
        private val buffer = ByteArray(MAX_CHUNK_BYTES)
        private var size = 0

        var byteCount: Long = 0
            private set
        var chunkCount: Int = 0
            private set

        fun append(value: String) {
            var index = 0
            while (index < value.length) {
                val first = value[index]
                val codePoint: Int
                if (first in '\uD800'..'\uDBFF') {
                    require(index + 1 < value.length && value[index + 1] in '\uDC00'..'\uDFFF') {
                        "detail response contains an unpaired UTF-16 surrogate"
                    }
                    codePoint = Character.toCodePoint(first, value[index + 1])
                    index += 2
                } else {
                    require(first !in '\uDC00'..'\uDFFF') {
                        "detail response contains an unpaired UTF-16 surrogate"
                    }
                    codePoint = first.code
                    index++
                }
                appendCodePoint(codePoint)
            }
        }

        fun finish() {
            if (size > 0) {
                flush()
            } else if (chunkCount == 0) {
                val empty = ByteArray(0)
                try {
                    emit(empty)
                    chunkCount++
                } finally {
                    empty.fill(0)
                }
            }
        }

        private fun appendCodePoint(codePoint: Int) {
            val width = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            require(byteCount <= Int.MAX_VALUE.toLong() - width) {
                "detail body exceeds supported byte count"
            }
            if (size + width > buffer.size) {
                flush()
            }
            when (width) {
                1 -> buffer[size++] = codePoint.toByte()

                2 -> {
                    buffer[size++] = (0xC0 or (codePoint shr 6)).toByte()
                    buffer[size++] = (0x80 or (codePoint and 0x3F)).toByte()
                }

                3 -> {
                    buffer[size++] = (0xE0 or (codePoint shr 12)).toByte()
                    buffer[size++] = (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                    buffer[size++] = (0x80 or (codePoint and 0x3F)).toByte()
                }

                else -> {
                    buffer[size++] = (0xF0 or (codePoint shr 18)).toByte()
                    buffer[size++] = (0x80 or ((codePoint shr 12) and 0x3F)).toByte()
                    buffer[size++] = (0x80 or ((codePoint shr 6) and 0x3F)).toByte()
                    buffer[size++] = (0x80 or (codePoint and 0x3F)).toByte()
                }
            }
            byteCount += width
        }

        private fun flush() {
            if (size == 0) return
            val full = size == buffer.size
            val plaintext = if (full) buffer else buffer.copyOf(size)
            try {
                emit(plaintext)
                chunkCount++
            } finally {
                if (!full) plaintext.fill(0)
                clear()
            }
        }

        fun clear() {
            buffer.fill(0)
            size = 0
        }
    }

    private fun validatePage(
        session: DshSessionRef,
        ref: DshDetailsRef,
        page: DshSessionSyncV3DetailChunk,
        expectedOffset: Int,
        accumulatedBytes: Long,
        declaredTotal: Int?,
    ): Int {
        require(page.sessionId == session.sessionId) { "detail response session mismatch" }
        require(page.ref == ref) { "detail response reference mismatch" }
        require(page.offset == expectedOffset) { "detail response offset mismatch" }
        val textBytes = utf8ByteCount(page.text)
        require(textBytes <= MAX_CHUNK_BYTES) { "detail response exceeds 64 KiB" }
        require(page.offset.toLong() == accumulatedBytes) {
            "detail response UTF-8 offset mismatch"
        }
        page.nextOffset?.let { next ->
            require(next.toLong() == page.offset.toLong() + textBytes) { "detail response nextOffset mismatch" }
        }
        page.totalBytes?.let { total ->
            require(total >= 0) { "detail response totalBytes is negative" }
            require(total >= accumulatedBytes + textBytes) { "detail response totalBytes is too small" }
            declaredTotal?.let { require(it == total) { "detail totalBytes changed" } }
        }
        if (page.hasMore) {
            require(textBytes > 0) { "detail page with hasMore is empty" }
            require(page.nextOffset != null) { "detail page with hasMore has no nextOffset" }
        }
        return textBytes
    }

    private fun completeManifest(
        session: DshSessionRef,
        ref: DshDetailsRef,
    ): ManifestRecord? {
        val manifest = readManifestRecord(session, ref) ?: return null
        return manifest.takeIf { record ->
            record.chunkReferences.all { reference ->
                blobs.contains(session.hostId.value, reference)
            }
        }
    }

    /** Reads and validates metadata only; chunk ciphertext is not touched here. */
    private fun readManifestRecord(
        session: DshSessionRef,
        ref: DshDetailsRef,
    ): ManifestRecord? {
        val bytes = blobs.read(session.hostId.value, manifestReference(session, ref)) ?: return null
        return try {
            val root = JSONObject(decodeUtf8(bytes))
            require(root.opt("format") == MANIFEST_FORMAT) {
                "cached text body manifest format mismatch"
            }
            require(root.opt("complete") == true) {
                "cached text body manifest is incomplete"
            }
            val body = DshCachedTextBody.fromJson(root)
                ?: error("cached text body manifest metadata is malformed")
            require(body.ref == ref) { "cached text body manifest reference mismatch" }
            val chunks = root.optJSONArray("chunks")
                ?: error("cached text body manifest has no chunks")
            require(chunks.length() == body.chunkCount) {
                "cached text body manifest chunk count mismatch"
            }
            val references = buildList {
                for (index in 0 until chunks.length()) {
                    val reference = chunks.opt(index) as? String
                        ?: error("cached text body manifest chunk reference is malformed")
                    val prefix = "dsh/v1/${encodeHost(session.hostId.value)}/$CHUNK_KIND-"
                    require(reference.startsWith(prefix) && reference.removePrefix(prefix).matches(CHUNK_FILE_SUFFIX)) {
                        "cached text body manifest chunk reference is outside its scope"
                    }
                    add(reference)
                }
            }
            require(references.distinct().size == references.size) {
                "cached text body manifest contains duplicate chunks"
            }
            ManifestRecord(body, references)
        } catch (_: Exception) {
            null
        }
    }

    private fun invalidateManifest(
        session: DshSessionRef,
        ref: DshDetailsRef,
        manifest: ManifestRecord?,
    ) {
        manifest?.chunkReferences?.forEach { reference ->
            runCatching { blobs.delete(session.hostId.value, reference) }
        }
        runCatching { blobs.delete(session.hostId.value, manifestReference(session, ref)) }
    }

    private fun cleanupPrevious(
        session: DshSessionRef,
        previous: ManifestRecord?,
        retainedReferences: List<String>,
    ) {
        previous?.chunkReferences
            ?.filterNot { it in retainedReferences }
            ?.forEach { reference ->
                runCatching { blobs.delete(session.hostId.value, reference) }
            }
    }

    private fun retainKey(key: BodyKey): ActiveKey = synchronized(activeKeysMonitor) {
        val active = activeKeys[key] ?: ActiveKey(key).also { activeKeys[key] = it }
        active.users++
        active
    }

    private fun releaseKey(active: ActiveKey) {
        synchronized(activeKeysMonitor) {
            check(active.users > 0) { "cached text body lock reference underflow" }
            active.users--
            if (active.users == 0) {
                activeKeys.remove(active.key, active)
            }
        }
    }

    private suspend fun <T> withKeyLock(
        key: BodyKey,
        block: suspend () -> T,
    ): T {
        val active = retainKey(key)
        try {
            return active.mutex.withLock { block() }
        } finally {
            releaseKey(active)
        }
    }

    private fun manifestReference(session: DshSessionRef, ref: DshDetailsRef): String = "dsh/v1/${encodeHost(session.hostId.value)}/${manifestName(session, ref)}.bin"

    private fun manifestName(session: DshSessionRef, ref: DshDetailsRef): String = "$MANIFEST_KIND-${stableName(session, ref)}"

    private fun stableName(session: DshSessionRef, ref: DshDetailsRef): String {
        val material = buildString {
            append(session.hostId.value).append('\u0000')
            append(session.sessionId).append('\u0000')
            append(ref.seq).append('\u0000')
            append(ref.version).append('\u0000')
            append(ref.field.orEmpty())
            ref.historyEpoch?.let { append('\u0000').append(it) }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun encodeHost(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (error: CharacterCodingException) {
        throw IllegalStateException("cached text chunk is not valid UTF-8", error)
    } finally {
        bytes.fill(0)
    }

    private companion object {
        const val MAX_CHUNK_BYTES = 64 * 1024

        // DSH-BLOB-1 magic (10) + 96-bit GCM IV (12) + 128-bit GCM tag (16).
        const val ENCRYPTED_BLOB_OVERHEAD_BYTES = 10L + 12L + 16L
        const val CHUNK_KIND = "text-body-chunk"
        const val MANIFEST_KIND = "text-body-manifest"
        const val MANIFEST_FORMAT = 1
        val CHUNK_FILE_SUFFIX = Regex("[A-Za-z0-9_-]+\\.bin")
    }
}
