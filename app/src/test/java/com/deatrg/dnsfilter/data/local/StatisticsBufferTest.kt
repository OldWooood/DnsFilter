package com.deatrg.dnsfilter.data.local

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatisticsBufferTest {

    private val testScope = TestScope(StandardTestDispatcher())
    private lateinit var buffer: StatisticsBuffer

    @Before
    fun setUp() {
        buffer = StatisticsBuffer(testScope.backgroundScope)
    }

    @Test
    fun initialSnapshotIsZero() {
        val statistics = buffer.statistics.value
        assertEquals(0L, statistics.totalQueries)
        assertEquals(0L, statistics.blockedQueries)
        assertEquals(0L, statistics.allowedQueries)
        assertEquals(0L, statistics.averageResponseTime)
    }

    @Test
    fun snapshotPublishesOnlyAfterUiUpdateInterval() {
        buffer.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
        buffer.recordQuery(blocked = false, responseTime = 42)

        // 发布是节流的：窗口内计数已累加，但快照要等约 1 秒才发布。
        testScope.runCurrent()
        assertEquals(0L, buffer.statistics.value.totalQueries)

        testScope.advanceTimeBy(999)
        testScope.runCurrent()
        assertEquals(0L, buffer.statistics.value.totalQueries)

        testScope.advanceTimeBy(1)
        testScope.runCurrent()
        val published = buffer.statistics.value
        assertEquals(2L, published.totalQueries)
        assertEquals(1L, published.blockedQueries)
        assertEquals(1L, published.allowedQueries)
    }

    @Test
    fun averageResponseTimeExcludesCacheAndBlockedSamples() {
        buffer.recordQuery(blocked = false, responseTime = 100)
        buffer.recordQuery(blocked = false, responseTime = 9_999, includeInAvg = false)
        buffer.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
        buffer.recordQuery(blocked = false, responseTime = 300)

        testScope.advanceTimeBy(1_000)
        testScope.runCurrent()

        // 仅两次计入均值的样本参与平均：(100 + 300) / 2。
        assertEquals(200L, buffer.statistics.value.averageResponseTime)
    }

    @Test
    fun burstWithinWindowIsCoalescedIntoSinglePublish() {
        buffer.recordQuery(blocked = false, responseTime = 10)
        testScope.advanceTimeBy(500)
        // 窗口中途的记录不应各自再起一个一秒的发布定时；第一个窗口到期时一并发布。
        buffer.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)

        testScope.advanceTimeBy(500)
        testScope.runCurrent()
        assertEquals(2L, buffer.statistics.value.totalQueries)
        assertEquals(1L, buffer.statistics.value.blockedQueries)
    }

    @Test
    fun newWindowStartsAfterPreviousPublish() {
        buffer.recordQuery(blocked = false, responseTime = 10)
        testScope.advanceTimeBy(1_000)
        testScope.runCurrent()
        assertEquals(1L, buffer.statistics.value.totalQueries)

        buffer.recordQuery(blocked = false, responseTime = 10)
        testScope.runCurrent()
        // 新窗口内快照保持上一版，直到下一个间隔。
        assertEquals(1L, buffer.statistics.value.totalQueries)

        testScope.advanceTimeBy(1_000)
        testScope.runCurrent()
        assertEquals(2L, buffer.statistics.value.totalQueries)
    }

    @Test
    fun resetClearsCountersAndPublishesImmediately() {
        buffer.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
        buffer.recordQuery(blocked = false, responseTime = 50)
        testScope.advanceTimeBy(1_000)
        testScope.runCurrent()
        assertEquals(2L, buffer.statistics.value.totalQueries)

        buffer.reset()

        val published = buffer.statistics.value
        assertEquals(0L, published.totalQueries)
        assertEquals(0L, published.blockedQueries)
        assertEquals(0L, published.allowedQueries)
        assertEquals(0L, published.averageResponseTime)
    }
}
