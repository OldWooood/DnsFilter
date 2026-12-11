package com.deatrg.dnsfilter.ui.screens.dashboard

import android.app.Application
import android.content.Intent
import android.net.VpnService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.data.local.StatisticsBuffer
import com.deatrg.dnsfilter.domain.model.DnsStatistics
import com.deatrg.dnsfilter.domain.repository.DnsServerRepository
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import com.deatrg.dnsfilter.service.DnsVpnService
import com.deatrg.dnsfilter.service.VpnStateHolder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** toggleVpn 失败时向 UI 报告的错误类型。 */
enum class VpnError {
    /** 没有启用的 DNS 服务器 */
    NoDnsServers,

    /** blocklist 数据不可用（下载失败且无缓存） */
    NoBlocklistData,

    /** VPN 启动失败或超时 */
    StartFailed,

    /** VPN 停止超时（状态未在限期内变为已停止） */
    StopFailed
}

/** 将 Android service Intent 发射隔离到生产实现，ViewModel 的启停编排可在 JVM 上测试。 */
interface VpnServiceIntentEmitter {
    fun emitStart()
    fun emitStop()
}

private class AndroidVpnServiceIntentEmitter(
    private val application: Application
) : VpnServiceIntentEmitter {
    override fun emitStart() {
        application.startForegroundService(
            Intent(application, DnsVpnService::class.java).apply {
                action = DnsVpnService.ACTION_START
            }
        )
    }

    override fun emitStop() {
        application.startService(
            Intent(application, DnsVpnService::class.java).apply {
                action = DnsVpnService.ACTION_STOP
            }
        )
    }
}

private enum class VpnWaitResult {
    Reached,
    StartFailed,
    TimedOut
}

class DashboardViewModel(
    application: Application,
    private val dnsServerRepository: DnsServerRepository,
    private val filterListRepository: FilterListRepository,
    private val statisticsBuffer: StatisticsBuffer,
    private val vpnState: VpnStateHolder,
    serviceIntentEmitter: VpnServiceIntentEmitter? = null,
    private val vpnStateTimeoutMs: Long = VPN_STATE_TIMEOUT_MS
) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "DashboardViewModel"
        private const val VPN_STATE_TIMEOUT_MS = 5000L

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
                DashboardViewModel(
                    application = app,
                    dnsServerRepository = ServiceLocator.provideDnsServerRepository(),
                    filterListRepository = ServiceLocator.provideFilterListRepository(),
                    statisticsBuffer = ServiceLocator.provideStatisticsBuffer(),
                    vpnState = ServiceLocator.provideVpnStateHolder()
                )
            }
        }
    }

    private val serviceIntentEmitter = serviceIntentEmitter
        ?: AndroidVpnServiceIntentEmitter(application)
    private val vpnToggleMutex = Mutex()
    private val pendingVpnToggles = AtomicInteger(0)

    // VPN实际运行状态（由 DnsVpnService 写入 VpnStateHolder，UI 直接订阅）
    val isVpnRunning: StateFlow<Boolean> = vpnState.isRunning

    // VPN操作是否正在处理中。包括已经排队、尚未取得 Mutex 的切换。
    private val _isVpnProcessing = MutableStateFlow(false)
    val isVpnProcessing: StateFlow<Boolean> = _isVpnProcessing.asStateFlow()

    // toggleVpn 的错误事件。用缓冲 Channel 而非 SharedFlow(replay=0)：
    // 旋转/退后台的间隙里没有收集者时，SharedFlow 会直接丢事件，Channel 会缓冲待消费。
    private val _vpnErrors = Channel<VpnError>(Channel.BUFFERED)
    val vpnErrors: Flow<VpnError> = _vpnErrors.receiveAsFlow()

    // 服务 StartFailed 的唯一上报者是 init 收集器：它转发到 _vpnErrors 并以此信号
    // 唤醒当前启动等待。无人等待时（系统重启拉起后失败等）也照常上报到缓冲 Channel，
    // 不会因为“不在 toggle 中”而静默丢弃；等待侧只消费信号、不重复上报。
    private val _startFailedSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    // Blocklist 状态
    val isFilterLoaded = filterListRepository.isLoaded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val isFilterLoading = filterListRepository.isLoading
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val filterListCount = filterListRepository.filterListCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val downloadProgress = filterListRepository.downloadProgress
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // 使用内存缓冲的统计信息
    val statistics: StateFlow<DnsStatistics> = statisticsBuffer.statistics
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DnsStatistics())

    init {
        viewModelScope.launch {
            vpnState.events.collect { event ->
                if (event is VpnStateHolder.Event.StartFailed) {
                    _vpnErrors.trySend(VpnError.StartFailed)
                    _startFailedSignal.tryEmit(Unit)
                }
            }
        }

        // 初始化：从本地缓存加载 blocklist（不主动强制刷新）。
        viewModelScope.launch {
            runCatching { filterListRepository.loadFilterLists() }
                .onFailure { AppLog.e(TAG, it) { "Failed to load filter lists" } }
        }
    }

    /**
     * 串行切换 VPN 状态。每次调用都占有 pending 计数，直到其排队与执行全部结束；
     * 因而先完成的协程不会在后续切换仍等待时提前清除 processing。
     */
    fun toggleVpn(targetEnabled: Boolean) {
        pendingVpnToggles.incrementAndGet()
        _isVpnProcessing.value = true
        viewModelScope.launch {
            try {
                vpnToggleMutex.withLock {
                    AppLog.d(TAG) {
                        "toggleVpn: target=$targetEnabled, current=${vpnState.isRunning.value}"
                    }
                    // 排队期间状态可能已被前一次操作改变，取得锁后必须重新检查。
                    if (vpnState.isRunning.value == targetEnabled) return@withLock

                    if (targetEnabled) {
                        startVpn()
                    } else {
                        stopVpn()
                    }
                }
            } catch (e: CancellationException) {
                // 取消必须透传，finally 仍会归还 pending 计数并复位 processing。
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Error toggling VPN" }
                _vpnErrors.trySend(
                    if (targetEnabled) VpnError.StartFailed else VpnError.StopFailed
                )
            } finally {
                if (pendingVpnToggles.decrementAndGet() == 0) {
                    _isVpnProcessing.value = false
                }
            }
        }
    }

    private suspend fun startVpn() {
        // 1. 检查是否有启用的 DNS 服务器。
        val enabledCount = dnsServerRepository.dnsServers.first().count { it.isEnabled }
        if (enabledCount == 0) {
            _vpnErrors.trySend(VpnError.NoDnsServers)
            return
        }

        // 2. 确保 blocklist 已加载（从缓存或下载）。
        if (!ensureBlocklistsReady()) {
            AppLog.e(TAG) { "No blocklist data available, cannot start VPN" }
            _vpnErrors.trySend(VpnError.NoBlocklistData)
            return
        }

        // 3. 先建立状态/失败事件订阅，再发射 Intent，覆盖服务同步立即失败的路径。
        coroutineScope {
            val wait = async(start = CoroutineStart.UNDISPATCHED) {
                waitForVpnState(targetState = true)
            }
            serviceIntentEmitter.emitStart()
            when (wait.await()) {
                VpnWaitResult.Reached -> AppLog.d(TAG) { "VPN started successfully" }
                VpnWaitResult.StartFailed -> {
                    // 错误事件已由 init 的全局收集器上报到 _vpnErrors，这里只收尾等待。
                    AppLog.e(TAG) { "VPN service reported start failure" }
                }
                VpnWaitResult.TimedOut -> {
                    AppLog.e(TAG) { "VPN start timeout" }
                    _vpnErrors.trySend(VpnError.StartFailed)
                }
            }
        }
    }

    private suspend fun stopVpn() {
        coroutineScope {
            val wait = async(start = CoroutineStart.UNDISPATCHED) {
                waitForVpnState(targetState = false)
            }
            serviceIntentEmitter.emitStop()
            when (wait.await()) {
                VpnWaitResult.Reached -> AppLog.d(TAG) { "VPN stopped successfully" }
                VpnWaitResult.StartFailed -> error("Stop wait cannot report StartFailed")
                VpnWaitResult.TimedOut -> {
                    AppLog.e(TAG) { "VPN stop timeout" }
                    _vpnErrors.trySend(VpnError.StopFailed)
                }
            }
        }
    }

    /**
     * 确保 blocklist 已就绪。
     * @return true 如果有可用数据（部分列表失败但缓存/其他列表可用也算可用）。
     */
    private suspend fun ensureBlocklistsReady(): Boolean {
        val alreadyLoaded = filterListRepository.isLoaded.first() &&
            filterListRepository.filterListCount.first() > 0
        if (alreadyLoaded) return true

        AppLog.d(TAG) { "Loading blocklists..." }
        return filterListRepository.loadFilterLists().hasUsableData
    }

    /** 等待目标状态；启动时同时将服务 StartFailed 作为本次等待的明确失败结果。 */
    private suspend fun waitForVpnState(targetState: Boolean): VpnWaitResult {
        return withTimeoutOrNull(vpnStateTimeoutMs) {
            coroutineScope {
                val stateReached = async(start = CoroutineStart.UNDISPATCHED) {
                    vpnState.isRunning.first { it == targetState }
                }
                if (!targetState) {
                    stateReached.await()
                    return@coroutineScope VpnWaitResult.Reached
                }

                val startFailed = async(start = CoroutineStart.UNDISPATCHED) {
                    _startFailedSignal.first()
                }
                try {
                    select {
                        stateReached.onAwait { VpnWaitResult.Reached }
                        startFailed.onAwait { VpnWaitResult.StartFailed }
                    }
                } finally {
                    stateReached.cancel()
                    startFailed.cancel()
                }
            }
        } ?: VpnWaitResult.TimedOut
    }

    fun requestVpnPermission(): Intent? {
        return VpnService.prepare(getApplication())
    }
}
