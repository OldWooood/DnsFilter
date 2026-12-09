package com.deatrg.dnsfilter.data.worker

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class BlocklistUpdateAlarmSchedulerTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun beforeNoonSchedulesSameDay() {
        val now = ZonedDateTime.of(2026, 7, 11, 9, 30, 0, 0, zone)

        val next = BlocklistUpdateAlarmScheduler.nextUpdateTime(now)

        assertEquals(ZonedDateTime.of(2026, 7, 11, 12, 0, 0, 0, zone), next)
    }

    @Test
    fun afterNoonSchedulesNextDay() {
        val now = ZonedDateTime.of(2026, 7, 11, 18, 0, 0, 0, zone)

        val next = BlocklistUpdateAlarmScheduler.nextUpdateTime(now)

        assertEquals(ZonedDateTime.of(2026, 7, 12, 12, 0, 0, 0, zone), next)
    }

    @Test
    fun justBeforeNoonSchedulesSameDay() {
        val now = ZonedDateTime.of(2026, 7, 11, 11, 59, 59, 0, zone)

        val next = BlocklistUpdateAlarmScheduler.nextUpdateTime(now)

        assertEquals(ZonedDateTime.of(2026, 7, 11, 12, 0, 0, 0, zone), next)
    }

    @Test
    fun newYearsEveAfterNoonSchedulesNewYearsDay() {
        val now = ZonedDateTime.of(2026, 12, 31, 13, 0, 0, 0, zone)

        val next = BlocklistUpdateAlarmScheduler.nextUpdateTime(now)

        assertEquals(ZonedDateTime.of(2027, 1, 1, 12, 0, 0, 0, zone), next)
    }

    @Test
    fun retryDelayBacksOffAndCapsAtOneHour() {
        assertEquals(15 * 60_000L, BlocklistUpdateAlarmScheduler.retryDelayMs(0))
        assertEquals(30 * 60_000L, BlocklistUpdateAlarmScheduler.retryDelayMs(1))
        assertEquals(60 * 60_000L, BlocklistUpdateAlarmScheduler.retryDelayMs(2))
        // 超过表范围的尝试号钳制在封顶值，不再增长。
        assertEquals(60 * 60_000L, BlocklistUpdateAlarmScheduler.retryDelayMs(5))
    }

    @Test
    fun exactlyAtNoonSchedulesNextDay() {
        val now = ZonedDateTime.of(2026, 7, 11, 12, 0, 0, 0, zone)

        val next = BlocklistUpdateAlarmScheduler.nextUpdateTime(now)

        assertEquals(ZonedDateTime.of(2026, 7, 12, 12, 0, 0, 0, zone), next)
    }
}
