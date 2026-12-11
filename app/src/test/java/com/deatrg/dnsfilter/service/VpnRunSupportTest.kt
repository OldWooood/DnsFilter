package com.deatrg.dnsfilter.service

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRunSupportTest {

    @Test
    fun repeatedStopIsIdempotentAndRestartHasIndependentState() {
        val firstRun = VpnRunState()

        assertTrue(firstRun.isRunning)
        assertTrue(firstRun.requestStop())
        assertFalse(firstRun.isRunning)
        assertFalse(firstRun.requestStop())
        firstRun.completeStop()
        firstRun.completeStop()
        assertFalse(firstRun.isRunning)

        val secondRun = VpnRunState()
        assertTrue(secondRun.isRunning)
        assertFalse(firstRun.isRunning)
        assertTrue(secondRun.requestStop())
        assertFalse(secondRun.requestStop())
    }

    @Test
    fun queuedPacketsAreDrainedExactlyOnceAfterQueueCloses() = runTest {
        val upstream = Channel<ByteArray>(8)
        val responses = Channel<ByteArray>(8)
        val upstreamPackets = List(4) { ByteArray(1) { it.toByte() } }
        val responsePackets = List(3) { ByteArray(1) { (it + 10).toByte() } }
        upstreamPackets.forEach { upstream.send(it) }
        responsePackets.forEach { responses.send(it) }
        upstream.close()
        responses.close()
        val recycled = mutableListOf<ByteArray>()

        assertEquals(4, PacketQueueCleanup.drain(upstream, { it }, recycled::add))
        assertEquals(3, PacketQueueCleanup.drain(responses, { it }, recycled::add))
        assertEquals(0, PacketQueueCleanup.drain(upstream, { it }, recycled::add))

        assertEquals(upstreamPackets + responsePackets, recycled)
        assertEquals(7, recycled.distinctBy { System.identityHashCode(it) }.size)
    }

    @Test
    fun cnameVerdictIsInvalidatedByRulesVersionEvenWithoutCollector() {
        val cache = CnameVerdictCache()
        cache.remember(
            domain = "ads.example",
            ttlSeconds = 300,
            nowMs = 1_000,
            queryRulesVersion = 7,
            currentRulesVersion = 7
        )
        assertTrue(cache.isBlocked("ads.example", rulesVersion = 7, nowMs = 2_000))

        assertFalse(cache.isBlocked("ads.example", rulesVersion = 8, nowMs = 2_000))
        assertFalse(cache.isBlocked("ads.example", rulesVersion = 7, nowMs = 2_000))
        assertFalse(cache.isBlocked("ads.example", rulesVersion = 8, nowMs = 2_000))
    }

    @Test
    fun oldQueryCannotRepopulateNewRulesGeneration() {
        val cache = CnameVerdictCache()
        cache.remember("old.example", 300, 0, queryRulesVersion = 1, currentRulesVersion = 1)
        cache.updateRulesVersion(2)
        cache.remember("new.example", 300, 0, queryRulesVersion = 2, currentRulesVersion = 2)

        // Completion from the old generation must neither insert itself nor clear
        // valid entries that already belong to the current generation.
        cache.remember("stale.example", 300, 0, queryRulesVersion = 1, currentRulesVersion = 2)
        // A reader that captured v1 before publication must not roll the cache back.
        assertFalse(cache.isBlocked("stale-reader.example", rulesVersion = 1, nowMs = 1))

        assertFalse(cache.isBlocked("stale.example", rulesVersion = 2, nowMs = 1))
        assertFalse(cache.isBlocked("old.example", rulesVersion = 2, nowMs = 1))
        assertTrue(cache.isBlocked("new.example", rulesVersion = 2, nowMs = 1))
    }

    @Test
    fun emptyRulesPublicationAndStopBothInvalidateVerdicts() {
        val cache = CnameVerdictCache()
        cache.remember("ads.example", 300, 0, queryRulesVersion = 3, currentRulesVersion = 3)
        cache.updateRulesVersion(4) // An empty published rule set still increments the version.
        assertFalse(cache.isBlocked("ads.example", rulesVersion = 4, nowMs = 1))

        cache.remember("ads.example", 300, 0, queryRulesVersion = 4, currentRulesVersion = 4)
        cache.clear()
        assertFalse(cache.isBlocked("ads.example", rulesVersion = 4, nowMs = 1))
    }

    @Test
    fun cnameVerdictStillExpiresWithinSameGeneration() {
        val cache = CnameVerdictCache()
        cache.remember("ads.example", 60, 1_000, queryRulesVersion = 1, currentRulesVersion = 1)

        assertTrue(cache.isBlocked("ads.example", rulesVersion = 1, nowMs = 60_999))
        assertFalse(cache.isBlocked("ads.example", rulesVersion = 1, nowMs = 61_000))
    }
}
