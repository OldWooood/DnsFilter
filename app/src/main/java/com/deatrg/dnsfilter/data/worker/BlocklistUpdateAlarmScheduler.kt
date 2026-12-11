package com.deatrg.dnsfilter.data.worker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.time.ZonedDateTime

class BlocklistUpdateAlarmScheduler(context: Context) {

    companion object {
        const val ACTION_UPDATE_BLOCKLISTS = "com.deatrg.dnsfilter.UPDATE_BLOCKLISTS"
        const val EXTRA_ATTEMPT = "com.deatrg.dnsfilter.extra.ATTEMPT"

        /**
         * 自动更新失败后的最大重试次数（不含首次尝试）：attempt 编号从 0 开始，
         * 失败且 attempt < 本值时排一次重试，总尝试至多 MAX_REFRESH_ATTEMPTS+1 次。
         */
        const val MAX_REFRESH_ATTEMPTS = 3

        private const val REQUEST_CODE = 2001
        private const val REQUEST_CODE_RETRY = 2002
        private const val UPDATE_HOUR = 12

        /** 第 [failedAttempt] 次尝试失败后的重试间隔：15 分钟起，封顶 60 分钟指数退避。 */
        internal fun retryDelayMs(failedAttempt: Int): Long = when (failedAttempt) {
            0 -> 15 * 60_000L
            1 -> 30 * 60_000L
            else -> 60 * 60_000L
        }

        internal fun nextUpdateTime(now: ZonedDateTime): ZonedDateTime {
            var next = now.toLocalDate()
                .atTime(UPDATE_HOUR, 0)
                .atZone(now.zone)
            if (!next.isAfter(now)) {
                next = now.toLocalDate()
                    .plusDays(1)
                    .atTime(UPDATE_HOUR, 0)
                    .atZone(now.zone)
            }
            return next
        }
    }

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)

    fun scheduleNext() {
        val pendingIntent = updatePendingIntent()
        val triggerAtMillis = nextUpdateTime(ZonedDateTime.now()).toInstant().toEpochMilli()

        // A daily blocklist refresh does not need exact-alarm special access. This API can
        // still wake the app from idle, while Android may batch it slightly for battery life.
        alarmManager.cancel(pendingIntent)
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMillis,
            pendingIntent
        )
    }

    /**
     * 排一次重试。[failedAttempt] 为刚失败的尝试编号，重试以 failedAttempt+1 回调
     * （通过 [EXTRA_ATTEMPT] 携带）。使用独立 request code，避免取消/顶掉正午主闹钟。
     */
    fun scheduleRetry(failedAttempt: Int) {
        val pendingIntent = retryPendingIntent(failedAttempt + 1)
        // 重试退避是相对时长，必须使用不受用户修改墙上时钟影响的 elapsed realtime。
        val triggerAtMillis = SystemClock.elapsedRealtime() + retryDelayMs(failedAttempt)
        alarmManager.cancel(pendingIntent)
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAtMillis,
            pendingIntent
        )
    }

    /** 刷新成功（或确认无需刷新）时取消尚待触发的重试。PendingIntent 相等性忽略 extras。 */
    fun cancelRetries() {
        alarmManager.cancel(retryPendingIntent(attempt = 0))
    }

    private fun retryPendingIntent(attempt: Int): PendingIntent {
        val intent = Intent(appContext, BlocklistUpdateAlarmReceiver::class.java).apply {
            action = ACTION_UPDATE_BLOCKLISTS
            putExtra(EXTRA_ATTEMPT, attempt)
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE_RETRY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updatePendingIntent(): PendingIntent {
        val intent = Intent(appContext, BlocklistUpdateAlarmReceiver::class.java).apply {
            action = ACTION_UPDATE_BLOCKLISTS
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
