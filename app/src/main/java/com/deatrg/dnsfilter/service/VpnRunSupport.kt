package com.deatrg.dnsfilter.service

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle state owned by one VPN run. A restart always creates a new instance,
 * so a late reader/worker from an old run can never observe the new run as active.
 */
internal class VpnRunState {
    enum class Phase { RUNNING, STOPPING, STOPPED }

    private val phase = AtomicReference(Phase.RUNNING)

    val isRunning: Boolean
        get() = phase.get() == Phase.RUNNING

    /** Returns true only for the caller that changes RUNNING to STOPPING. */
    fun requestStop(): Boolean =
        phase.compareAndSet(Phase.RUNNING, Phase.STOPPING)

    /** Idempotent completion marker used after the reader and all queues are cleaned. */
    fun completeStop() {
        phase.set(Phase.STOPPED)
    }
}

/** Drains packets left behind when cancellation interrupts producers/consumers. */
internal object PacketQueueCleanup {
    inline fun <T> drain(
        queue: Channel<T>,
        packetOf: (T) -> ByteArray,
        recycle: (ByteArray) -> Unit
    ): Int {
        var drained = 0
        while (true) {
            val item = queue.tryReceive().getOrNull() ?: break
            recycle(packetOf(item))
            drained++
        }
        return drained
    }
}

/**
 * Bounded, expiring CNAME-cloak verdicts partitioned by DomainFilter.rulesVersion.
 *
 * Both readers and query completion threads provide the currently published version:
 * an old query is never allowed to repopulate a newly invalidated generation, even if
 * the StateFlow collector has not run yet.
 */
internal class CnameVerdictCache(
    private val maxEntries: Int = 1024
) {
    private val lock = Any()

    @Volatile
    private var hasVerdicts = false

    @Volatile
    private var observedRulesVersion: Long? = null

    private val verdicts = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > maxEntries
        }
    }

    fun updateRulesVersion(version: Long) {
        if (observedRulesVersion == version) return
        synchronized(lock) {
            updateRulesVersionLocked(version)
        }
    }

    /** Keeps the reader's empty-cache fast path free of locks and clock reads. */
    fun hasVerdicts(rulesVersion: Long): Boolean {
        if (observedRulesVersion != rulesVersion) {
            synchronized(lock) {
                updateRulesVersionLocked(rulesVersion)
            }
            return false
        }
        return hasVerdicts
    }

    fun isBlocked(domain: String, rulesVersion: Long, nowMs: Long): Boolean {
        if (!hasVerdicts(rulesVersion)) return false

        return synchronized(lock) {
            // A publisher and this fast path can race between the volatile checks.
            if (observedRulesVersion != rulesVersion) {
                updateRulesVersionLocked(rulesVersion)
                return false
            }
            val expiresAt = verdicts[domain] ?: return false
            if (nowMs >= expiresAt) {
                verdicts.remove(domain)
                if (verdicts.isEmpty()) hasVerdicts = false
                return false
            }
            true
        }
    }

    fun remember(
        domain: String,
        ttlSeconds: Long,
        nowMs: Long,
        queryRulesVersion: Long,
        currentRulesVersion: Long
    ) {
        synchronized(lock) {
            if (observedRulesVersion != currentRulesVersion) {
                updateRulesVersionLocked(currentRulesVersion)
            }
            if (observedRulesVersion != currentRulesVersion ||
                queryRulesVersion != currentRulesVersion
            ) return

            verdicts[domain] = nowMs + ttlSeconds.coerceIn(60L, 7200L) * 1000L
            hasVerdicts = true
        }
    }

    /** Stop clears entries but need not reset the monotonically increasing rule version. */
    fun clear() {
        synchronized(lock) {
            verdicts.clear()
            hasVerdicts = false
        }
    }

    private fun updateRulesVersionLocked(version: Long) {
        val observed = observedRulesVersion
        if (observed != null && version <= observed) return
        observedRulesVersion = version
        verdicts.clear()
        hasVerdicts = false
    }
}
