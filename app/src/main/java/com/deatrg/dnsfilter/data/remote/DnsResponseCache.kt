package com.deatrg.dnsfilter.data.remote

/**
 * DNS L2 behind the Android Resolver (L1).
 *
 * Stores positive responses plus RFC 2308 negative responses (NXDOMAIN/NODATA)
 * and short RFC 9520 SERVFAIL markers. Expired entries may still be served
 * stale (RFC 8767) while a background refresh runs, so network transitions
 * don't cause a cold-start storm.
 *
 * Both entry count and total response bytes are bounded. The byte accounting
 * covers the owned response snapshots (keys are bounded separately by the LRU).
 */
internal class DnsResponseCache(
    private val maxEntries: Int,
    private val nowMs: () -> Long,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(maxEntryBytes > 0) { "maxEntryBytes must be positive" }
    }

    internal enum class EntryKind {
        POSITIVE,
        NEGATIVE
    }

    data class Hit(
        val response: ByteArray,
        val ageSeconds: Long,
        val stale: Boolean = false,
        val kind: EntryKind = EntryKind.POSITIVE,
        /** 命中即得的 Unbound 式预取提示：热点且剩余 TTL < 10%，应后台刷新。 */
        val prefetch: Boolean = false
    )

    private data class Entry(
        val response: ByteArray,
        val storedAtMs: Long,
        val expiresAtMs: Long,
        val kind: EntryKind,
        val originalTtlMs: Long,
        var hits: Long = 0L
    )

    private companion object {
        const val DEFAULT_MAX_BYTES = 16 * 1024 * 1024
        const val DEFAULT_MAX_ENTRY_BYTES = 64 * 1024
        /** Bound the RFC 9520 marker map; expired rows are pruned on pressure. */
        private const val MAX_SERVFAIL_MARKERS = 2048
    }

    private val lock = Any()
    private var generation = 0L
    private var responseBytes = 0
    private val entries = LinkedHashMap<String, Entry>(maxEntries, 0.75f, true)

    /** Short-lived upstream-failure markers (RFC 9520): key -> expiresAtMs. */
    private val servfailMarkers = mutableMapOf<String, Long>()

    fun generation(): Long = synchronized(lock) { generation }

    /**
     * Fresh hits only; increments the per-entry hit counter and evaluates the
     * prefetch hint in the SAME lock acquisition — one lock per hot reader-path
     * lookup, with the hint delivered on [Hit.prefetch].
     */
    fun get(key: String): Hit? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        val now = nowMs()
        if (now >= entry.expiresAtMs) {
            // Expired entries are RETAINED (not evicted) so getStale()/getOrStale()
            // can serve them inside the RFC 8767 window; beyond-window eviction
            // happens there or under LRU pressure.
            return@synchronized null
        }
        entry.hits++
        freshHitLocked(entry, now)
    }

    /** Returns a fresh hit, or an expired entry inside [maxStaleMs], in one lock. */
    fun getOrStale(key: String, maxStaleMs: Long): Hit? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        val now = nowMs()
        if (now < entry.expiresAtMs) {
            entry.hits++
            return@synchronized freshHitLocked(entry, now)
        }
        staleHitLocked(key, entry, now, maxStaleMs)
    }

    /** Returns only an expired entry inside [maxStaleMs]; older entries are evicted. */
    fun getStale(key: String, maxStaleMs: Long): Hit? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        val now = nowMs()
        if (now < entry.expiresAtMs) return@synchronized null
        staleHitLocked(key, entry, now, maxStaleMs)
    }

    /** Must be called with [lock] held. */
    private fun freshHitLocked(entry: Entry, now: Long): Hit = Hit(
        response = entry.response,
        ageSeconds = ((now - entry.storedAtMs).coerceAtLeast(0L) + 999L) / 1000L,
        stale = false,
        kind = entry.kind,
        prefetch = prefetchConditionLocked(entry, now)
    )

    /** Must be called with [lock] held. Evicts entries outside the stale window. */
    private fun staleHitLocked(key: String, entry: Entry, now: Long, maxStaleMs: Long): Hit? {
        if (now - entry.expiresAtMs > maxStaleMs) {
            removeEntryLocked(key, entry)
            return null
        }
        return Hit(
            response = entry.response,
            ageSeconds = ((now - entry.storedAtMs).coerceAtLeast(0L) + 999L) / 1000L,
            stale = true,
            kind = entry.kind
        )
    }

    fun prefetchHint(key: String): Boolean = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized false
        prefetchConditionLocked(entry, nowMs())
    }

    private fun prefetchConditionLocked(entry: Entry, now: Long): Boolean {
        val remainingMs = entry.expiresAtMs - now
        if (remainingMs <= 0) return false
        if (entry.originalTtlMs <= 0) return false
        return entry.hits >= 3 && remainingMs * 10 < entry.originalTtlMs
    }

    fun put(
        key: String,
        response: ByteArray,
        ttlSeconds: Long,
        expectedGeneration: Long
    ): Boolean = putSnapshot(key, response, ttlSeconds, expectedGeneration, EntryKind.POSITIVE)

    fun putNegative(
        key: String,
        response: ByteArray,
        ttlSeconds: Long,
        expectedGeneration: Long
    ): Boolean = putSnapshot(key, response, ttlSeconds, expectedGeneration, EntryKind.NEGATIVE)

    /** Snapshot outside the lock so the reader-path critical section stays short. */
    private fun putSnapshot(
        key: String,
        response: ByteArray,
        ttlSeconds: Long,
        expectedGeneration: Long,
        kind: EntryKind
    ): Boolean {
        if (ttlSeconds <= 0 || response.size > maxEntryBytes || response.size > maxBytes) return false
        val snapshot = response.copyOf()
        return synchronized(lock) {
            putLocked(key, snapshot, ttlSeconds, expectedGeneration, kind)
        }
    }

    /** [response] must already be an exclusive snapshot owned by the cache. */
    private fun putLocked(
        key: String,
        response: ByteArray,
        ttlSeconds: Long,
        expectedGeneration: Long,
        kind: EntryKind
    ): Boolean {
        if (ttlSeconds <= 0 || generation != expectedGeneration) return false
        // Replacement must never transiently double-account the old payload.
        entries.remove(key)?.let { responseBytes -= it.response.size }
        val now = nowMs()
        val ttlMs = ttlSeconds.coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L
        entries[key] = Entry(
            response = response,
            storedAtMs = now,
            expiresAtMs = if (Long.MAX_VALUE - now < ttlMs) Long.MAX_VALUE else now + ttlMs,
            kind = kind,
            originalTtlMs = ttlMs,
            hits = 0L
        )
        responseBytes += response.size
        evictToLimitsLocked()
        return true
    }

    /** LinkedHashMap is access-ordered, so the iterator head is always the LRU row. */
    private fun evictToLimitsLocked() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && (entries.size > maxEntries || responseBytes > maxBytes)) {
            val item = iterator.next()
            responseBytes -= item.value.response.size
            iterator.remove()
        }
    }

    private fun removeEntryLocked(key: String, expected: Entry) {
        // Access-order lookups already returned this exact row; remove only it.
        if (entries[key] === expected) {
            entries.remove(key)
            responseBytes -= expected.response.size
        }
    }

    fun putServfail(key: String, ttlSeconds: Long, expectedGeneration: Long? = null) = synchronized(lock) {
        // 网络切换后旧查询迟到的失败不得在新网络上复现为标记（与正/负缓存同一代际守卫）。
        if (expectedGeneration != null && expectedGeneration != generation) return@synchronized
        if (ttlSeconds <= 0) return@synchronized
        val now = nowMs()
        val ttlMs = ttlSeconds.coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L
        servfailMarkers[key] = if (Long.MAX_VALUE - now < ttlMs) Long.MAX_VALUE else now + ttlMs
        if (servfailMarkers.size > MAX_SERVFAIL_MARKERS) {
            servfailMarkers.entries.removeIf { now >= it.value }
            // Even a burst of entirely fresh markers must remain bounded.
            val iterator = servfailMarkers.entries.iterator()
            while (servfailMarkers.size > MAX_SERVFAIL_MARKERS && iterator.hasNext()) {
                iterator.next().let { iterator.remove() }
            }
        }
    }

    fun isServfailCached(key: String): Boolean = synchronized(lock) {
        val expiresAt = servfailMarkers[key] ?: return@synchronized false
        if (nowMs() >= expiresAt) {
            servfailMarkers.remove(key)
            return@synchronized false
        }
        true
    }

    /** Reject late writes from an older network while retaining every cached entry. */
    fun advanceGeneration() = synchronized(lock) {
        generation++
    }

    /** Network transition: forget upstream failures but retain positive/negative stale data. */
    fun clearServfailMarkers() = synchronized(lock) {
        servfailMarkers.clear()
    }

    fun clear() = synchronized(lock) {
        generation++
        entries.clear()
        responseBytes = 0
        servfailMarkers.clear()
    }

    internal fun size(): Int = synchronized(lock) { entries.size }
    internal fun totalBytes(): Int = synchronized(lock) { responseBytes }
}
