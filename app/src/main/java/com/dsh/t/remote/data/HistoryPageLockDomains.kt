package com.dsh.t.remote.data


import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps a permanent stripe domain for each host. Owners contend only with sessions from the same
 * host, while an epoch transition can exclusively acquire every stripe for its affected host.
 */
internal class HistoryPageLockDomains(
    private val stripeCount: Int,
) {
    private class HostDomain(stripeCount: Int) {
        val locks = Array(stripeCount) { Mutex() }
    }

    private val hostDomains = ConcurrentHashMap<String, HostDomain>()

    init {
        require(stripeCount > 0) { "history page lock stripe count must be positive" }
    }

    /** Stable only within one host domain; identical session ids on different hosts do not contend. */
    internal fun ownerStripe(sessionId: String): Int = sessionId.hashCode().and(Int.MAX_VALUE) % stripeCount

    suspend fun <T> withOwnerLock(hostId: String, sessionId: String, block: suspend () -> T): T = hostDomain(hostId)
        .locks[ownerStripe(sessionId)]
        .withLock { block() }

    /** Freezes all owner stripes for one host without affecting unrelated hosts. */
    suspend fun <T> withHostExclusive(hostId: String, block: suspend () -> T): T = withDomainExclusive(hostDomain(hostId), 0, block)

    /**
     * Acquires each affected host domain in a stable order. This is needed only for the batched
     * sync-state writer, which can atomically touch more than one host.
     */
    suspend fun <T> withHostsExclusive(hostIds: Collection<String>, block: suspend () -> T): T {
        val domains = hostIds.asSequence()
            .distinct()
            .sorted()
            .map(::hostDomain)
            .toList()
        return withDomainsExclusive(domains, 0, block)
    }

    private fun hostDomain(hostId: String): HostDomain = hostDomains.computeIfAbsent(hostId) { HostDomain(stripeCount) }

    private suspend fun <T> withDomainExclusive(domain: HostDomain, stripe: Int, block: suspend () -> T): T = if (stripe == stripeCount) {
        block()
    } else {
        domain.locks[stripe].withLock { withDomainExclusive(domain, stripe + 1, block) }
    }

    private suspend fun <T> withDomainsExclusive(domains: List<HostDomain>, index: Int, block: suspend () -> T): T = if (index == domains.size) {
        block()
    } else {
        withDomainExclusive(domains[index], 0) { withDomainsExclusive(domains, index + 1, block) }
    }
}
