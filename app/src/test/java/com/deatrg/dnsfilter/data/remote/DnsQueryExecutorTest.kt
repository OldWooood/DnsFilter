package com.deatrg.dnsfilter.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Executor 基础路径单测：不触网的部分（缓存键、空服务器、停机/失效安全性）。
 * 真实竞速/socket 行为需要回环 UDP 服务器或仪器测试，见审计建议。
 */
class DnsQueryExecutorTest {

    private lateinit var executor: DnsQueryExecutor

    @Before
    fun setUp() {
        // 生产默认时钟为 SystemClock.elapsedRealtimeNanos（JVM 桩不可用），单测注入时钟。
        executor = DnsQueryExecutor(monotonicClock = { System.nanoTime() / 1_000_000L })
    }

    @After
    fun tearDown() {
        executor.shutdown()
    }

    @Test
    fun cacheKeyCombinesDomainQtypeAndQclass() {
        assertEquals("example.com:1:1", executor.cacheKeyFor("example.com", 1, 1))
        assertEquals("example.com:28:1", executor.cacheKeyFor("example.com", 28, 1))
        assertEquals("example.com:16:3", executor.cacheKeyFor("example.com", 16, 3))
    }

    @Test
    fun queryWithoutServersFailsFastWithoutNetwork() = runBlocking {
        val result = executor.query(
            domain = "example.com",
            servers = emptyList(),
            query = ByteArray(17),
            queryOffset = 0,
            queryLength = 17,
            qtype = 1,
            qclass = 1
        )

        assertFalse(result.success)
        assertNull(result.responseBytes)
        assertEquals("No DNS servers configured", result.error)
    }

    @Test
    fun prewarmWithNoServersCompletes() = runBlocking {
        executor.prewarm(emptyList())
        // 无断言：能正常完成即通过（不抛异常）。
        assertTrue(true)
    }

    @Test
    fun shutdownClearAndNetworkChangeAreSafeWhenIdle() {
        // 空闲状态下反复停机/清缓存/切网不应抛异常或挂死。
        executor.clearResponseCache()
        executor.onDefaultNetworkChanged()
        executor.shutdown()
        executor.shutdown()
        executor.clearResponseCache()
        executor.onDefaultNetworkChanged()
    }
}
