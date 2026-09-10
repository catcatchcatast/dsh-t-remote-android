/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.CachedTextBodyUnavailableException
import com.dsh.t.remote.data.DshTextBodyLoadResult
import com.dsh.t.remote.data.DshTextBodyStore
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk

/** Repairs only the requested immutable body, never a whole session or its sequence cursor. */
internal suspend fun readCachedBodyChunk(
    store: DshTextBodyStore,
    session: DshSessionRef,
    body: DshCachedTextBody,
    index: Int,
    fetch: suspend (DshSessionRef, DshDetailsRef, Int, Int) -> DshApiResult<DshSessionSyncV3DetailChunk>,
): String {
    try {
        return store.readChunk(session, body, index)
    } catch (_: CachedTextBodyUnavailableException) {
        // Missing/corrupt cache is recoverable. Cancellation and invalid caller indices propagate.
    }
    suspend fun page(offset: Int): DshSessionSyncV3DetailChunk = when (val result = fetch(session, body.ref, offset, 64 * 1024)) {
        is DshApiResult.Success -> result.value
        is DshApiResult.Failure -> throw MobileSyncReadException(result.error)
    }
    return when (val restored = store.loadOrStore(session, body.ref, { page(0) }, ::page)) {
        is DshTextBodyLoadResult.Cached -> {
            check(restored.body == body) { "cached body page layout changed" }
            store.readChunk(session, restored.body, index)
        }

        is DshTextBodyLoadResult.Inline -> {
            check(index == 0 && body.chunkCount == 1) { "cached body page layout changed" }
            val cached = store.store(
                session,
                body.ref,
                DshSessionSyncV3DetailChunk(
                    sessionId = session.sessionId,
                    ref = body.ref,
                    offset = 0,
                    limit = 64 * 1024,
                    text = restored.text,
                    totalBytes = restored.text.toByteArray(Charsets.UTF_8).size,
                    hasMore = false,
                ),
            ) { error("complete inline body has no next page") }
            check(cached == body) { "cached body metadata changed" }
            store.readChunk(session, cached, index)
        }
    }
}
