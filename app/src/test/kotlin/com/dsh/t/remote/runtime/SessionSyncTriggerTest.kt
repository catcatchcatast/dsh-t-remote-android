package com.dsh.t.remote.runtime

import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.HostId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SessionSyncTriggerTest {
    private val hostId = HostId("host")

    @Test
    fun ignoresRuntimeRevisionsAndSessionMetadata() {
        val original = snapshot(session("session", updatedAt = 1L))
        val revised = original.copy(
            eventRevision = 500L,
            error = "transient status",
            sessions = listOf(session("session", updatedAt = 999L)),
        )

        assertEquals(original.sessionSyncTrigger(), revised.sessionSyncTrigger())
    }

    @Test
    fun changesForConnectionGenerationOrSessionMembership() {
        val original = snapshot(session("session", updatedAt = 1L))

        assertNotEquals(
            original.sessionSyncTrigger(),
            original.copy(generation = original.generation + 1L).sessionSyncTrigger(),
        )
        assertNotEquals(
            original.sessionSyncTrigger(),
            original.copy(sessions = original.sessions + session("new-session", 2L)).sessionSyncTrigger(),
        )
    }

    private fun snapshot(vararg sessions: DshSessionSummary) = NativeHostRuntimeSnapshot(
        hostId = hostId,
        phase = HostConnectionPhase.ONLINE,
        generation = 7L,
        sessions = sessions.toList(),
    )

    private fun session(id: String, updatedAt: Long) = DshSessionSummary(
        ref = DshSessionRef(hostId, id),
        updatedAt = updatedAt,
        running = false,
        blank = false,
        parentSessionId = null,
        origin = null,
        cwd = null,
        agentPreset = null,
        rawJson = "{}",
    )
}
