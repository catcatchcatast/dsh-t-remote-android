package com.dsh.t.remote.runtime

import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.model.HostRpcRef
import org.connectbot.service.DisconnectReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostReconnectGenerationGateTest {
    @Test
    fun concurrentFailuresForOneHostGenerationScheduleOnlyOneReconnect() {
        val gate = HostReconnectGenerationGate()
        val host = HostId("laptop")

        val first = gate.tryAcquire(host, generation = 7)

        assertNotNull(first)
        assertNull(gate.tryAcquire(host, generation = 7))
        assertNull(gate.tryAcquire(host, generation = 8))

        gate.release(first!!)
        assertNotNull(gate.tryAcquire(host, generation = 7))
    }

    @Test
    fun completingAnObsoleteTicketCannotClearItsReplacement() {
        val gate = HostReconnectGenerationGate()
        val host = HostId("laptop")
        val obsolete = gate.tryAcquire(host, generation = 7)!!

        gate.clear(host)
        val replacement = gate.tryAcquire(host, generation = 7)!!
        gate.release(obsolete)

        assertNull(gate.tryAcquire(host, generation = 7))
        gate.release(replacement)
        assertNotNull(gate.tryAcquire(host, generation = 7))
    }

    @Test
    fun staleHostFailureDoesNotEndTheNewSshAttempt() {
        assertNull(
            SshAttemptWaitPolicy.failureReason(
                disconnected = false,
                reason = DisconnectReason.IO_ERROR,
            ),
        )
        assertEquals(
            DisconnectReason.IO_ERROR,
            SshAttemptWaitPolicy.failureReason(
                disconnected = true,
                reason = DisconnectReason.IO_ERROR,
            ),
        )
    }

    @Test
    fun reconnectDropsMissedResolvedInteractionBeforeMuxReplay() {
        val host = HostId("ubuntu")
        val stale = NativeHostRuntimeSnapshot(
            hostId = host,
            phase = HostConnectionPhase.ONLINE,
            generation = 4,
            pending = listOf(
                PendingInteraction(
                    ref = HostRpcRef(host, "question-rpc"),
                    session = DshSessionRef(host, "session"),
                    kind = PendingInteractionKind.QUESTION,
                    title = "Question",
                    detail = null,
                    payloadJson = "{}",
                ),
            ),
        )

        val reconnecting = stale.beginConnection(generation = 5)

        assertEquals(HostConnectionPhase.CONNECTING, reconnecting.phase)
        assertEquals(5, reconnecting.generation)
        assertTrue(reconnecting.pending.isEmpty())
    }
}
