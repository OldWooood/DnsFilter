package com.deatrg.dnsfilter.data.remote

import com.deatrg.dnsfilter.domain.model.DnsServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real loopback UDP/TCP coverage for racing, pooling, validation and cache semantics. */
class DnsQueryExecutorLoopbackTest {
    private val executors = mutableListOf<DnsQueryExecutor>()
    private val servers = mutableListOf<LoopbackDnsServer>()
    private val resolutionExecutors = mutableListOf<ExecutorService>()

    @After
    fun tearDown() {
        executors.forEach { it.shutdown() }
        servers.forEach { it.close() }
        resolutionExecutors.forEach { it.shutdownNow() }
    }

    private fun executor(
        addressResolver: (String) -> InetAddress = InetAddress::getByName,
        resolutionExecutor: ExecutorService? = null
    ): DnsQueryExecutor {
        if (resolutionExecutor != null) resolutionExecutors += resolutionExecutor
        return DnsQueryExecutor(
            monotonicClock = { System.nanoTime() / 1_000_000L },
            addressResolver = addressResolver,
            resolutionExecutor = resolutionExecutor ?: Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "test-dns-resolution").apply { isDaemon = true }
            }.also { resolutionExecutors += it }
        ).also { executors += it }
    }

    private fun server(
        bindAddress: String = "127.0.0.1",
        port: Int = 0,
        handler: (request: ByteArray, tcp: Boolean) -> ByteArray?
    ): LoopbackDnsServer = LoopbackDnsServer(bindAddress, port, handler).also { servers += it }

    private fun DnsQueryExecutor.resolve(server: LoopbackDnsServer): DnsServer =
        DnsServer(server.toString(), "loopback", server.address)

    @Test
    fun firstSuccessfulServerWinsWithoutWaitingForSlowLeg() = runBlocking {
        val slow = server { request, _ ->
            Thread.sleep(800)
            answer(request)
        }
        val fast = server { request, _ ->
            Thread.sleep(30)
            answer(request)
        }
        val executor = executor()
        val start = System.nanoTime()

        val result = executor.query(
            "example.com", listOf(executor.resolve(slow), executor.resolve(fast)),
            query("example.com"), 0, query("example.com").size, timeoutMs = 1_000
        )

        assertTrue(result.success)
        assertEquals(DNS_RCODE_NOERROR, result.responseBytes?.let(::dnsResponseRcode))
        assertTrue((System.nanoTime() - start) / 1_000_000L < 600L)
    }

    @Test
    fun servfailWaitsForHealthyServerInsideGraceWindow() = runBlocking {
        val failed = server { request, _ -> errorResponse(request, DNS_RCODE_SERVFAIL) }
        val healthy = server { request, _ ->
            Thread.sleep(100)
            answer(request)
        }
        val executor = executor()
        val request = query("example.com")

        val result = executor.query(
            "example.com", listOf(executor.resolve(failed), executor.resolve(healthy)),
            request, 0, request.size, timeoutMs = 1_000
        )

        assertTrue(result.success)
        assertEquals(DNS_RCODE_NOERROR, result.responseBytes?.let(::dnsResponseRcode))
        assertEquals(1, dnsResponseAnswerCount(result.responseBytes!!))
    }

    @Test
    fun truncatedUdpResponseFallsBackToTcp() = runBlocking {
        val upstream = server { request, tcp ->
            if (tcp) answer(request) else truncated(request)
        }
        val executor = executor()
        val request = query("example.com")

        val result = executor.query(
            "example.com", listOf(executor.resolve(upstream)), request, 0, request.size
        )

        assertTrue(result.success)
        assertEquals(1, upstream.udpRequests.get())
        assertEquals(1, upstream.tcpRequests.get())
        assertEquals(1, dnsResponseAnswerCount(result.responseBytes!!))
    }

    @Test
    fun concurrentHostnameResolutionsShareOneLookup() = runBlocking {
        val upstream = server { request, _ -> answer(request) }
        val resolutionCount = AtomicInteger()
        val resolutionPool = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "test-dns-resolution").apply { isDaemon = true }
        }
        val executor = executor(
            addressResolver = {
                resolutionCount.incrementAndGet()
                Thread.sleep(150)
                InetAddress.getByName("127.0.0.1")
            },
            resolutionExecutor = resolutionPool
        )
        val dnsServer = listOf(DnsServer("host", "host", "upstream.test:${upstream.port}"))
        val requests = (1..4).map { index ->
            val domain = "host$index.example"
            domain to query(domain, transactionId = 0x1100 + index)
        }
        val pending = requests.map { (domain, request) ->
            async(Dispatchers.Default) {
                executor.query(domain, dnsServer, request, 0, request.size, timeoutMs = 2_000)
            }
        }

        pending.forEach { assertTrue(it.await().success) }
        assertEquals(1, resolutionCount.get())
        assertEquals(4, upstream.udpRequests.get())
    }

    @Test
    fun failedHostnameResolutionIsRetriedByNextQuery() = runBlocking {
        val upstream = server { request, _ -> answer(request) }
        val attempts = AtomicInteger()
        val executor = executor(addressResolver = {
            if (attempts.incrementAndGet() == 1) throw UnknownHostException("temporary failure")
            InetAddress.getByName("127.0.0.1")
        })
        val dnsServer = listOf(DnsServer("host", "host", "upstream.test:${upstream.port}"))
        val firstRequest = query("example.com")
        val first = executor.query(
            "example.com", dnsServer, firstRequest, 0, firstRequest.size, timeoutMs = 1_000
        )
        assertFalse(first.success)

        val secondRequest = query("second.example", transactionId = 0x2222)
        val second = executor.query(
            "second.example", dnsServer, secondRequest, 0, secondRequest.size, timeoutMs = 1_000
        )
        assertTrue(second.success)
        assertEquals(2, attempts.get())
    }

    @Test
    fun cachedServeReusesScratchWithoutLeakingPreviousQuestion() = runBlocking {
        val upstream = server { request, _ -> answer(request) }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        val seed = query("example.com", transactionId = 0x1111)
        assertTrue(executor.query("example.com", dnsServer, seed, 0, seed.size).success)

        val first = query("ExAmPlE.com", transactionId = 0x2222)
        val second = query("eXaMpLe.COM", transactionId = 0x3333)
        val firstBuffer = ByteArray(512).also { first.copyInto(it) }
        val secondBuffer = ByteArray(512).also { second.copyInto(it) }
        val firstLength = executor.serveCachedResponseForClient(
            "example.com:1:1", firstBuffer, 0, first.size,
            firstBuffer, 0, firstBuffer.size, "example.com", dnsServer, 1
        )
        val secondLength = executor.serveCachedResponseForClient(
            "example.com:1:1", secondBuffer, 0, second.size,
            secondBuffer, 0, secondBuffer.size, "example.com", dnsServer, 1
        )

        assertTrue(firstLength > 0 && secondLength > 0)
        assertArrayEquals(first.copyOfRange(12, first.size), firstBuffer.copyOfRange(12, first.size))
        assertArrayEquals(second.copyOfRange(12, second.size), secondBuffer.copyOfRange(12, second.size))
        assertEquals(1, upstream.udpRequests.get())
    }

    @Test
    fun inFlightWaiterGetsItsOwnTransactionAndQuestionCasing() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val upstream = server { request, _ ->
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            answer(request)
        }
        val executor = executor()
        val firstRequest = query("example.com", transactionId = 0x1111)
        val secondRequest = query("ExAmPlE.com", transactionId = 0x2222)

        val first = async(Dispatchers.Default) {
            executor.query("example.com", listOf(executor.resolve(upstream)), firstRequest, 0, firstRequest.size)
        }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        val second = async {
            executor.query("example.com", listOf(executor.resolve(upstream)), secondRequest, 0, secondRequest.size)
        }
        delay(120)
        assertEquals(1, upstream.udpRequests.get())
        release.countDown()

        val firstResult = withTimeout(2_000) { first.await() }
        val secondResult = withTimeout(2_000) { second.await() }
        assertTrue(firstResult.success)
        assertTrue(secondResult.success)
        val secondResponse = secondResult.responseBytes!!
        assertEquals(0x22, secondResponse[0].toInt() and 0xFF)
        assertEquals(0x22, secondResponse[1].toInt() and 0xFF)
        assertArrayEquals(
            secondRequest.copyOfRange(12, secondRequest.size),
            secondResponse.copyOfRange(12, secondRequest.size)
        )
        assertEquals(1, upstream.udpRequests.get())
    }

    @Test
    fun oneBrokenServerDoesNotFailHealthyRace() = runBlocking {
        val healthy = server { request, _ -> answer(request) }
        val executor = executor()
        val broken = DnsServer("broken", "broken", "not a valid host")
        val request = query("example.com")

        val result = executor.query(
            "example.com", listOf(broken, executor.resolve(healthy)), request, 0, request.size
        )

        assertTrue(result.success)
        assertEquals(1, upstreamAnswerCount(result))
    }

    @Test
    fun cancelledQueryReturnsUsableSocketAndNextQuerySucceeds() = runBlocking {
        val entered = CountDownLatch(1)
        val upstream = server { request, _ ->
            if (entered.count > 0L) {
                entered.countDown()
                null
            } else answer(request)
        }
        val executor = executor()
        val firstRequest = query("example.com")
        val pending = async(Dispatchers.Default) {
            executor.query("example.com", listOf(executor.resolve(upstream)), firstRequest, 0, firstRequest.size)
        }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        pending.cancel()
        withTimeout(1_000) { pending.join() }
        delay(100)

        val secondRequest = query("example.com", transactionId = 0x2222)
        val result = executor.query(
            "example.com", listOf(executor.resolve(upstream)), secondRequest, 0, secondRequest.size,
            skipCacheLookup = true
        )

        assertTrue(result.success)
        assertEquals(2, upstream.udpRequests.get())
    }

    @Test
    fun cacheRestoresQuestionWhileEdnsAndCdBypassSharing() = runBlocking {
        val upstream = server { request, _ ->
            if (request[10].toInt() != 0 || request[11].toInt() != 0 || request[3].toInt() and 0x10 != 0) {
                errorResponse(request, 3)
            } else answer(request)
        }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        val plain = query("example.com", transactionId = 0x1111)
        assertTrue(executor.query("example.com", dnsServer, plain, 0, plain.size).success)

        val mixed = query("ExAmPlE.com", transactionId = 0x2222)
        val cached = executor.query("example.com", dnsServer, mixed, 0, mixed.size)
        assertTrue(cached.fromCache)
        assertArrayEquals(mixed.copyOfRange(12, mixed.size), cached.responseBytes!!.copyOfRange(12, mixed.size))
        assertEquals(1, upstream.udpRequests.get())

        val directBuffer = ByteArray(512)
        mixed.copyInto(directBuffer)
        val served = executor.serveCachedResponseForClient(
            "example.com:1:1", directBuffer, 0, mixed.size,
            directBuffer, 0, directBuffer.size, "example.com", dnsServer, 1
        )
        assertTrue(served > 0)
        assertArrayEquals(mixed.copyOfRange(12, mixed.size), directBuffer.copyOfRange(12, mixed.size))

        val withOpt = withOpt(mixed, transactionId = 0x3333)
        val edns = executor.query("example.com", dnsServer, withOpt, 0, withOpt.size)
        assertFalse(edns.fromCache)
        assertEquals(3, dnsResponseRcode(edns.responseBytes!!))

        val cd = query("ExAmPlE.com", transactionId = 0x4444, checkingDisabled = true)
        val cdResult = executor.query("example.com", dnsServer, cd, 0, cd.size)
        assertFalse(cdResult.fromCache)
        assertEquals(3, dnsResponseRcode(cdResult.responseBytes!!))
        assertEquals(3, upstream.udpRequests.get())

        val ednsBuffer = withOpt.copyOf()
        assertEquals(
            DnsQueryExecutor.CACHED_SERVE_MISS,
            executor.serveCachedResponseForClient(
                "example.com:1:1", ednsBuffer, 0, ednsBuffer.size,
                ednsBuffer, 0, ednsBuffer.size, "example.com", dnsServer, 1
            )
        )
    }

    @Test
    fun malformedResourceRecordOnlyFailsThatLeg() = runBlocking {
        val malformed = server { request, _ -> malformedAnswer(request) }
        val healthy = server { request, _ ->
            Thread.sleep(40)
            answer(request)
        }
        val executor = executor()
        val request = query("example.com")

        val result = executor.query(
            "example.com", listOf(executor.resolve(malformed), executor.resolve(healthy)),
            request, 0, request.size
        )

        assertTrue(result.success)
        assertEquals(1, upstreamAnswerCount(result))
    }

    @Test
    fun nxdomainWithCnameCanBlockAndCanNegativeCacheWithSoa() = runBlocking {
        val upstream = server { request, _ -> nxdomainCname(request, withSoa = true) }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        val first = query("example.com")

        val blocked = executor.query(
            "example.com", dnsServer, first, 0, first.size,
            cnameBlocklistCheck = { it == "blocked.example" }
        )
        assertTrue(blocked.success)
        assertTrue(blocked.blocked)
        assertEquals(3, dnsResponseRcode(blocked.responseBytes!!))

        val second = query("example.com", transactionId = 0x2222)
        val negative = executor.query("example.com", dnsServer, second, 0, second.size)
        assertTrue(negative.success)
        assertFalse(negative.blocked)
        assertEquals(3, dnsResponseRcode(negative.responseBytes!!))

        val third = query("example.com", transactionId = 0x3333)
        val cached = executor.query("example.com", dnsServer, third, 0, third.size)
        assertTrue(cached.fromCache)
        assertEquals(1, dnsResponseAnswerCount(cached.responseBytes!!))
        assertEquals(2, upstream.udpRequests.get())
    }

    @Test
    fun negativeWithoutSoaIsReturnedButNotCached() = runBlocking {
        val upstream = server { request, _ -> nxdomainCname(request, withSoa = false) }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        repeat(2) { index ->
            val request = query("example.com", transactionId = index + 1)
            val result = executor.query("example.com", dnsServer, request, 0, request.size)
            assertTrue(result.success)
            assertFalse(result.fromCache)
            assertEquals(3, dnsResponseRcode(result.responseBytes!!))
        }
        assertEquals(2, upstream.udpRequests.get())
    }

    @Test
    fun unsolicitedOptIsServedOnceButNotStoredForPlainQueries() = runBlocking {
        val upstream = server { request, _ -> withOpt(answer(request), transactionId = 0x1234) }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))

        repeat(2) {
            val request = query("example.com")
            val result = executor.query("example.com", dnsServer, request, 0, request.size)
            assertTrue(result.success)
            assertFalse(result.fromCache)
        }
        assertEquals(2, upstream.udpRequests.get())
    }

    @Test
    fun responseAboveSingleEntryDeliveryBudgetIsNotCached() = runBlocking {
        val upstream = server { request, tcp ->
            if (tcp) answer(request, qtype = 16, rdata = ByteArray(9_000)) else truncated(request)
        }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        repeat(2) {
            val request = query("example.com", qtype = 16)
            val result = executor.query(
                "example.com", dnsServer, request, 0, request.size, qtype = 16, timeoutMs = 2_000
            )
            assertTrue(result.success)
            assertFalse(result.fromCache)
            assertTrue(result.responseBytes!!.size > 8 * 1024)
        }
        assertEquals(2, upstream.udpRequests.get())
        assertEquals(2, upstream.tcpRequests.get())
    }

    @Test
    fun blockedHostnameResolutionHonorsUnifiedDeadline() = runBlocking {
        val resolution = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "blocked-test-resolution").apply { isDaemon = true }
        }
        val executor = executor(
            addressResolver = {
                try {
                    Thread.sleep(3_000)
                } catch (_: InterruptedException) {
                    Thread.sleep(100)
                }
                InetAddress.getByName("127.0.0.1")
            },
            resolutionExecutor = resolution
        )
        val request = query("example.com")
        val start = System.nanoTime()

        val result = executor.query(
            "example.com",
            listOf(DnsServer("slow", "slow", "slow.test:1053")),
            request, 0, request.size, timeoutMs = 150
        )

        val elapsed = (System.nanoTime() - start) / 1_000_000L
        assertFalse(result.success)
        assertTrue("elapsed=$elapsed", elapsed < 1_000L)
        assertEquals("Upstream deadline exceeded", result.error)
    }

    @Test
    fun networkChangeUsesNewHostnameEndpointAndClearsOnlyFailureMarkers() = runBlocking {
        val second = server(bindAddress = "::1") { request, _ -> answer(request) }
        val first = server(bindAddress = "127.0.0.1", port = second.port) { request, _ -> answer(request) }
        var resolved = InetAddress.getByName("127.0.0.1")
        val resolutionCount = AtomicInteger()
        val executor = executor(addressResolver = {
            resolutionCount.incrementAndGet()
            resolved
        })
        val dnsServer = listOf(DnsServer("host", "host", "upstream.test:${first.port}"))
        val request = query("example.com")
        assertTrue(executor.query("example.com", dnsServer, request, 0, request.size).success)
        assertEquals(1, first.udpRequests.get())

        resolved = InetAddress.getByName("::1")
        executor.onDefaultNetworkChanged()
        val secondRequest = query("example.com", transactionId = 0x2222)
        assertTrue(executor.query("example.com", dnsServer, secondRequest, 0, secondRequest.size, skipCacheLookup = true).success)
        assertEquals(1, second.udpRequests.get())
        assertEquals(1, first.udpRequests.get())

        executor.pruneServers(emptyList())
        executor.updateServers(dnsServer)
        executor.prewarm(dnsServer, perServer = 1)
        assertTrue(resolutionCount.get() >= 2)
    }

    @Test
    fun networkChangeClearsServfailMarker() = runBlocking {
        val upstream = server { request, _ -> errorResponse(request, DNS_RCODE_SERVFAIL) }
        val executor = executor()
        val dnsServer = listOf(executor.resolve(upstream))
        val first = query("example.com")
        assertTrue(executor.query("example.com", dnsServer, first, 0, first.size, timeoutMs = 700).success)
        val second = query("example.com", transactionId = 0x2222)
        val cachedFailure = executor.query("example.com", dnsServer, second, 0, second.size)
        assertFalse(cachedFailure.success)
        assertEquals(1, upstream.udpRequests.get())

        executor.onDefaultNetworkChanged()
        val third = query("example.com", transactionId = 0x3333)
        val afterChange = executor.query("example.com", dnsServer, third, 0, third.size, timeoutMs = 700)
        assertTrue(afterChange.success)
        assertEquals(DNS_RCODE_SERVFAIL, dnsResponseRcode(afterChange.responseBytes!!))
        assertEquals(2, upstream.udpRequests.get())
    }

    @Test
    fun shutdownCancelsActiveRaceAndRejectsNewWork() = runBlocking {
        val entered = CountDownLatch(1)
        val upstream = server { _, _ ->
            entered.countDown()
            null
        }
        val executor = executor()
        val request = query("example.com")
        val pending = async(Dispatchers.Default) {
            executor.query("example.com", listOf(executor.resolve(upstream)), request, 0, request.size)
        }
        assertTrue(entered.await(1, TimeUnit.SECONDS))

        executor.shutdown()
        executor.shutdown()
        withTimeout(1_000) { pending.join() }
        assertTrue(pending.isCancelled)

        val after = try {
            executor.query("example.com", listOf(executor.resolve(upstream)), request, 0, request.size)
        } catch (_: CancellationException) {
            null
        }
        assertNotNull(after)
        assertFalse(after!!.success)
        executor.prewarm(listOf(executor.resolve(upstream)), perServer = 1)
    }

    private fun upstreamAnswerCount(result: DnsQueryResult): Int =
        dnsResponseAnswerCount(result.responseBytes!!) ?: -1

    private class LoopbackDnsServer(
        bindAddress: String,
        port: Int,
        private val handler: (ByteArray, Boolean) -> ByteArray?
    ) {
        private val bindInetAddress = InetAddress.getByName(bindAddress)
        private val tcpSocket = ServerSocket()
        private val udpSocket = DatagramSocket(null)
        val udpRequests = AtomicInteger()
        val tcpRequests = AtomicInteger()
        @Volatile private var closed = false

        init {
            tcpSocket.bind(InetSocketAddress(bindInetAddress, port))
            udpSocket.bind(InetSocketAddress(bindInetAddress, tcpSocket.localPort))
            Thread({ udpLoop() }, "loopback-dns-udp-$port").apply { isDaemon = true; start() }
            Thread({ tcpLoop() }, "loopback-dns-tcp-$port").apply { isDaemon = true; start() }
        }

        val port: Int get() = tcpSocket.localPort
        val address: String get() = "${bindInetAddress.hostAddress}:$port"

        private fun udpLoop() {
            val buffer = ByteArray(65_535)
            while (!closed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    udpSocket.receive(packet)
                    udpRequests.incrementAndGet()
                    val request = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val response = handler(request, false) ?: continue
                    udpSocket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                } catch (_: SocketException) {
                    if (closed) return
                } catch (_: Exception) {
                    if (closed) return
                }
            }
        }

        private fun tcpLoop() {
            while (!closed) {
                try {
                    val socket = tcpSocket.accept()
                    handleTcp(socket)
                } catch (_: SocketException) {
                    if (closed) return
                } catch (_: Exception) {
                    if (closed) return
                }
            }
        }

        private fun handleTcp(socket: Socket) {
            socket.use {
                tcpRequests.incrementAndGet()
                val input = it.getInputStream()
                val lengthBytes = ByteArray(2)
                if (!readFully(input, lengthBytes)) return
                val length = ((lengthBytes[0].toInt() and 0xFF) shl 8) or (lengthBytes[1].toInt() and 0xFF)
                val request = ByteArray(length)
                if (!readFully(input, request)) return
                val response = handler(request, true) ?: return
                val output = DataOutputStream(it.getOutputStream())
                output.writeShort(response.size)
                output.write(response)
                output.flush()
            }
        }

        private fun readFully(input: java.io.InputStream, target: ByteArray): Boolean {
            var offset = 0
            while (offset < target.size) {
                val read = input.read(target, offset, target.size - offset)
                if (read < 0) return false
                offset += read
            }
            return true
        }

        fun close() {
            closed = true
            try {
                udpSocket.close()
            } catch (_: Exception) {
            }
            try {
                tcpSocket.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private fun query(
            domain: String,
            transactionId: Int = 0x1234,
            qtype: Int = 1,
            checkingDisabled: Boolean = false
        ): ByteArray {
            val out = ByteArrayOutputStream()
            write16(out, transactionId)
            out.write(1)
            out.write(if (checkingDisabled) 0x10 else 0)
            write16(out, 1)
            write16(out, 0)
            write16(out, 0)
            write16(out, 0)
            writeName(out, domain)
            write16(out, qtype)
            write16(out, 1)
            return out.toByteArray()
        }

        private fun withOpt(query: ByteArray, transactionId: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(query)
            val bytes = out.toByteArray()
            bytes[0] = (transactionId ushr 8).toByte()
            bytes[1] = transactionId.toByte()
            bytes[11] = 1
            val result = ByteArrayOutputStream()
            result.write(bytes)
            result.write(0)
            write16(result, DNS_TYPE_OPT)
            write16(result, 1232)
            write32(result, 0x8000)
            write16(result, 0)
            return result.toByteArray()
        }

        private fun answer(
            request: ByteArray,
            qtype: Int = 1,
            rdata: ByteArray = byteArrayOf(1, 2, 3, 4)
        ): ByteArray = response(request, 0, listOf(Rr(qtype, 60, rdata)))

        private fun errorResponse(request: ByteArray, rcode: Int): ByteArray = response(request, rcode, emptyList())

        private fun truncated(request: ByteArray): ByteArray {
            val response = errorResponse(request, 0)
            response[2] = (response[2].toInt() or 0x02).toByte()
            return response
        }

        private fun malformedAnswer(request: ByteArray): ByteArray {
            val response = answer(request)
            // RDLENGTH extends beyond the datagram.
            val questionEnd = skipDnsName(response, 12, response.size)!! + 4
            response[questionEnd + 10] = 0x7F
            return response
        }

        private fun nxdomainCname(request: ByteArray, withSoa: Boolean): ByteArray {
            val target = ByteArrayOutputStream().also { writeName(it, "blocked.example") }.toByteArray()
            return response(
                request, 3, listOf(Rr(DNS_TYPE_CNAME, 60, target)),
                soaMinimum = if (withSoa) 60L else null
            )
        }

        private data class Rr(val type: Int, val ttl: Long, val rdata: ByteArray)

        private fun response(
            request: ByteArray,
            rcode: Int,
            answers: List<Rr>,
            soaMinimum: Long? = null
        ): ByteArray {
            val questionEnd = skipDnsName(request, 12, request.size)!! + 4
            val out = ByteArrayOutputStream()
            write16(out, ((request[0].toInt() and 0xFF) shl 8) or (request[1].toInt() and 0xFF))
            out.write(0x81)
            out.write(0x80 or rcode)
            write16(out, 1)
            write16(out, answers.size)
            write16(out, if (soaMinimum == null) 0 else 1)
            write16(out, 0)
            out.write(request, 12, questionEnd - 12)
            answers.forEach { rr -> writeRr(out, rr.type, rr.ttl, rr.rdata) }
            if (soaMinimum != null) {
                val soa = ByteArrayOutputStream()
                soa.write(0)
                soa.write(0)
                write32(soa, 1)
                write32(soa, 3600)
                write32(soa, 600)
                write32(soa, 604800)
                write32(soa, soaMinimum)
                writeRr(out, DNS_TYPE_SOA, soaMinimum, soa.toByteArray())
            }
            return out.toByteArray()
        }

        private fun writeRr(out: ByteArrayOutputStream, type: Int, ttl: Long, rdata: ByteArray) {
            write16(out, 0xC00C)
            write16(out, type)
            write16(out, 1)
            write32(out, ttl)
            write16(out, rdata.size)
            out.write(rdata)
        }

        private fun writeName(out: ByteArrayOutputStream, domain: String) {
            domain.split('.').forEach { label ->
                out.write(label.length)
                out.write(label.toByteArray(Charsets.US_ASCII))
            }
            out.write(0)
        }

        private fun write16(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun write32(out: ByteArrayOutputStream, value: Long) {
            out.write(((value ushr 24) and 0xFF).toInt())
            out.write(((value ushr 16) and 0xFF).toInt())
            out.write(((value ushr 8) and 0xFF).toInt())
            out.write((value and 0xFF).toInt())
        }
    }
}
