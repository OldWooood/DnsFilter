package com.deatrg.dnsfilter.data.remote

import android.os.SystemClock
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.domain.model.DnsServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DnsQueryExecutor(
    private val socketProtector: ((DatagramSocket) -> Unit)? = null,
    private val tcpSocketProtector: ((Socket) -> Unit)? = null,
    // elapsedRealtime (CLOCK_BOOTTIME) includes suspend time, matching DNS TTL
    // wall-clock semantics; nanoTime (CLOCK_MONOTONIC) would freeze cache ages
    // while the device is suspended. JVM tests inject their own clock.
    private val monotonicClock: () -> Long = { SystemClock.elapsedRealtimeNanos() / 1_000_000L },
    private val addressResolver: (String) -> InetAddress = InetAddress::getByName,
    resolutionExecutor: ExecutorService? = null,
    cacheMaxEntries: Int = DNS_RESPONSE_CACHE_SIZE,
    cacheMaxBytes: Int = DNS_RESPONSE_CACHE_MAX_BYTES,
    upstreamIoParallelism: Int = DEFAULT_UPSTREAM_IO_PARALLELISM
) {
    private val ownsResolutionExecutor = resolutionExecutor == null
    private val resolutionPool: ExecutorService = resolutionExecutor ?: Executors.newFixedThreadPool(
        RESOLUTION_THREADS
    ) { runnable ->
        Thread(runnable, "DnsFilter-host-resolution").apply { isDaemon = true }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val upstreamIo = Dispatchers.IO.limitedParallelism(upstreamIoParallelism.coerceAtLeast(1))

    /** Refresh legs must never compete with foreground race legs for the same permits. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val refreshIo = Dispatchers.IO.limitedParallelism(REFRESH_IO_PARALLELISM)

    companion object {
        private const val TAG = "DnsQueryExecutor"
        private const val DNS_RESPONSE_CACHE_SIZE = 8192
        private const val DNS_RESPONSE_CACHE_MAX_BYTES = 16 * 1024 * 1024
        /** Larger TCP answers are delivered once but cannot be delivered from L2 within the TUN MTU. */
        // IPv4 options/IPv6 + UDP headers must still fit the 8000-byte client TUN packet.
        private const val MAX_CACHEABLE_RESPONSE_BYTES = 7_900
        private const val DNS_RESPONSE_BUFFER_SIZE = 4096
        private const val UDP_SOCKET_POOL_SIZE = 64
        private const val PREWARM_SOCKETS_PER_SERVER = 16
        private val STALE_WINDOW_MS = STALE_DNS_MAX_WINDOW_SECONDS * 1000L
        private const val PREFETCH_GUARD_MS = 30_000L
        private const val MAX_REFRESH_GUARD_ENTRIES = 8192
        const val DEFAULT_QUERY_TIMEOUT_MS = 3000L
        internal const val DEFAULT_UPSTREAM_IO_PARALLELISM = 128
        private const val REFRESH_IO_PARALLELISM = 16
        private const val MAX_CONCURRENT_REFRESHES = 32
        private const val RESOLUTION_THREADS = 4
        private const val CANCEL_CHECK_INTERVAL_MS = 50L
        private const val IDLE_CHECK_INTERVAL_MS = 200L
        private const val CANCEL_FAST_POLL_WINDOW_MS = 500L
        private const val SERVFAIL_RACE_GRACE_MS = 500L

        const val CACHED_SERVE_MISS = -1
        const val CACHED_SERVE_OVERFLOW = -2
    }

    private data class ServerEndpoint(val address: InetAddress, val port: Int)

    /** A pool is immutable in identity: server, resolved endpoint and network generation. */
    private class UdpSocketPool(
        val serverAddress: String,
        val endpoint: ServerEndpoint,
        val generation: Long
    ) {
        val sockets = ArrayBlockingQueue<ReusableUdpSocket>(UDP_SOCKET_POOL_SIZE)
        @Volatile
        var closed = false
    }

    private class ReusableUdpSocket(
        val socket: DatagramSocket,
        val pool: UdpSocketPool,
        val responseBuffer: ByteArray = ByteArray(DNS_RESPONSE_BUFFER_SIZE)
    ) {
        val serverAddress: String get() = pool.serverAddress
        val endpoint: ServerEndpoint get() = pool.endpoint
        val generation: Long get() = pool.generation
        val requestPacket: DatagramPacket = DatagramPacket(ByteArray(0), 0)
        val responsePacket: DatagramPacket = DatagramPacket(responseBuffer, responseBuffer.size)

        @Volatile
        var isValid = true
    }

    private data class ServerQueryOutcome(
        val server: DnsServer,
        val result: DnsQueryResult,
        val elapsedMs: Long
    )

    private data class RefreshRequest(
        val key: String,
        val domain: String,
        val servers: List<DnsServer>,
        val query: ByteArray,
        val qtype: Int,
        val timeoutMs: Long,
        val cnameCheck: ((String) -> Boolean)?
    )

    private class InFlightResolution(
        val generation: Long,
        @Volatile var future: Future<InetAddress>? = null
    )

    private val poolLock = Any()
    private val udpSocketPools = HashMap<String, UdpSocketPool>()
    @Volatile
    private var socketGeneration = 0L
    @Volatile
    private var isShutdown = false
    private val serverEndpoints = ConcurrentHashMap<String, ServerEndpoint>()
    private val resolutions = ConcurrentHashMap<String, InFlightResolution>()
    private val inFlightQueries = ConcurrentHashMap<String, CompletableDeferred<DnsQueryResult>>()
    private val activeCallers = ConcurrentHashMap.newKeySet<Job>()
    private val responseCache = DnsResponseCache(
        maxEntries = cacheMaxEntries,
        nowMs = monotonicClock,
        maxBytes = cacheMaxBytes,
        maxEntryBytes = MAX_CACHEABLE_RESPONSE_BYTES
    )
    private val refreshScope = CoroutineScope(refreshIo + SupervisorJob())
    // Race legs deliberately do not belong to a caller's structured scope: a winner
    // must return without waiting for a loser parked in native socket receive.
    private val raceScope = CoroutineScope(upstreamIo + SupervisorJob())
    private val refreshSlots = Semaphore(MAX_CONCURRENT_REFRESHES)

    /** Bounded LRU of last background refresh start per key; never scanned on the hot path. */
    private val lastRefreshMs = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_REFRESH_GUARD_ENTRIES
    }
    private val refreshGuardLock = Any()

    /** Reader-thread reusable snapshot of the query; only the hot reader path uses this. */
    private val queryScratch = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(512)
    }

    private fun monotonicNowMs(): Long = monotonicClock()

    private fun copyQueryForScratch(query: ByteArray, offset: Int, length: Int): ByteArray {
        var scratch = queryScratch.get() ?: ByteArray(512).also { queryScratch.set(it) }
        if (scratch.size < length) {
            scratch = ByteArray(length)
            queryScratch.set(scratch)
        }
        query.copyInto(scratch, destinationOffset = 0, startIndex = offset, endIndex = offset + length)
        return scratch
    }

    fun cacheKeyFor(domain: String, qtype: Int, qclass: Int): String = "$domain:$qtype:$qclass"

    /** Clear admission rule for both the reader fast path and worker-side coalescing. */
    fun isRequestCacheEligible(query: ByteArray, queryOffset: Int, queryLength: Int): Boolean =
        isDnsRequestCacheEligible(query, queryOffset, queryLength)

    /**
     * Reader-thread fresh/stale L2 fast path. Non-plain queries always miss.
     * The complete original Question (including 0x20 casing) is restored, not
     * merely TXID/RD. The normal path performs one payload copy into the
     * client packet and reuses a reader-thread snapshot of the original query.
     */
    fun serveCachedResponseForClient(
        key: String,
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        dest: ByteArray,
        destOffset: Int,
        destCapacity: Int,
        domain: String,
        servers: List<DnsServer>,
        qtype: Int,
        cnameBlockedDomains: Set<String>? = null
    ): Int {
        require(queryOffset >= 0 && query.size - queryOffset >= 3) {
            "query window too small: offset=$queryOffset size=${query.size}"
        }
        require(destOffset in 0..dest.size && destCapacity in 0..(dest.size - destOffset)) {
            "dest window too small: offset=$destOffset capacity=$destCapacity size=${dest.size}"
        }
        if (isShutdown || !isRequestCacheEligible(query, queryOffset, queryLength)) return CACHED_SERVE_MISS
        val cached = responseCache.getOrStale(key, STALE_WINDOW_MS) ?: return CACHED_SERVE_MISS
        val payload = cached.response
        val originalQuery = copyQueryForScratch(query, queryOffset, queryLength)

        if (cached.stale || cached.prefetch) {
            AppLog.d(TAG) { "DNS background refresh (stale=${cached.stale}): domain=$domain qtype=$qtype" }
            val check: ((String) -> Boolean)? = cnameBlockedDomains?.let { domains ->
                { target: String -> domains.contains(target) }
            }
            refreshInBackground(
                key, domain, servers, originalQuery, 0, queryLength,
                qtype, DEFAULT_QUERY_TIMEOUT_MS, check
            )
        }
        if (payload.size > destCapacity) return CACHED_SERVE_OVERFLOW
        if (!canPatchDnsResponseForClient(payload, 0, payload.size, originalQuery, 0, queryLength)) {
            return CACHED_SERVE_MISS
        }

        payload.copyInto(dest, destinationOffset = destOffset)
        if (cached.kind == DnsResponseCache.EntryKind.NEGATIVE) {
            ageNegativeDnsTtlsInPlace(dest, cached.ageSeconds, destOffset, payload.size)
        } else {
            agePositiveDnsTtlsInPlace(dest, cached.ageSeconds, destOffset, payload.size)
        }
        if (cached.stale) {
            stampStaleTtlsInPlace(
                dest, STALE_DNS_TTL_SECONDS, destOffset, payload.size,
                stampSoaMinimum = cached.kind == DnsResponseCache.EntryKind.NEGATIVE
            )
        }
        // The layout was proved before overwriting dest (which is normally query).
        patchDnsResponseForClient(dest, destOffset, payload.size, originalQuery, 0, queryLength)
        return payload.size
    }

    suspend fun query(
        domain: String,
        servers: List<DnsServer>,
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        qtype: Int = 1,
        qclass: Int = 1,
        timeoutMs: Long = DEFAULT_QUERY_TIMEOUT_MS,
        skipCacheLookup: Boolean = false,
        cacheKeyHint: String? = null,
        cnameBlocklistCheck: ((String) -> Boolean)? = null
    ): DnsQueryResult {
        val requestStart = monotonicNowMs()
        if (isShutdown) return failure("Executor is shut down", requestStart)
        val shareable = isRequestCacheEligible(query, queryOffset, queryLength)
        val queryKey = if (shareable) cacheKeyHint ?: cacheKeyFor(domain, qtype, qclass) else ""
        val activeServers = servers

        if (shareable) {
            val cached = if (skipCacheLookup) {
                responseCache.getStale(queryKey, STALE_WINDOW_MS)
            } else {
                responseCache.getOrStale(queryKey, STALE_WINDOW_MS)
            }
            if (cached != null) {
                patchResponseForClient(cached.response, query, queryOffset, queryLength)?.let { response ->
                    if (cached.kind == DnsResponseCache.EntryKind.NEGATIVE) {
                        ageNegativeDnsTtlsInPlace(response, cached.ageSeconds)
                    } else {
                        agePositiveDnsTtlsInPlace(response, cached.ageSeconds)
                    }
                    if (cached.stale) {
                        stampStaleTtlsInPlace(
                            response,
                            stampSoaMinimum = cached.kind == DnsResponseCache.EntryKind.NEGATIVE
                        )
                    }
                    if (cached.stale || cached.prefetch) {
                        refreshInBackground(
                            queryKey, domain, activeServers, query, queryOffset, queryLength,
                            qtype, timeoutMs, cnameBlocklistCheck
                        )
                    }
                    AppLog.d(TAG) {
                        if (cached.stale) "DNS L2 stale hit: domain=$domain qtype=$qtype"
                        else "DNS L2 cache hit: domain=$domain qtype=$qtype"
                    }
                    return DnsQueryResult(
                        true, response,
                        if (cached.stale) monotonicNowMs() - requestStart else 0L,
                        null,
                        fromCache = true,
                        stale = cached.stale
                    )
                }
            }
            if (responseCache.isServfailCached(queryKey)) {
                return DnsQueryResult(false, null, 0, "Recent upstream failure (cached)")
            }
        }

        if (activeServers.isEmpty()) {
            return DnsQueryResult(false, null, 0, "No DNS servers configured")
        }
        if (!shareable) {
            return runTrackedQuery {
                queryUpstream(
                    queryKey = "", domain = domain, servers = activeServers,
                    query = query, queryOffset = queryOffset, queryLength = queryLength,
                    qtype = qtype, timeoutMs = timeoutMs, cacheResults = false,
                    cnameBlocklistCheck = cnameBlocklistCheck
                ).forClient(query, queryOffset, queryLength, monotonicNowMs() - requestStart, false)
            }
        }

        val newQuery = CompletableDeferred<DnsQueryResult>()
        val runningQuery = inFlightQueries.putIfAbsent(queryKey, newQuery)
        if (runningQuery != null) {
            AppLog.d(TAG) { "DNS in-flight hit: domain=$domain qtype=$qtype" }
            return runningQuery.await().forClient(
                query, queryOffset, queryLength, monotonicNowMs() - requestStart, true
            )
        }

        return try {
            val upstreamResult = runTrackedQuery {
                queryUpstream(
                    queryKey, domain, activeServers, query, queryOffset, queryLength,
                    qtype, timeoutMs, cacheResults = true,
                    cnameBlocklistCheck = cnameBlocklistCheck
                )
            }
            newQuery.complete(upstreamResult)
            upstreamResult.forClient(query, queryOffset, queryLength, monotonicNowMs() - requestStart, false)
        } catch (e: Throwable) {
            newQuery.completeExceptionally(e)
            throw e
        } finally {
            inFlightQueries.remove(queryKey, newQuery)
        }
    }

    private suspend fun <T> runTrackedQuery(block: suspend () -> T): T {
        val job = currentCoroutineContext()[Job]
        if (job != null) activeCallers.add(job)
        return try {
            block()
        } finally {
            if (job != null) activeCallers.remove(job)
        }
    }

    private fun failure(error: String, startMs: Long = monotonicNowMs()) = DnsQueryResult(
        false, null, (monotonicNowMs() - startMs).coerceAtLeast(0), error
    )

    private fun refreshInBackground(
        queryKey: String,
        domain: String,
        servers: List<DnsServer>,
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        qtype: Int,
        timeoutMs: Long,
        cnameBlocklistCheck: ((String) -> Boolean)?
    ) {
        if (isShutdown || servers.isEmpty() || inFlightQueries.containsKey(queryKey)) return
        if (!refreshSlots.tryAcquire()) return
        val now = monotonicNowMs()
        val accepted = synchronized(refreshGuardLock) {
            val last = lastRefreshMs[queryKey] ?: 0L
            if (now - last < PREFETCH_GUARD_MS) {
                false
            } else {
                lastRefreshMs[queryKey] = now
                true
            }
        }
        if (!accepted) {
            refreshSlots.release()
            return
        }
        val bytes = query.copyOfRange(queryOffset, queryOffset + queryLength)
        val request = RefreshRequest(queryKey, domain, servers, bytes, qtype, timeoutMs, cnameBlocklistCheck)
        val job = refreshScope.launch {
            try {
                queryUpstream(
                    request.key, request.domain, request.servers, request.query, 0, request.query.size,
                    request.qtype, request.timeoutMs, cacheResults = true,
                    cnameBlocklistCheck = request.cnameCheck,
                    legScope = refreshScope
                )
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
        job.invokeOnCompletion { refreshSlots.release() }
    }

    /** Best-effort warmup; stale resolutions/sockets are prevented from entering a new pool. */
    suspend fun prewarm(servers: List<DnsServer>, perServer: Int = PREWARM_SOCKETS_PER_SERVER) =
        withContext(upstreamIo) {
            if (isShutdown) return@withContext
            servers.distinctBy { it.address }.forEach { server ->
                try {
                    val job = currentCoroutineContext()[Job]
                    val endpoint = resolveServerEndpoint(
                        server.address, saturatingAdd(monotonicNowMs(), DEFAULT_QUERY_TIMEOUT_MS), job
                    )
                    val pool = poolFor(server.address, endpoint)
                    repeat((perServer - pool.sockets.size).coerceAtLeast(0)) {
                        if (isShutdown || pool.closed) return@repeat
                        val wrapper = createUdpSocket(pool)
                        if (!offerUdpSocket(wrapper)) closeUdpSocket(wrapper)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w(TAG) { "Prewarm failed for ${server.address}: ${e.message}" }
                }
            }
        }

    private suspend fun queryUpstream(
        queryKey: String,
        domain: String,
        servers: List<DnsServer>,
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        qtype: Int,
        timeoutMs: Long,
        cacheResults: Boolean,
        cnameBlocklistCheck: ((String) -> Boolean)? = null,
        legScope: CoroutineScope = raceScope
    ): DnsQueryResult {
        if (isShutdown) return failure("Executor is shut down")
        val cacheGeneration = responseCache.generation()
        // A plain request can still receive an unsolicited OPT from a broken/upstream
        // server. Serve it once, but never publish that option-bearing payload to L2.
        val canStoreResponse = cacheResults
        val deadlineMs = saturatingAdd(monotonicNowMs(), timeoutMs.coerceAtLeast(1L))
        val outcomes = Channel<ServerQueryOutcome>(capacity = servers.size.coerceAtLeast(1))
        val legs = servers.map { server ->
            legScope.launch {
                val startTime = monotonicNowMs()
                val legJob = currentCoroutineContext()[Job]
                val result = try {
                    val udpResult = queryPlainDns(
                        query, queryOffset, queryLength, server.address, deadlineMs, legJob
                    )
                    if (udpResult.success && udpResult.responseBytes != null &&
                        (isTruncatedResponse(udpResult.responseBytes) || udpResult.udpBufferSaturated)
                    ) {
                        val tcpResult = queryTcpDns(
                            query, queryOffset, queryLength, server.address, deadlineMs, legJob
                        )
                        if (tcpResult.success) tcpResult
                        else DnsQueryResult(false, null, 0, "Truncated, TCP fallback failed")
                    } else udpResult
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DnsQueryResult(false, null, 0, e.message ?: "Upstream error")
                }
                outcomes.trySend(ServerQueryOutcome(server, result, monotonicNowMs() - startTime))
            }
        }

        try {
            var firstError: String? = null
            var servfailFallback: ServerQueryOutcome? = null
            var servfailGraceDeadlineMs: Long? = null
            var pending = legs.size
            while (pending > 0) {
                val now = monotonicNowMs()
                val overallRemaining = deadlineMs - now
                if (overallRemaining <= 0L || isShutdown) break
                val waitMs = servfailGraceDeadlineMs?.let {
                    minOf(overallRemaining, (it - now).coerceAtLeast(0L))
                } ?: overallRemaining
                if (waitMs <= 0L) break
                val outcome = withTimeoutOrNull(waitMs) { outcomes.receive() } ?: break
                pending--
                val responseBytes = outcome.result.responseBytes
                if (!outcome.result.success || responseBytes == null) {
                    if (firstError == null) firstError = outcome.result.error
                    continue
                }
                // Complete validation happens before CNAME parsing or any TTL mutation.
                if (!validateDnsMessageStructure(responseBytes)) {
                    if (firstError == null) firstError = "Malformed DNS response"
                    continue
                }
                val rcode = dnsResponseRcode(responseBytes)!!
                val answerCount = dnsResponseAnswerCount(responseBytes)!!
                if (answerCount > 0 && (rcode == DNS_RCODE_NOERROR || rcode == 3) &&
                    cnameBlocklistCheck != null &&
                    anyCnameTargetMatches(responseBytes, predicate = cnameBlocklistCheck)
                ) {
                    AppLog.d(TAG) { "DNS CNAME-cloaked block: domain=$domain qtype=$qtype" }
                    return DnsQueryResult(
                        true, responseBytes, outcome.elapsedMs, null, blocked = true
                    )
                }
                when {
                    rcode == DNS_RCODE_NOERROR && answerCount > 0 -> {
                        val ttlSeconds = clampPositiveDnsTtlsInPlace(responseBytes, qtype)
                        if (canStoreResponse && ttlSeconds != null && !dnsResponseHasOpt(responseBytes)) {
                            responseCache.put(queryKey, responseBytes, ttlSeconds, cacheGeneration)
                        }
                        AppLog.d(TAG) {
                            "DNS success: domain=$domain qtype=$qtype server=${outcome.server.name} time=${outcome.elapsedMs}ms"
                        }
                        return DnsQueryResult(true, responseBytes, outcome.elapsedMs, null)
                    }
                    rcode == 3 || (rcode == DNS_RCODE_NOERROR && answerCount == 0) -> {
                        // NXDOMAIN may carry CNAMEs. Without authority SOA it is
                        // returned to the client but deliberately not negative-cached.
                        if (canStoreResponse && !dnsResponseHasOpt(responseBytes)) {
                            boundedNegativeCacheTtlSeconds(responseBytes)?.let { negativeTtl ->
                                responseCache.putNegative(queryKey, responseBytes, negativeTtl, cacheGeneration)
                            }
                        }
                        return DnsQueryResult(true, responseBytes, outcome.elapsedMs, null)
                    }
                    rcode == DNS_RCODE_SERVFAIL -> {
                        if (servfailFallback == null) {
                            servfailFallback = outcome
                            servfailGraceDeadlineMs = minOf(
                                deadlineMs, saturatingAdd(monotonicNowMs(), SERVFAIL_RACE_GRACE_MS)
                            )
                        }
                    }
                    else -> if (firstError == null) firstError = "Upstream rcode=$rcode"
                }
            }

            servfailFallback?.let { fallback ->
                if (cacheResults) {
                    responseCache.putServfail(queryKey, SERVFAIL_CACHE_TTL_SECONDS, cacheGeneration)
                }
                return DnsQueryResult(true, fallback.result.responseBytes, fallback.elapsedMs, null)
            }
            val error = when {
                isShutdown -> "Executor is shut down"
                monotonicNowMs() >= deadlineMs -> "Upstream deadline exceeded"
                else -> firstError ?: "All DNS queries failed"
            }
            if (cacheResults && !isShutdown) {
                responseCache.putServfail(queryKey, SERVFAIL_CACHE_TTL_SECONDS, cacheGeneration)
            }
            return DnsQueryResult(false, null, 0, error)
        } finally {
            legs.forEach { it.cancel() }
            outcomes.close()
        }
    }

    private fun queryPlainDns(
        request: ByteArray,
        requestOffset: Int,
        requestLength: Int,
        serverAddress: String,
        deadlineMs: Long,
        raceJob: Job?
    ): DnsQueryResult {
        ensureDeadline(deadlineMs, raceJob)
        val endpoint = resolveServerEndpoint(serverAddress, deadlineMs, raceJob)
        val wrapper = acquireUdpSocket(serverAddress, endpoint)
        return try {
            ensureDeadline(deadlineMs, raceJob)
            wrapper.requestPacket.setData(request, requestOffset, requestLength)
            wrapper.socket.send(wrapper.requestPacket)
            if (monotonicNowMs() >= deadlineMs) return DnsQueryResult(false, null, 0, "Timeout")
            receiveMatchingResponse(wrapper, request, requestOffset, requestLength, deadlineMs, raceJob)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wrapper.isValid = false
            closeUdpSocket(wrapper)
            invalidateServerEndpoint(serverAddress, endpoint)
            DnsQueryResult(false, null, 0, e.message)
        } finally {
            // Normal cancellation returns a healthy socket to its CURRENT pool.
            releaseUdpSocket(wrapper)
        }
    }

    private fun isRaceCancelled(raceJob: Job?): Boolean =
        raceJob?.isActive == false || isShutdown || Thread.currentThread().isInterrupted

    private fun ensureDeadline(deadlineMs: Long, raceJob: Job?) {
        if (isRaceCancelled(raceJob)) throw CancellationException("DNS query cancelled")
        if (monotonicNowMs() >= deadlineMs) throw SocketTimeoutException("DNS query timeout")
    }

    private fun receiveMatchingResponse(
        wrapper: ReusableUdpSocket,
        request: ByteArray,
        requestOffset: Int,
        requestLength: Int,
        deadlineMs: Long,
        raceJob: Job?
    ): DnsQueryResult {
        val buffer = wrapper.responseBuffer
        val responsePacket = wrapper.responsePacket
        val startMs = monotonicNowMs()
        while (true) {
            if (isRaceCancelled(raceJob)) return DnsQueryResult(false, null, 0, "Cancelled")
            val now = monotonicNowMs()
            val remainingMs = deadlineMs - now
            if (remainingMs <= 0L) return DnsQueryResult(false, null, 0, "Timeout")
            val sliceMs = if (now - startMs < CANCEL_FAST_POLL_WINDOW_MS) {
                CANCEL_CHECK_INTERVAL_MS
            } else IDLE_CHECK_INTERVAL_MS
            wrapper.socket.soTimeout = remainingMs.coerceAtMost(sliceMs).coerceAtLeast(1L).toInt()
            responsePacket.setData(buffer, 0, buffer.size)
            responsePacket.length = buffer.size
            try {
                wrapper.socket.receive(responsePacket)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (!isExpectedResponseSource(responsePacket, wrapper.endpoint)) continue
            val length = responsePacket.length
            val responseBytes = buffer.copyOfRange(0, length)
            if (!isValidDnsResponse(request, requestOffset, requestLength, responseBytes)) continue
            return DnsQueryResult(
                true, responseBytes, 0, null, udpBufferSaturated = length >= buffer.size
            )
        }
    }

    /** One-shot TCP fallback uses the SAME absolute deadline as resolve/UDP/connect. */
    private fun queryTcpDns(
        request: ByteArray,
        requestOffset: Int,
        requestLength: Int,
        serverAddress: String,
        deadlineMs: Long,
        raceJob: Job?
    ): DnsQueryResult {
        var socket: Socket? = null
        return try {
            ensureDeadline(deadlineMs, raceJob)
            val endpoint = resolveServerEndpoint(serverAddress, deadlineMs, raceJob)
            ensureDeadline(deadlineMs, raceJob)
            socket = Socket()
            tcpSocketProtector?.invoke(socket)
            socket.tcpNoDelay = true
            val connectRemaining = remainingAtLeastOne(deadlineMs)
            socket.connect(
                InetSocketAddress(endpoint.address, endpoint.port),
                connectRemaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            )
            if (monotonicNowMs() >= deadlineMs || isRaceCancelled(raceJob)) {
                return DnsQueryResult(false, null, 0, "TCP timeout")
            }
            val out = socket.getOutputStream()
            val framed = ByteArray(2 + requestLength)
            framed[0] = ((requestLength shr 8) and 0xFF).toByte()
            framed[1] = (requestLength and 0xFF).toByte()
            System.arraycopy(request, requestOffset, framed, 2, requestLength)
            out.write(framed)
            out.flush()
            if (monotonicNowMs() >= deadlineMs) return DnsQueryResult(false, null, 0, "TCP timeout")

            val input = socket.getInputStream()
            val lengthBytes = ByteArray(2)
            if (!readTcpFully(input, lengthBytes, 0, 2, socket, deadlineMs, raceJob)) {
                return DnsQueryResult(false, null, 0, tcpReadFailure("TCP framing", raceJob, deadlineMs))
            }
            val responseLength = ((lengthBytes[0].toInt() and 0xFF) shl 8) or (lengthBytes[1].toInt() and 0xFF)
            if (responseLength < 12) return DnsQueryResult(false, null, 0, "Bad TCP DNS length")
            val responseBytes = ByteArray(responseLength)
            if (!readTcpFully(input, responseBytes, 0, responseLength, socket, deadlineMs, raceJob)) {
                return DnsQueryResult(false, null, 0, tcpReadFailure("TCP body", raceJob, deadlineMs))
            }
            if (!isValidDnsResponse(request, requestOffset, requestLength, responseBytes)) {
                return DnsQueryResult(false, null, 0, "Mismatched DNS response")
            }
            DnsQueryResult(true, responseBytes, 0, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            DnsQueryResult(false, null, 0, "TCP timeout")
        } catch (e: Exception) {
            DnsQueryResult(false, null, 0, e.message)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun tcpReadFailure(part: String, raceJob: Job?, deadlineMs: Long): String = when {
        isRaceCancelled(raceJob) -> "TCP cancelled"
        monotonicNowMs() >= deadlineMs -> "TCP timeout"
        else -> "$part EOF"
    }

    private fun readTcpFully(
        input: InputStream,
        target: ByteArray,
        offset: Int,
        length: Int,
        socket: Socket,
        deadlineMs: Long,
        raceJob: Job?
    ): Boolean {
        val startMs = monotonicNowMs()
        var read = 0
        while (read < length) {
            if (isRaceCancelled(raceJob)) return false
            val now = monotonicNowMs()
            val remainingMs = deadlineMs - now
            if (remainingMs <= 0L) return false
            val sliceMs = if (now - startMs < CANCEL_FAST_POLL_WINDOW_MS) {
                CANCEL_CHECK_INTERVAL_MS
            } else IDLE_CHECK_INTERVAL_MS
            socket.soTimeout = minOf(remainingMs, sliceMs).coerceAtLeast(1L).toInt()
            val n = try {
                input.read(target, offset + read, length - read)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (n < 0) return false
            read += n
        }
        return true
    }

    /**
     * InetAddress.getByName cannot be reliably interrupted. It runs on a
     * bounded executor and is awaited in deadline/cancellation slices. Concurrent
     * callers for the same server address share one resolution task (single-flight),
     * so a cold start or network change never spawns one blocking lookup per query.
     * A late resolution is discarded by the timed-out caller and performs no I/O.
     */
    private fun joinOrStartResolution(serverAddress: String, host: String): InFlightResolution =
        synchronized(poolLock) {
            if (isShutdown) throw IOException("Executor is shut down")
            val generation = socketGeneration
            val existing = resolutions[serverAddress]
            if (existing != null && existing.generation == generation) {
                existing
            } else {
                val job = InFlightResolution(generation)
                val task = object : FutureTask<InetAddress>(Callable { addressResolver(host) }) {
                    override fun done() {
                        resolutions.remove(serverAddress, job)
                    }
                }
                job.future = task
                resolutions[serverAddress] = job
                try {
                    resolutionPool.execute(task)
                } catch (e: Exception) {
                    resolutions.remove(serverAddress, job)
                    throw IOException("DNS resolution rejected", e)
                }
                job
            }
        }

    private fun resolveServerEndpoint(serverAddress: String, deadlineMs: Long, raceJob: Job?): ServerEndpoint {
        ensureDeadline(deadlineMs, raceJob)
        serverEndpoints[serverAddress]?.let { return it }
        if (isShutdown) throw IOException("Executor is shut down")
        val (host, port) = DnsServer.parseAddress(serverAddress)
            ?: throw IllegalArgumentException("Invalid DNS server address: $serverAddress")
        val resolution = joinOrStartResolution(serverAddress, host)
        val future = resolution.future ?: throw IOException("DNS resolution unavailable")
        try {
            while (true) {
                if (isRaceCancelled(raceJob)) throw CancellationException("DNS resolution cancelled")
                if (resolution.generation != socketGeneration) {
                    throw IOException("Network changed during DNS resolution")
                }
                val remaining = deadlineMs - monotonicNowMs()
                if (remaining <= 0L) throw SocketTimeoutException("DNS resolution timeout")
                val wait = minOf(remaining, CANCEL_CHECK_INTERVAL_MS).coerceAtLeast(1L)
                try {
                    val resolved = future.get(wait, TimeUnit.MILLISECONDS)
                    if (monotonicNowMs() >= deadlineMs || isShutdown) {
                        throw SocketTimeoutException("DNS resolution timeout")
                    }
                    // 代次检查与写入在 poolLock 内原子完成：切网在 poolLock 内清缓存
                    // 并推进代次，故迟到的旧解析不可能在新网络上复活旧端点。
                    return synchronized(poolLock) {
                        if (isShutdown) throw IOException("Executor is shut down")
                        if (resolution.generation != socketGeneration) {
                            throw IOException("Network changed during DNS resolution")
                        }
                        val endpoint = ServerEndpoint(resolved, port)
                        serverEndpoints.putIfAbsent(serverAddress, endpoint) ?: endpoint
                    }
                } catch (_: TimeoutException) {
                    // Poll cancellation and the unified absolute deadline.
                }
            }
        } catch (e: ExecutionException) {
            val cause = e.cause
            throw if (cause is Exception) cause else IOException("DNS resolution failed", e)
        }
    }

    private fun isExpectedResponseSource(packet: DatagramPacket, endpoint: ServerEndpoint): Boolean =
        packet.port == endpoint.port && packet.address == endpoint.address

    private fun isValidDnsResponse(
        request: ByteArray,
        requestOffset: Int,
        requestLength: Int,
        response: ByteArray
    ): Boolean {
        if (requestLength < 12 || response.size < 12) return false
        if (response[0] != request[requestOffset] || response[1] != request[requestOffset + 1]) return false
        if ((response[2].toInt() and 0x80) == 0) return false
        return dnsQuestionSectionMatches(request, requestOffset, requestLength, response)
    }

    /** Get/create only the pool for THIS endpoint and generation; never reuse an old address. */
    private fun poolFor(serverAddress: String, endpoint: ServerEndpoint): UdpSocketPool {
        synchronized(poolLock) {
            if (isShutdown) throw IOException("Executor is shut down")
            // 端点必须仍是缓存中的同一实例：切网/失效后迟到的旧端点不得
            // 在新代次下新建连接池（其 IP 可能只属于旧网络）。
            if (serverEndpoints[serverAddress] !== endpoint) {
                throw IOException("Server endpoint changed")
            }
            val generation = socketGeneration
            val existing = udpSocketPools[serverAddress]
            if (existing != null &&
                (existing.generation != generation || existing.endpoint != endpoint || existing.closed)
            ) {
                retirePoolLocked(serverAddress, existing)
            }
            return udpSocketPools.getOrPut(serverAddress) {
                UdpSocketPool(serverAddress, endpoint, generation)
            }
        }
    }

    private fun acquireUdpSocket(serverAddress: String, endpoint: ServerEndpoint): ReusableUdpSocket {
        val pool = poolFor(serverAddress, endpoint)
        synchronized(poolLock) {
            while (true) {
                val wrapper = pool.sockets.poll() ?: break
                if (!pool.closed && !isShutdown && wrapper.generation == socketGeneration &&
                    wrapper.endpoint == endpoint && wrapper.isValid
                ) {
                    return wrapper
                }
                closeUdpSocket(wrapper)
            }
        }
        return createUdpSocket(pool)
    }

    private fun createUdpSocket(pool: UdpSocketPool): ReusableUdpSocket {
        if (isShutdown) throw IOException("Executor is shut down")
        val socket = DatagramSocket()
        try {
            socketProtector?.invoke(socket)
            socket.connect(pool.endpoint.address, pool.endpoint.port)
            val wrapper = ReusableUdpSocket(socket, pool)
            synchronized(poolLock) {
                if (isShutdown || pool.closed || pool.generation != socketGeneration ||
                    udpSocketPools[pool.serverAddress] !== pool
                ) {
                    closeUdpSocket(wrapper)
                    throw IOException("Socket pool changed during connect")
                }
            }
            return wrapper
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun releaseUdpSocket(wrapper: ReusableUdpSocket) {
        if (!wrapper.isValid) {
            closeUdpSocket(wrapper)
            return
        }
        if (!offerUdpSocket(wrapper)) closeUdpSocket(wrapper)
    }

    /** Atomic with network/shutdown retirement, so no wrapper can leak into a detached pool. */
    private fun offerUdpSocket(wrapper: ReusableUdpSocket): Boolean {
        synchronized(poolLock) {
            val pool = wrapper.pool
            if (!isShutdown && !pool.closed && wrapper.isValid &&
                pool.generation == socketGeneration && udpSocketPools[pool.serverAddress] === pool &&
                pool.sockets.offer(wrapper)
            ) {
                return true
            }
        }
        return false
    }

    private fun invalidateServerEndpoint(serverAddress: String, endpoint: ServerEndpoint) {
        serverEndpoints.remove(serverAddress, endpoint)
        synchronized(poolLock) {
            val pool = udpSocketPools[serverAddress]
            if (pool?.endpoint == endpoint) retirePoolLocked(serverAddress, pool)
        }
    }

    /** Removes deleted servers and closes their idle sockets; active wrappers close on release. */
    fun pruneServers(servers: Collection<DnsServer>) {
        val retained = servers.mapTo(HashSet()) { it.address }
        synchronized(poolLock) {
            val removed = udpSocketPools.keys.filter { it !in retained }
            removed.forEach { key ->
                udpSocketPools[key]?.let { retirePoolLocked(key, it) }
            }
            serverEndpoints.keys.removeIf { it !in retained }
            resolutions.keys.removeIf { it !in retained }
        }
    }

    /** Alias suitable for repository update callbacks. */
    fun updateServers(servers: Collection<DnsServer>) = pruneServers(servers)

    private fun retirePoolLocked(key: String, pool: UdpSocketPool) {
        if (udpSocketPools[key] === pool) udpSocketPools.remove(key)
        pool.closed = true
        while (true) closeUdpSocket(pool.sockets.poll() ?: break)
    }

    private fun closeUdpSocket(wrapper: ReusableUdpSocket) {
        wrapper.isValid = false
        try {
            wrapper.socket.close()
        } catch (_: Exception) {
        }
    }

    private fun patchResponseForClient(
        response: ByteArray,
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int
    ): ByteArray? {
        val patched = response.copyOf()
        return if (patchDnsResponseForClient(patched, 0, patched.size, query, queryOffset, queryLength)) {
            patched
        } else null
    }

    private fun DnsQueryResult.forClient(
        query: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        responseTime: Long,
        patchResponse: Boolean
    ): DnsQueryResult {
        val response = responseBytes
        if (!success || response == null) return copy(responseTime = responseTime)
        if (!patchResponse) return copy(responseTime = responseTime)
        val patched = patchResponseForClient(response, query, queryOffset, queryLength)
            ?: return DnsQueryResult(false, null, responseTime, "Client question mismatch")
        return copy(responseBytes = patched, responseTime = responseTime)
    }

    /**
     * Permanent executor shutdown: cancels refreshes, race legs and all callers,
     * rejects new queries/prewarm/sockets, and closes every pool. Idempotent.
     */
    fun shutdown() {
        synchronized(poolLock) {
            if (isShutdown) return
            isShutdown = true
            udpSocketPools.toMap().forEach { (key, pool) -> retirePoolLocked(key, pool) }
            serverEndpoints.clear()
            resolutions.clear()
        }
        if (ownsResolutionExecutor) resolutionPool.shutdownNow()
        activeCallers.forEach { it.cancel() }
        activeCallers.clear()
        refreshScope.cancel()
        raceScope.cancel()
        synchronized(refreshGuardLock) { lastRefreshMs.clear() }
        responseCache.clear()
        inFlightQueries.values.forEach { it.cancel() }
        inFlightQueries.clear()
    }

    fun clearResponseCache() {
        responseCache.clear()
        inFlightQueries.clear()
        synchronized(refreshGuardLock) { lastRefreshMs.clear() }
    }

    /**
     * Default-network transition: retain positive/negative entries for stale
     * serving, but clear SERVFAIL markers because the new route may be healthy.
     * Old connected UDP pools/endpoints are retired atomically.
     */
    fun onDefaultNetworkChanged() {
        inFlightQueries.clear()
        // Keep existing entries for stale-serve, but reject late writes from races
        // that started on the previous network generation.
        responseCache.advanceGeneration()
        responseCache.clearServfailMarkers()
        synchronized(poolLock) {
            socketGeneration++
            udpSocketPools.toMap().forEach { (key, pool) -> retirePoolLocked(key, pool) }
            serverEndpoints.clear()
            resolutions.clear()
        }
    }

    private fun remainingAtLeastOne(deadlineMs: Long): Long =
        (deadlineMs - monotonicNowMs()).coerceAtLeast(1L)

    private fun saturatingAdd(value: Long, delta: Long): Long =
        if (Long.MAX_VALUE - value < delta) Long.MAX_VALUE else value + delta
}

data class DnsQueryResult(
    val success: Boolean,
    val responseBytes: ByteArray?,
    val responseTime: Long,
    val error: String?,
    val fromCache: Boolean = false,
    val stale: Boolean = false,
    /** Positive answer or NXDOMAIN whose CNAME chain hits the blocklist. */
    val blocked: Boolean = false,
    /** UDP datagram filled the receive buffer and must be retried over TCP. */
    val udpBufferSaturated: Boolean = false
)
