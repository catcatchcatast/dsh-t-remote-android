package com.dsh.t.remote.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteModelsTest {
    @Test
    fun sessionRef_identityIncludesHost() {
        val first = DshSessionRef(HostId("one"), "same")
        val second = DshSessionRef(HostId("two"), "same")

        assertFalse(first == second)
        assertEquals(HostId("one"), first.hostId)
    }

    @Test
    fun directRoute_validatesPort() {
        assertEquals(22, ConnectionRoute.Direct("example.test").port)
        assertThrows(IllegalArgumentException::class.java) { ConnectionRoute.Direct("example.test", 0) }
        assertThrows(IllegalArgumentException::class.java) { ConnectionRoute.Direct("example.test", 65536) }
    }
}
