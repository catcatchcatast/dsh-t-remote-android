package com.dsh.t.remote.ui

import com.dsh.t.remote.runtime.PendingInteractionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRowStatusTest {
    @Test
    fun `pending interaction outranks running state`() {
        assertEquals(
            SessionRowStatus.WAITING_APPROVAL,
            sessionRowStatus(running = true, pendingKind = PendingInteractionKind.APPROVAL),
        )
        assertEquals(
            SessionRowStatus.WAITING_ANSWER,
            sessionRowStatus(running = true, pendingKind = PendingInteractionKind.QUESTION),
        )
    }

    @Test
    fun `running and idle states remain distinct`() {
        assertEquals(SessionRowStatus.RUNNING, sessionRowStatus(running = true, pendingKind = null))
        assertNull(sessionRowStatus(running = false, pendingKind = null))
    }
}
