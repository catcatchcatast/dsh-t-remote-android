package com.dsh.t.remote.runtime

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class TerminalServiceKeepAliveLeasesTest {
    @Test
    fun `service stays retained until the last file transfer lease is released`() {
        var changes = 0
        lateinit var leases: TerminalServiceKeepAliveLeases
        leases = TerminalServiceKeepAliveLeases { changes += 1 }

        val first = leases.acquire("file-browser:host-a:transfer-a")
        val second = leases.acquire("file-browser:host-a:transfer-a")
        assertThat(leases.isActive).isTrue()

        first.close()
        assertThat(leases.isActive).isTrue()

        second.close()
        assertThat(leases.isActive).isFalse()
        assertThat(changes).isEqualTo(4)
    }

    @Test
    fun `closing one transfer does not release another transfer lease`() {
        val leases = TerminalServiceKeepAliveLeases {}
        val first = leases.acquire("file-browser:host-a:transfer-a")
        val second = leases.acquire("file-browser:host-b:transfer-b")

        first.close()
        assertThat(leases.isActive).isTrue()
        second.close()
        assertThat(leases.isActive).isFalse()
    }
}
