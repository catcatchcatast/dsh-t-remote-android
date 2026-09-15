package com.dsh.t.remote.data


import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class HistoryPageLockDomainsTest {
    @Test
    fun diagnosticsDoNotAttributeAnotherHostsSameStripeHolder() {
        var now = 0L
        val diagnostics = HistoryPageLockDiagnostics(stripeCount = 1, nowNanos = { now })
        val otherHostHolder = diagnostics.acquired(
            stripe = 0,
            hostId = "host-b",
            sessionId = "session",
            operation = HistoryPageLockOperation.HISTORY_READ,
        )
        now = 100_000_000L
        val waiter = requireNotNull(diagnostics.beginPreviewWait(0, "host-a", "session"))
        now = 300_000_000L
        diagnostics.released(otherHostHolder)

        assertThat(diagnostics.finishPreviewWait(waiter).map { it.reasonCode }).containsExactly("holder_unattributed")
    }

    @Test
    fun differentHostsWithTheSameStripeDoNotBlockEachOther() = runTest {
        val locks = HistoryPageLockDomains(stripeCount = 4)
        val sessionId = "same-session"
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) {
            locks.withOwnerLock("host-a", sessionId) {
                holderEntered.complete(Unit)
                releaseHolder.await()
            }
        }
        holderEntered.await()

        try {
            val otherHost = async(Dispatchers.Default) {
                locks.withOwnerLock("host-b", sessionId) { "entered" }
            }
            assertThat(awaitWithin { otherHost.await() }).isEqualTo("entered")
        } finally {
            releaseHolder.complete(Unit)
            holder.await()
        }
    }

    @Test
    fun sameHostSessionsOnOneStripeRemainSerialized() = runTest {
        val locks = HistoryPageLockDomains(stripeCount = 2)
        val (firstSession, secondSession) = collidingSessions(locks)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            locks.withOwnerLock("host", firstSession) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()

        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            locks.withOwnerLock("host", secondSession) {
                secondEntered.complete(Unit)
            }
        }
        try {
            assertThat(secondEntered.isCompleted).isFalse()
            releaseFirst.complete(Unit)
            awaitWithin { second.await() }
            assertThat(secondEntered.isCompleted).isTrue()
        } finally {
            releaseFirst.complete(Unit)
            first.await()
            second.cancelAndJoin()
        }
    }

    @Test
    fun hostExclusiveDoesNotBlockAnotherHostOwner() = runTest {
        val locks = HistoryPageLockDomains(stripeCount = 4)
        val exclusiveEntered = CompletableDeferred<Unit>()
        val releaseExclusive = CompletableDeferred<Unit>()
        val exclusive = async(Dispatchers.Default) {
            locks.withHostExclusive("host-a") {
                exclusiveEntered.complete(Unit)
                releaseExclusive.await()
            }
        }
        exclusiveEntered.await()

        val sameHostEntered = CompletableDeferred<Unit>()
        val sameHost = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            locks.withOwnerLock("host-a", "same-session") {
                sameHostEntered.complete(Unit)
            }
        }
        try {
            assertThat(sameHostEntered.isCompleted).isFalse()
            val otherHost = async(Dispatchers.Default) {
                locks.withOwnerLock("host-b", "same-session") { "entered" }
            }
            assertThat(awaitWithin { otherHost.await() }).isEqualTo("entered")
            releaseExclusive.complete(Unit)
            awaitWithin { sameHost.await() }
            assertThat(sameHostEntered.isCompleted).isTrue()
        } finally {
            releaseExclusive.complete(Unit)
            exclusive.await()
            sameHost.cancelAndJoin()
        }
    }

    @Test
    fun cancellingExclusiveWaitReleasesEarlierStripes() = runTest {
        val locks = HistoryPageLockDomains(stripeCount = 4)
        val highStripeSession = sessionForStripe(locks, 3)
        val lowerStripeSession = sessionForStripe(locks, 0)
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) {
            locks.withOwnerLock("host", highStripeSession) {
                holderEntered.complete(Unit)
                releaseHolder.await()
            }
        }
        holderEntered.await()

        val blockedExclusive = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            locks.withHostExclusive("host") { error("cancelled exclusive must not enter") }
        }
        try {
            assertThat(blockedExclusive.isCompleted).isFalse()
            blockedExclusive.cancelAndJoin()
            val lowerStripeOwner = async(Dispatchers.Default) {
                locks.withOwnerLock("host", lowerStripeSession) { "entered" }
            }
            assertThat(awaitWithin { lowerStripeOwner.await() }).isEqualTo("entered")
        } finally {
            releaseHolder.complete(Unit)
            holder.await()
            blockedExclusive.cancelAndJoin()
        }
    }

    @Test
    fun reverseMultiHostRequestsFinishWithoutADeadlock() = runTest {
        val locks = HistoryPageLockDomains(stripeCount = 2)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            locks.withHostsExclusive(listOf("host-b", "host-a")) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()

        val secondEntered = CompletableDeferred<Unit>()
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            locks.withHostsExclusive(listOf("host-a", "host-b")) {
                secondEntered.complete(Unit)
            }
        }
        try {
            assertThat(secondEntered.isCompleted).isFalse()
            releaseFirst.complete(Unit)
            awaitWithin { second.await() }
            assertThat(secondEntered.isCompleted).isTrue()
        } finally {
            releaseFirst.complete(Unit)
            first.await()
            second.cancelAndJoin()
        }
    }

    private fun collidingSessions(locks: HistoryPageLockDomains): Pair<String, String> {
        val sessionsByStripe = mutableMapOf<Int, String>()
        repeat(32) { index ->
            val session = "session-$index"
            val previous = sessionsByStripe.putIfAbsent(locks.ownerStripe(session), session)
            if (previous != null) return previous to session
        }
        error("expected a collision within the bounded test search")
    }

    private fun sessionForStripe(locks: HistoryPageLockDomains, targetStripe: Int): String = generateSequence(0) { it + 1 }
        .map { index -> "session-$index" }
        .first { session -> locks.ownerStripe(session) == targetStripe }

    private suspend fun <T> awaitWithin(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        withTimeout(1_000L) { block() }
    }
}
