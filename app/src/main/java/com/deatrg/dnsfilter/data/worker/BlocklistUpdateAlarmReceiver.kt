package com.deatrg.dnsfilter.data.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.data.remote.DomainFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BlocklistUpdateAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BlocklistUpdate"
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val scheduler = BlocklistUpdateAlarmScheduler(appContext)

        when (intent.action) {
            // 开机/更新/时间变更：先重排正午闹钟，再检查缓存是否已过期需要立即补跑
            // （设备在正午关机或离线时，仅重排要等到次日正午，规则会多过期一天）。
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                scheduler.scheduleNext()
                refreshAsync(appContext, scheduler, attempt = 0, onlyIfStale = true)
            }

            BlocklistUpdateAlarmScheduler.ACTION_UPDATE_BLOCKLISTS -> {
                // Schedule first so a process kill during a long download cannot lose the
                // following day's alarm.
                scheduler.scheduleNext()
                val attempt = intent.getIntExtra(BlocklistUpdateAlarmScheduler.EXTRA_ATTEMPT, 0)
                refreshAsync(appContext, scheduler, attempt = attempt, onlyIfStale = false)
            }
        }
    }

    /**
     * 异步刷新（goAsync + WakeLock）。[onlyIfStale] 为 true 时先检查任一列表是否
     * 缺缓存/已过期，不需要则直接结束。失败（无可用数据或抛异常）且未达重试上限时
     * 按退避间隔排下一次重试；成功则取消待发重试。
     */
    private fun refreshAsync(
        appContext: Context,
        scheduler: BlocklistUpdateAlarmScheduler,
        attempt: Int,
        onlyIfStale: Boolean
    ) {
        val pendingResult = goAsync()
        val powerManager = appContext.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DnsFilter:blocklist-update"
        ).apply {
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }

        CoroutineScope(
            Dispatchers.IO + SupervisorJob() +
                CoroutineExceptionHandler { _, e ->
                    AppLog.e(TAG, e) { "Uncaught exception in blocklist update" }
                }
        ).launch {
            var success = false
            try {
                ServiceLocator.init(appContext)
                val domainFilter = ServiceLocator.provideDomainFilter()
                when {
                    onlyIfStale && !domainFilter.isLoading.value && !isRefreshDue(domainFilter) -> {
                        AppLog.d(TAG) { "Blocklist cache still fresh; automatic update not needed" }
                        success = true
                    }
                    onlyIfStale && domainFilter.isLoading.value -> {
                        // 已有刷新在途：以非强制加载等待同一轮结果即可，不再排第二轮强制下载
                        // （两轮串行可能超过 10 分钟 WakeLock）。isRefreshDue 的配置同步
                        // 副作用在加载中会推进代次使在途轮失效，故此处同样跳过。
                        val result = ServiceLocator.provideFilterListRepository().loadFilterLists()
                        success = result.allListsRefreshed
                        AppLog.d(TAG) {
                            "Automatic blocklist refresh joined in-flight load " +
                                "(allListsRefreshed=$success hasUsableData=${result.hasUsableData})"
                        }
                    }
                    else -> {
                        // 正在刷新时等待同一 single-flight 结果，绝不盲目当成成功。
                        // 有旧缓存可用仍可能需要重试，因此只看 allListsRefreshed。
                        val result = ServiceLocator.provideFilterListRepository().refreshLists()
                        success = result.allListsRefreshed
                        AppLog.d(TAG) {
                            "Automatic blocklist refresh finished " +
                                "(allListsRefreshed=$success hasUsableData=${result.hasUsableData})"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Automatic blocklist refresh failed" }
            } finally {
                if (success) {
                    scheduler.cancelRetries()
                } else if (attempt < BlocklistUpdateAlarmScheduler.MAX_REFRESH_ATTEMPTS) {
                    scheduler.scheduleRetry(failedAttempt = attempt)
                    AppLog.d(TAG) { "Scheduled blocklist refresh retry after attempt $attempt" }
                }
                if (wakeLock.isHeld) wakeLock.release()
                pendingResult.finish()
            }
        }
    }

    /** 同步当前偏好中的启用列表并判断是否存在缺缓存/过期的列表（IO 线程调用）。 */
    private suspend fun isRefreshDue(domainFilter: DomainFilter): Boolean {
        val lists = ServiceLocator.providePreferencesManager().filterLists.first()
        domainFilter.updateFilterListsToLoad(lists)
        return domainFilter.hasStaleLists()
    }
}
