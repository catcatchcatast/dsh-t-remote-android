/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.runtime


import com.dsh.t.remote.dsh.DshRpcReceipt
import com.dsh.t.remote.dsh.DshMuxEvent
import com.dsh.t.remote.dsh.MobileSyncReadException
import com.dsh.t.remote.model.DshApiError
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRuntimeRegistryTest {
    @Test
    fun mobileV3GlobalControlsHaveExactStableRouting() {
        fun raw(method: String, rpcId: String = "mobile-v3-stream") = DshMuxEvent.Raw(
            rpcId = rpcId,
            method = method,
            payloadJson = "{}",
            rawJson = "{}",
        )

        assertTrue(isMobileV3WorkspaceRefreshControl(raw("workspace-baseline")))
        assertTrue(isMobileV3WorkspaceRefreshControl(raw("workspace-archived")))
        assertTrue(isMobileV3WorkspaceRefreshControl(raw("workspace-update")))
        assertFalse(isMobileV3WorkspaceRefreshControl(raw("baseline-required")))
        assertFalse(isMobileV3WorkspaceRefreshControl(raw("workspace-update", rpcId = "other")))
        assertFalse(isMobileV3WorkspaceRefreshControl(raw("unknown")))

        assertTrue(isMobileV3BaselineRequiredControl(raw("baseline-required")))
        assertFalse(isMobileV3BaselineRequiredControl(raw("baseline-required", rpcId = "other")))
        assertFalse(isMobileV3BaselineRequiredControl(raw("unknown")))
    }

    @Test
    fun healthProbeReasonCodesAreBoundedAndStatusAware() {
        assertEquals("http_404", healthProbeReasonCode(DshApiError.Transport(statusCode = 404, message = "secret")))
        assertEquals("transport", healthProbeReasonCode(DshApiError.Transport(message = "secret")))
        assertEquals("protocol", healthProbeReasonCode(DshApiError.Protocol("secret")))
        assertEquals("rpc", healthProbeReasonCode(DshApiError.Rpc("secret", "message", "details", "body")))
        assertEquals("host_mismatch", healthProbeReasonCode(DshApiError.HostMismatch(HostId("a"), HostId("b"))))
    }

    @Test
    fun canceledSharedHealthProbeBecomesNotCurrentForActiveCaller() = runBlocking {
        val probe = CompletableDeferred<HostHealthProbeResult>()
        probe.cancel()

        assertEquals(HostHealthProbeResult.NotCurrent, awaitHostHealthProbe(probe))
    }

    @Test
    fun canceledHealthProbeDoesNotSwallowCallerCancellation() = runBlocking {
        val probe = CompletableDeferred<HostHealthProbeResult>()
        val started = CompletableDeferred<Unit>()
        val caller = async {
            started.complete(Unit)
            awaitHostHealthProbe(probe)
        }
        started.await()
        caller.cancel()

        try {
            withTimeout(1_000L) { caller.await() }
            throw AssertionError("expected caller cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // The caller's own cancellation must remain observable.
        }
    }

    @Test
    fun streamControlFailuresRemainDistinct() {
        assertEquals(
            "stream_overflow",
            streamFailureReasonCode(MobileSyncReadException(DshApiError.Protocol("stream-overflow"))),
        )
        assertEquals(
            "stream_error",
            streamFailureReasonCode(MobileSyncReadException(DshApiError.Protocol("stream-error"))),
        )
    }

    @Test
    fun streamEpochAndV3CarrierEofFailuresRemainDistinct() {
        assertEquals(
            "stream_history_epoch_unavailable",
            streamFailureReasonCode(
                MobileSyncReadException(DshApiError.Protocol("history-epoch-unavailable")),
            ),
        )
        assertEquals(
            "stream_history_epoch_mismatch",
            streamFailureReasonCode(
                MobileSyncReadException(DshApiError.Protocol("history-epoch-mismatch")),
            ),
        )
        assertEquals(
            "stream_v3_event_eof",
            streamFailureReasonCode(
                MobileSyncReadException(DshApiError.Protocol("event stream ended without control")),
            ),
        )
    }

    @Test
    fun protocolMessageAndResponseBodyNeverBecomeReasonCode() {
        val reasonCode = streamFailureReasonCode(
            MobileSyncReadException(
                DshApiError.Protocol(
                    message = "secret source detail",
                    responseJson = "{\"token\":\"secret-body\"}",
                ),
            ),
        )

        assertEquals("stream_protocol", reasonCode)
    }

    @Test
    fun closedApiErrorTypesUseBoundedTransportCodes() {
        assertEquals(
            "stream_transport",
            streamFailureReasonCode(MobileSyncReadException(DshApiError.Transport(message = "secret path"))),
        )
        assertEquals(
            "stream_rpc",
            streamFailureReasonCode(
                MobileSyncReadException(
                    DshApiError.Rpc(
                        code = "secret-code",
                        message = "secret message",
                        detailsJson = "{\"secret\":true}",
                        responseJson = "{\"secret\":true}",
                    ),
                ),
            ),
        )
        assertEquals(
            "stream_host_mismatch",
            streamFailureReasonCode(
                MobileSyncReadException(
                    DshApiError.HostMismatch(
                        expected = HostId("expected"),
                        actual = HostId("actual"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun refreshFailureIsObservableInsteadOfLookingLikeSuccess() {
        assertEquals(
            HostRefreshResult.FAILED,
            hostRefreshResult(
                DshApiResult.Failure(DshApiError.Transport(statusCode = 503, message = "workspace unavailable")),
                DshApiResult.Success(Unit),
            ),
        )
        assertEquals(
            HostRefreshResult.FAILED,
            hostRefreshResult(
                DshApiResult.Success(Unit),
                DshApiResult.Failure(DshApiError.Transport(statusCode = 503, message = "session unavailable")),
            ),
        )
    }

    @Test
    fun interactionReceiptKeepsUnconfirmedAndInvalidRejectionsDistinct() {
        assertEquals(
            DshApiResult.Success(true),
            interactionResponseResult(DshRpcReceipt(accepted = true)),
        )
        assertEquals(
            DshApiResult.Success(false),
            interactionResponseResult(DshRpcReceipt(accepted = false, reason = "interaction_not_pending")),
        )

        val inFlight = interactionResponseResult(DshRpcReceipt(accepted = false, reason = "response_in_flight"))
        assertTrue(inFlight is DshApiResult.Failure)
        assertEquals(
            "交互响应正在发送，请稍后查看",
            ((inFlight as DshApiResult.Failure).error as DshApiError.Protocol).message,
        )

        val invalid = interactionResponseResult(DshRpcReceipt(accepted = false, reason = "invalid_response"))
        assertTrue(invalid is DshApiResult.Failure)
        assertEquals(
            "交互响应无效",
            ((invalid as DshApiResult.Failure).error as DshApiError.Protocol).message,
        )

        val unconfirmed = interactionResponseResult(
            DshRpcReceipt(accepted = false, reason = "response_not_confirmed"),
        )
        assertTrue(unconfirmed is DshApiResult.Failure)
        assertTrue((unconfirmed as DshApiResult.Failure).error is DshApiError.Transport)

        val unknown = interactionResponseResult(DshRpcReceipt(accepted = false, reason = "future_reason"))
        assertTrue(unknown is DshApiResult.Failure)
        assertTrue((unknown as DshApiResult.Failure).error is DshApiError.Protocol)
    }
}
