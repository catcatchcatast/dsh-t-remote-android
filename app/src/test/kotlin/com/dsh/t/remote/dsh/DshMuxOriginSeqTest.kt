/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.dsh


import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies optional durable origins on v2 mux control frames.
 * ; history:
 */
@RunWith(RobolectricTestRunner::class)
class DshMuxOriginSeqTest {
    @Test
    fun requestedControls_keepExplicitOriginAndDoNotInferWatermark() = runBlocking {
        val approval = parse(
            """{"type":"server-request","rpcId":"a-1","method":"approval/requested","payload":{"sessionId":"s","approvalId":"p","toolName":"shell","originSeq":37}}""",
        ) as DshMuxEvent.ApprovalRequested
        val question = parse(
            """{"type":"server-request","rpcId":"q-1","method":"question/requested","payload":{"sessionId":"s","questions":[],"originSeq":null}}""",
        ) as DshMuxEvent.QuestionRequested
        val legacy = parse(
            """{"type":"server-request","rpcId":"a-2","method":"approval/requested","payload":{"sessionId":"s","approvalId":"p2","toolName":"shell"}}""",
        ) as DshMuxEvent.ApprovalRequested

        assertEquals(37L, approval.originSeq)
        assertNull(question.originSeq)
        assertNull(legacy.originSeq)
    }

    @Test
    fun malformedNegativeOriginIsTreatedAsAbsent() = runBlocking {
        val event = parse(
            """{"type":"server-request","rpcId":"a-3","method":"approval/requested","payload":{"sessionId":"s","approvalId":"p3","toolName":"shell","originSeq":-1}}""",
        ) as DshMuxEvent.ApprovalRequested

        assertNull(event.originSeq)
    }

    private suspend fun parse(json: String): DshMuxEvent? = DshSseParser.parse(flowOf("data: $json\n\n")).toList().single().let(DshMuxEventParser::parse)
}
