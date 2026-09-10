package com.dsh.t.remote.runtime

import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class HostConnectionLaunchGateTest {
    @Test
    fun duplicateColdStartRequestsShareOneConnectionJob() = runTest {
        val jobs = ConcurrentHashMap<HostId, Job>()
        val hostId = HostId("ubuntu")
        val releaseFirst = CompletableDeferred<Unit>()
        var starts = 0

        val first = launchSingleConnection(this, jobs, hostId) {
            starts += 1
            releaseFirst.await()
        }
        val duplicate = launchSingleConnection(this, jobs, hostId) {
            starts += 1
        }
        yield()

        assertSame(first, duplicate)
        assertEquals(1, starts)

        releaseFirst.complete(Unit)
        first.join()
        val later = launchSingleConnection(this, jobs, hostId) {
            starts += 1
        }
        later.join()

        assertNotSame(first, later)
        assertEquals(2, starts)
    }
}
