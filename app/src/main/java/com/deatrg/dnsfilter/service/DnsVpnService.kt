package com.deatrg.dnsfilter.service

import android.app.Notification
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.data.local.PreferencesManager
import com.deatrg.dnsfilter.data.local.StatisticsBuffer
import com.deatrg.dnsfilter.data.remote.DomainFilter
import com.deatrg.dnsfilter.data.remote.DnsQueryExecutor
import com.deatrg.dnsfilter.data.remote.DnsQueryResult
import com.deatrg.dnsfilter.data.remote.DnsQuestion
import com.deatrg.dnsfilter.data.remote.DNS_RCODE_SERVFAIL
import com.deatrg.dnsfilter.data.remote.MutableDnsQuestion
import com.deatrg.dnsfilter.data.remote.anyCnameTargetMatches
import com.deatrg.dnsfilter.data.remote.minAnswerTtlSeconds
import com.deatrg.dnsfilter.data.remote.parseDnsQueryFromPacketInto
import com.deatrg.dnsfilter.data.remote.patchBlockedNxDomainResponse
import com.deatrg.dnsfilter.data.remote.patchDnsErrorResponse
import com.deatrg.dnsfilter.data.remote.patchDnsResponseForClient
import com.deatrg.dnsfilter.data.remote.patchDnsTruncatedResponse
import com.deatrg.dnsfilter.domain.model.DnsServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.util.concurrent.ArrayBlockingQueue

class DnsVpnService : VpnService() {

    companion object {
        const val TAG = "DnsVpnService"
        const val ACTION_START = "com.deatrg.dnsfilter.START_VPN"
        const val ACTION_STOP = "com.deatrg.dnsfilter.STOP_VPN"
        // TUN MTU: large enough for any realistic DNS answer. This link is
        // local-only, so a big MTU costs nothing on the wire and lets oversized
        // upstream answers (fetched via TCP fallback) reach the client in one
        // UDP datagram instead of a TC=1 the client cannot follow (no TCP
        // listener on the virtual DNS addresses).
        const val MTU = 8000
        private const val UPSTREAM_QUEUE_CAPACITY = 1024
        private const val DNS_HEADER_LENGTH = 12

        // stopVpn 等待旧 loop 退出的告警阈值：超时只告警不强行继续（FD 复用安全优先）。
        private const val LOOP_JOIN_WARN_MS = 5_000L

        // 阻塞式 TUN read() 返回 0 只应出现在 EOF 附近：短时退避，连续多次则退出循环走自停。
        private const val MAX_CONSECUTIVE_ZERO_READS = 100
        private const val ZERO_READ_BACKOFF_MS = 10L

        // 虚拟DNS服务器地址（与VPN接口地址不同）
        const val VPN_DNS_V4 = "10.10.10.10"
        const val VPN_DNS_V6 = "fd00::10"
    }

    private var domainFilter: DomainFilter? = null
    private var statisticsBuffer: StatisticsBuffer? = null
    private var vpnState: VpnStateHolder? = null

    // scope 与 service 实例同生命周期；每一轮 VPN 另有独立 Job/scope。
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private class VpnRun(
        val vpnInterface: ParcelFileDescriptor,
        val executor: DnsQueryExecutor,
        initialServers: List<DnsServer>,
        val job: Job,
        val scope: CoroutineScope
    ) {
        @Volatile
        var servers: List<DnsServer> = initialServers

        val state = VpnRunState()
        var loopJob: Job? = null

        /** reader 已离开主循环（含失败早退）；供 START 意图判断本轮是否正在消亡。 */
        @Volatile
        var loopFinished = false

        val tunLock = Any()
        var inputStream: FileInputStream? = null
        var outputStream: FileOutputStream? = null
        var tunClosed = false
    }

    // 串行化 start/stop；新 establish 前必须等 activeRun 的 reader 完整退出。
    private val lifecycleMutex = Mutex()

    @Volatile
    private var activeRun: VpnRun? = null

    /** onDestroy 置位：已排队/在途的启动块据此放弃 establish，防止销毁后复活。 */
    @Volatile
    private var destroyed = false

    // 串行化「是否还有未处理的 START 意图」与 stopSelf 决策，避免旧的 stopVpn
    // 在更新的 ACTION_START 已进入 onStartCommand 后仍调用无 startId 的 stopSelf()。
    private val intentLock = Any()
    private var nextIntentSerial = 0L
    private var latestStartSerial = 0L
    private var latestStopSerial = 0L
    private val pendingStartSerials = mutableSetOf<Long>()

    /** 本轮正在消亡时收到的 START 意图序列号：由实际停止本轮的 stopVpn 在清理后消费。 */
    private var pendingRestartSerial = -1L

    // 串行化 startVpn 的 establish 后发布段与 onDestroy 的清理段，防止销毁后
    // 再次写出 vpnState=true / 前台通知 / 网络回调的僵尸状态。
    private val runLifecycleLock = Any()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeNetwork: Network? = null

    // Upstream races suspend the worker (it releases its Dispatchers.IO permit
    // while awaiting), so this count bounds concurrent unique cache misses, not
    // live threads. 3x cores (12..32) keeps cold-cache bursts from queueing
    // behind a handful of slow races.
    private val slowWorkerCount: Int get() =
        (Runtime.getRuntime().availableProcessors() * 3).coerceIn(12, 32)

    // TUN writes are split: reader-generated fast-path responses (L2 hits,
    // blocked NXDOMAIN, TC=1, SERVFAIL) are written directly on the reader
    // thread, while worker responses still funnel through one writer coroutine
    // fed by responseQueue. Every write shares the short tunWriteLock monitor
    // in runDnsLoop, so responses never interleave while the hot path skips a
    // coroutine hand-off.
    private data class QueuedResponse(
        val packet: ByteArray,
        val length: Int
    )

    private val cnameVerdicts = CnameVerdictCache()

    // 单 Reader 线程复用解析输出槽，避免每次拦截或 L2 命中分配 Pair 与 DnsQuestion。
    private val reusableQuestion = MutableDnsQuestion()

    // Reuse packet buffers to reduce allocations during DNS bursts.
    private val packetPool = ArrayBlockingQueue<ByteArray>(256)

    private fun obtainPacket(): ByteArray = packetPool.poll() ?: ByteArray(MTU)
    private fun recyclePacket(packet: ByteArray) { packetPool.offer(packet) }

    private data class UpstreamTask(
        val packet: ByteArray,
        val dnsStart: Int,
        val dnsLength: Int,
        val question: DnsQuestion,
        val srcPort: Int,
        // IP 头信息直接内联：省去每包一个 PacketContext 分配。
        val isIPv6: Boolean,
        val ipHeaderLength: Int,
        // Reader 线程已算好的 L2/in-flight key，worker 复用以避免重复拼串。
        val cacheKeyHint: String? = null,
        // 查询发起时的快照；规则或服务器后续发布不得污染本轮结果。
        val servers: List<DnsServer>,
        val rulesVersion: Long,
        /** 发起时刻的规则集引用（不可变，发布时整体替换），供 worker 按同一快照判 CNAME。 */
        val blockedDomainsSnapshot: Set<String>
    )

    override fun onCreate() {
        super.onCreate()
        VpnNotifications.createChannel(this)
        domainFilter = ServiceLocator.provideDomainFilter()
        statisticsBuffer = ServiceLocator.provideStatisticsBuffer()
        vpnState = ServiceLocator.provideVpnStateHolder()
    }

    private fun createQueryExecutor(initialServers: List<DnsServer>) = DnsQueryExecutor(
        socketProtector = { socket -> protect(socket) },
        tcpSocketProtector = { socket -> protect(socket) },
        // 前台竞速的 leg 数上限是 slowWorkerCount × 启用服务器数；至少覆盖 8 个
        // 服务器，避免用户多启用几个上游就出现 leg 在 dispatcher 队列里等待。
        upstreamIoParallelism = maxOf(
            DnsQueryExecutor.DEFAULT_UPSTREAM_IO_PARALLELISM,
            slowWorkerCount * maxOf(8, initialServers.size)
        )
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.d(TAG) { "onStartCommand action=${intent?.action}" }
        when (intent?.action) {
            ACTION_START, null -> {
                // START_STICKY 重启时 intent 为 null，恢复之前的运行状态
                // （always-on 模式下系统重启后也会以 null intent 拉起，走同一路径）
                val serial = synchronized(intentLock) {
                    val next = ++nextIntentSerial
                    latestStartSerial = next
                    pendingStartSerials += next
                    next
                }
                launchLifecycle { startVpn(serial) }
            }
            ACTION_STOP -> {
                markStopIntent()
                launchLifecycle { stopVpn() }
            }
        }
        return START_STICKY
    }

    private fun markStopIntent() {
        synchronized(intentLock) {
            latestStopSerial = ++nextIntentSerial
            pendingStartSerials.clear()
        }
    }

    /**
     * 系统撤销 VPN 授权（用户切换到其他 VPN、在系统设置里关闭/忘记本 VPN、
     * always-on 被关掉等）。走与 ACTION_STOP 相同的串行化停止路径，
     * 保证通知、状态流、socket 池全部完整清理，而不是默认的 stopSelf()。
     */
    override fun onRevoke() {
        AppLog.d(TAG) { "VPN authorization revoked by system" }
        markStopIntent()
        launchLifecycle { stopVpn() }
    }

    private fun launchLifecycle(block: suspend () -> Unit) {
        scope.launch {
            lifecycleMutex.withLock {
                if (!destroyed) block()
            }
        }
    }

    private suspend fun startVpn(requestSerial: Long) {
        val proceed = synchronized(intentLock) {
            pendingStartSerials.remove(requestSerial)
            !destroyed && requestSerial >= latestStopSerial
        }
        if (!proceed) return
        // activeRun 只有在旧 reader、workers、writer 和队列全部清理后才置空。
        val existingRun = activeRun
        if (existingRun != null) {
            // 本轮已在消亡（停止中或 reader 已退出、只剩自停在排队）时收到 START：
            // 直接按“已运行”丢弃会吞掉这次重启意图，记 pending 由自停清理后消费。
            if (!existingRun.state.isRunning || existingRun.loopFinished) {
                pendingRestartSerial = requestSerial
            }
            return
        }
        AppLog.d(TAG) { "Starting VPN service" }

        val prefsManager = ServiceLocator.providePreferencesManager()
        // 挂起式读取配置，不阻塞主线程。
        val initialServers = prefsManager.dnsServers.first().filter(::isSupportedDnsServer)
        // 挂起期间服务可能已被销毁或被更晚的 STOP 意图取代。
        if (destroyed || synchronized(intentLock) { requestSerial < latestStopSerial }) return
        currentCoroutineContext().ensureActive()
        AppLog.d(TAG) { "Loaded ${initialServers.size} supported DNS servers" }

        val builder = Builder()
            .setSession("DnsFilter VPN")
            // VPN接口地址
            .addAddress("10.10.10.1", 24)
            .addAddress("fd00::1", 48)
            // 设置虚拟DNS服务器地址（系统会发送DNS查询到这些地址）
            .addDnsServer(VPN_DNS_V4)
            .addDnsServer(VPN_DNS_V6)
            // 分隧道模式：只路由发送到虚拟DNS地址的流量
            // 这样只有DNS查询会进入VPN，其他流量走正常网络
            .addRoute(VPN_DNS_V4, 32)
            .addRoute(VPN_DNS_V6, 128)
            .setMtu(MTU)
            .setBlocking(true)

        // minSdk = 29，可直接使用
        builder.setMetered(false)

        // Exclude ourselves from VPN to avoid routing loops
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        // establish() 在权限被撤销时抛 SecurityException，返回 null 表示其他失败
        val vpn = try {
            builder.establish()
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to establish VPN interface" }
            null
        }
        if (vpn == null) {
            if (!destroyed) {
                if (isLatestStartRequest(requestSerial)) {
                    vpnState?.reportStartFailed()
                }
                stopServiceUnlessPendingStart()
            }
            return
        }

        // shutdown() 单向生效，因此每轮使用独立 executor。executor、TUN、Job 和
        // 初始服务器都由 VpnRun 固定持有，旧 worker 不可能读到下一轮的字段。
        // establish 之后任一失败都走 cleanupFailedRun 收口，绝不留下已建立的 TUN
        // 与自称运行中但无人读包的僵尸轮。
        var run: VpnRun? = null
        var closeOnly = false
        try {
            currentCoroutineContext().ensureActive()
            synchronized(runLifecycleLock) {
                val superseded = synchronized(intentLock) { requestSerial < latestStopSerial }
                if (destroyed || superseded) {
                    closeQuietly(vpn)
                    closeOnly = true
                } else {
                    val executor = createQueryExecutor(initialServers)
                    val runJob = SupervisorJob(scope.coroutineContext[Job])
                    val newRun = VpnRun(
                        vpnInterface = vpn,
                        executor = executor,
                        initialServers = initialServers,
                        job = runJob,
                        scope = CoroutineScope(scope.coroutineContext + runJob)
                    )
                    run = newRun
                    activeRun = newRun
                    cnameVerdicts.clear()
                    vpnState?.setRunning(true)
                    registerNetworkCallback(newRun)
                    startDnsServerTracking(newRun, prefsManager)
                    startRuleTracking(newRun)
                    startFilterListBootstrap(newRun, prefsManager)
                    startForeground(VpnNotifications.NOTIFICATION_ID, createNotification())
                    newRun.loopJob = newRun.scope.launch { runDnsLoop(newRun) }
                    // Warm connected UDP sockets now so the first real queries skip
                    // the create + protect() cost (P1-1).
                    newRun.scope.launch { executor.prewarm(newRun.servers) }
                }
            }
            if (closeOnly) return
        } catch (e: CancellationException) {
            cleanupFailedRun(run, vpn)
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to start VPN run" }
            cleanupFailedRun(run, vpn)
            if (!destroyed) {
                vpnState?.setRunning(false)
                if (isLatestStartRequest(requestSerial)) {
                    vpnState?.reportStartFailed()
                }
                stopServiceUnlessPendingStart()
            }
            return
        }
        AppLog.d(TAG) { "VPN established successfully" }
    }

    private fun isLatestStartRequest(requestSerial: Long): Boolean = synchronized(intentLock) {
        requestSerial >= latestStopSerial && requestSerial == latestStartSerial
    }

    private fun closeQuietly(vpn: ParcelFileDescriptor) {
        try {
            vpn.close()
        } catch (_: Exception) {
        }
    }

    /** establish 后启动失败的收口：关 TUN、停 executor 与本轮 Job、等旧 loop 退场、清 activeRun。 */
    private suspend fun cleanupFailedRun(run: VpnRun?, vpn: ParcelFileDescriptor) {
        if (run == null) {
            closeQuietly(vpn)
            return
        }
        synchronized(runLifecycleLock) {
            run.state.requestStop()
            closeTun(run)
            run.executor.shutdown()
            run.job.cancel()
            unregisterNetworkCallback()
        }
        try {
            withContext(NonCancellable) { run.loopJob?.join() }
        } finally {
            run.state.completeStop()
            run.loopFinished = true
            synchronized(runLifecycleLock) {
                if (activeRun === run) activeRun = null
            }
            cnameVerdicts.clear()
        }
    }

    private fun stopServiceUnlessPendingStart(): Boolean {
        synchronized(intentLock) {
            if (destroyed || pendingStartSerials.isNotEmpty()) return false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return true
        }
    }

    private suspend fun stopVpn(expectedRun: VpnRun? = null) {
        val run = activeRun
        if (run == null || (expectedRun != null && run !== expectedRun)) {
            if (expectedRun == null) {
                cnameVerdicts.clear()
                stopServiceUnlessPendingStart()
            }
            return
        }

        synchronized(runLifecycleLock) {
            run.state.requestStop()
            vpnState?.setRunning(false)
            unregisterNetworkCallback()
            // 先关闭接口解除 read() 阻塞；executor.shutdown() 再取消本轮 race/refresh，
            // runJob.cancel() 停止 reader/worker/writer。队列只关闭、排空，不继续查询。
            closeTun(run)
            run.executor.shutdown()
            run.job.cancel()
        }
        try {
            // 不使用超时后强行 establish：旧流迟到的 close() 可能命中系统复用的 FD。
            // executor 的取消和 TUN close 已解除所有阻塞，必须等旧轮完整退场。
            joinLoopWithWarning(run)
        } finally {
            run.state.completeStop()
            synchronized(runLifecycleLock) {
                if (activeRun === run) activeRun = null
            }
            cnameVerdicts.clear()
        }
        // 消亡窗口内收到的 START 意图在这里消费：仍持有 lifecycleMutex，
        // 直接启动新轮并跳过 stopSelf，避免“最后意图是启动却已停机”。
        val restartSerial = pendingRestartSerial
        pendingRestartSerial = -1L
        if (restartSerial >= 0L &&
            synchronized(intentLock) { restartSerial >= latestStopSerial }
        ) {
            AppLog.d(TAG) { "Restarting VPN for delayed start intent" }
            startVpn(restartSerial)
            return
        }
        if (stopServiceUnlessPendingStart()) {
            AppLog.d(TAG) { "VPN stopped" }
        } else {
            AppLog.d(TAG) { "VPN stop deferred for pending start intent" }
        }
    }

    /** 等 loop 退场；超过告警阈值只记录不放弃（放弃等待会让新旧两轮 FD 交叉）。 */
    private suspend fun joinLoopWithWarning(run: VpnRun) {
        val loopJob = run.loopJob ?: return
        while (loopJob.isActive) {
            val joined = withTimeoutOrNull(LOOP_JOIN_WARN_MS) { loopJob.join() }
            if (joined == null) {
                AppLog.e(TAG) { "VPN loop still stopping; continuing to wait" }
            }
        }
    }

    /** Opens streams only while this run still owns the TUN; every failure closes it once. */
    private fun openTunStreams(run: VpnRun): Pair<FileInputStream, FileOutputStream>? =
        synchronized(run.tunLock) {
            if (!run.state.isRunning || run.tunClosed) return@synchronized null
            try {
                val input = FileInputStream(run.vpnInterface.fileDescriptor)
                run.inputStream = input
                val output = FileOutputStream(run.vpnInterface.fileDescriptor)
                run.outputStream = output
                input to output
            } catch (e: Exception) {
                closeTunLocked(run)
                throw e
            }
        }

    /** Idempotent across reader cleanup, ACTION_STOP and onDestroy; safe against FD reuse. */
    private fun closeTun(run: VpnRun) = synchronized(run.tunLock) {
        closeTunLocked(run)
    }

    private fun closeTunLocked(run: VpnRun) {
        if (run.tunClosed) return
        run.tunClosed = true
        try {
            run.inputStream?.close()
        } catch (_: Exception) {
        }
        try {
            run.outputStream?.close()
        } catch (_: Exception) {
        }
        try {
            run.vpnInterface.close()
        } catch (_: Exception) {
        }
    }

    private suspend fun runDnsLoop(run: VpnRun) {
        val streams = try {
            openTunStreams(run)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 开流失败不得绕过自停：activeRun 与运行态还挂着，必须走同一串行停止。
            AppLog.e(TAG, e) { "Failed to open TUN streams; stopping VPN" }
            run.loopFinished = true
            if (run.state.isRunning) {
                launchLifecycle { stopVpn(run) }
            }
            return
        }
        if (streams == null) {
            run.loopFinished = true
            return
        }
        val inputStream = streams.first
        val outputStream = streams.second
        // 只 close，不 cancel Channel：finally 必须在所有 child 退出后显式 drain，
        // 否则 Channel.cancel 可能直接丢弃尚未回收的 packet。
        val upstreamQueue = Channel<UpstreamTask>(capacity = UPSTREAM_QUEUE_CAPACITY)
        val responseQueue = Channel<QueuedResponse>(capacity = UPSTREAM_QUEUE_CAPACITY)

        // All TUN writes share this short monitor, which wraps only the write
        // call (~ns uncontended). Reader fast-path responses write here
        // directly; worker responses go through the single writer coroutine.
        // The lock keeps concurrent producers from interleaving if the stream
        // ever splits one write into multiple syscalls.
        val tunWriteLock = Any()
        val writePacket: (ByteArray, Int) -> Unit = { buffer, writeLength ->
            synchronized(tunWriteLock) { outputStream.write(buffer, 0, writeLength) }
        }

        // Single writer for worker responses; the reader never enqueues here.
        val writerJob = run.scope.launch(Dispatchers.IO) {
            for (queued in responseQueue) {
                try {
                    writePacket(queued.packet, queued.length)
                } catch (e: Exception) {
                    AppLog.e(TAG) { "Failed to send DNS response: ${e.message}" }
                } finally {
                    recyclePacket(queued.packet)
                }
            }
        }

        val slowWorkers = List(slowWorkerCount) {
            run.scope.launch(Dispatchers.IO) {
                for (task in upstreamQueue) {
                    // Buffer ownership: each path below enqueues task.packet into
                    // responseQueue exactly once; recycle locally only when nothing
                    // was enqueued (e.g. send threw during shutdown).
                    var enqueued = false
                    try {
                        val result = queryUpstream(run, task)
                        deliverUpstreamResult(task, result, responseQueue)
                        enqueued = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.e(TAG) { "Error in upstream worker: ${e.message}" }
                        // 让客户端立即收到 SERVFAIL 而不是等到超时
                        enqueued = runCatching {
                            writeErrorResponse(task, responseQueue, DNS_RCODE_SERVFAIL)
                        }.isSuccess
                    } finally {
                        if (!enqueued) recyclePacket(task.packet)
                    }
                }
            }
        }

        AppLog.d(TAG) { "DNS loop started with $slowWorkerCount upstream workers" }

        var consecutiveZeroReads = 0
        try {
            while (run.state.isRunning) {
                val packet = obtainPacket()
                val length = inputStream.read(packet)
                if (length < 0) {
                    // EOF：阻塞式 TUN 流返回 -1 表示已无数据可读，退出循环走下方自停路径，
                    // 而不是 continue 空转。
                    recyclePacket(packet)
                    break
                }
                if (length == 0) {
                    recyclePacket(packet)
                    if (++consecutiveZeroReads > MAX_CONSECUTIVE_ZERO_READS) {
                        AppLog.e(TAG) { "read() returned 0 repeatedly; exiting DNS loop" }
                        break
                    }
                    Thread.sleep(ZERO_READ_BACKOFF_MS)
                    continue
                }
                consecutiveZeroReads = 0

                var handled = true
                try {
                    handled = processPacket(run, packet, length, upstreamQueue, writePacket)
                } catch (e: Exception) {
                    AppLog.e(TAG) { "Error while processing packet: ${e.message}" }
                }
                // false 表示包已移交给上游队列，所有权归 worker
                if (handled) recyclePacket(packet)
            }
        } catch (e: InterruptedIOException) {
            AppLog.d(TAG) { "DNS loop interrupted by stop" }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Error in DNS loop" }
        } finally {
            // stopVpn 可能已取消本协程；清理必须继续，但绝不能排空上游查询。
            // 先取消本轮所有 child，再关流解除 writer 的阻塞写，等待生产/消费者
            // 都退出后才 drain，保证每个 packet 恰好由唯一 owner 回收一次。
            withContext(NonCancellable) {
                run.job.cancel()
                upstreamQueue.close()
                responseQueue.close()
                closeTun(run)
                slowWorkers.joinAll()
                writerJob.join()
                val queuedPackets = PacketQueueCleanup.drain(
                    upstreamQueue, UpstreamTask::packet, ::recyclePacket
                )
                val queuedResponses = PacketQueueCleanup.drain(
                    responseQueue, QueuedResponse::packet, ::recyclePacket
                )
                if (queuedPackets + queuedResponses > 0) {
                    AppLog.d(TAG) {
                        "Recycled ${queuedPackets + queuedResponses} packets from cancelled queues"
                    }
                }
                packetPool.clear()
            }
            AppLog.d(TAG) { "DNS loop stopped" }
        }

        run.loopFinished = true
        // 非预期退出时通过 service scope 走同一条串行 stop 路径。传入 run 防止
        // 迟到的自停误伤未来新轮；stopVpn 会等本 reader 完全结束再返回。
        if (run.state.isRunning) {
            AppLog.e(TAG) { "DNS loop exited unexpectedly; stopping VPN" }
            launchLifecycle { stopVpn(run) }
        }
    }

    /**
     * 统一处理 IPv4/IPv6 DNS 查询包。reader 侧生成的响应（拦截、CNAME 判决、
     * L2 命中、队列满 SERVFAIL）直接写 TUN，不再经过 writer 协程。
     * @return true 表示包的所有权仍在调用方（缓冲区可回收）；false 表示已移交上游队列。
     */
    private fun processPacket(
        run: VpnRun,
        packet: ByteArray,
        length: Int,
        upstreamQueue: Channel<UpstreamTask>,
        writePacket: (ByteArray, Int) -> Unit
    ): Boolean {
        // probeIpHeader 返回 IP 头长度：正数 = IPv4 的 IHL，负数 = IPv6 固定 40，
        // 0 表示非 UDP 载体（丢弃）；版本由返回值符号区分，不再每包分配 PacketContext。
        val ipHeaderLength = probeIpHeader(packet, length)
        if (ipHeaderLength == 0) return true
        val isIPv6 = ipHeaderLength < 0
        val headerLength = if (isIPv6) -ipHeaderLength else ipHeaderLength
        val udpStart = headerLength
        if (length < udpStart + PacketRewriter.UDP_HEADER_LENGTH) return true

        val srcPort = ((packet[udpStart].toInt() and 0xFF) shl 8) or (packet[udpStart + 1].toInt() and 0xFF)
        val dstPort = ((packet[udpStart + 2].toInt() and 0xFF) shl 8) or (packet[udpStart + 3].toInt() and 0xFF)
        if (dstPort != PacketRewriter.DNS_PORT) return true

        val dnsStart = udpStart + PacketRewriter.UDP_HEADER_LENGTH
        if (length < dnsStart + DNS_HEADER_LENGTH) return true
        val parsed = reusableQuestion
        if (!parseDnsQueryFromPacketInto(packet, dnsStart, length, parsed)) return true
        val domain = parsed.domain
        val qtype = parsed.qtype
        val qclass = parsed.qclass
        val questionEndOffset = parsed.questionEndOffset
        val filter = domainFilter
        // 规则快照：版本与集合引用成对取得，本包后续拦截/CNAME 判定都基于同一发布。
        val rulesSnapshot = filter?.rulesSnapshot()
        val rulesVersion = rulesSnapshot?.version ?: 0L
        val blockedSnapshot = rulesSnapshot?.blockedDomains ?: emptySet()
        val serversSnapshot = run.servers

        // 检查拦截；24 小时 SOA TTL 交由 Android Resolver 负缓存。
        if (blockedSnapshot.contains(domain)) {
            AppLog.d(TAG) { "Domain $domain is blocked" }
            statisticsBuffer?.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
            val dnsResponseLength = patchBlockedNxDomainResponse(packet, dnsStart, questionEndOffset)
            writePrebuiltResponseDirect(packet, isIPv6, headerLength, srcPort, dnsResponseLength, writePacket)
            return true
        }

        // CNAME 判决按 rulesVersion 分代；即使 StateFlow collector 尚未调度，
        // 新规则发布后的 reader 也会同步失效旧 verdict。
        if (cnameVerdicts.hasVerdicts(rulesVersion) &&
            cnameVerdicts.isBlocked(domain, rulesVersion, SystemClock.elapsedRealtime())
        ) {
            AppLog.d(TAG) { "Domain $domain is CNAME-cloak blocked (cached)" }
            statisticsBuffer?.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
            val dnsResponseLength = patchBlockedNxDomainResponse(packet, dnsStart, questionEndOffset)
            writePrebuiltResponseDirect(packet, isIPv6, headerLength, srcPort, dnsResponseLength, writePacket)
            return true
        }

        // Cache key 只算一次，miss 时复用给本轮固定 executor，避免重复拼串与二次 L2 查询。
        val executor = run.executor
        val cacheKey = executor.cacheKeyFor(domain, qtype, qclass)
        // L2 命中（含 Serve-Stale）快路径：应答单次拷贝就地写进 packet（TTL aging/stale stamp
        // + TXID/RD 还原在副本上完成），热点临期或 stale 条目同时触发后台刷新。
        val servedLength = executor.serveCachedResponseForClient(
            key = cacheKey,
            query = packet,
            queryOffset = dnsStart,
            queryLength = length - dnsStart,
            dest = packet,
            destOffset = dnsStart,
            destCapacity = packet.size - dnsStart,
            domain = domain,
            servers = serversSnapshot,
            qtype = qtype,
            cnameBlockedDomains = blockedSnapshot
        )
        if (servedLength != DnsQueryExecutor.CACHED_SERVE_MISS) {
            statisticsBuffer?.recordQuery(blocked = false, responseTime = 0, includeInAvg = false)
            if (servedLength == DnsQueryExecutor.CACHED_SERVE_OVERFLOW) {
                // 缓存应答塞不进包缓冲：与 sendDnsPayload 一致，回 TC=1。
                AppLog.d(TAG) { "DNS L2 cache hit too large: $domain" }
                val truncatedLength = patchDnsTruncatedResponse(
                    packet, dnsStart, questionEndOffset
                )
                writePrebuiltResponseDirect(packet, isIPv6, headerLength, srcPort, truncatedLength, writePacket)
            } else {
                AppLog.d(TAG) { "DNS L2 cache hit: $domain" }
                writePrebuiltResponseDirect(packet, isIPv6, headerLength, srcPort, servedLength, writePacket)
            }
            return true
        }

        // 仅在 L2 Miss 需送往上游队列时才分配 DnsQuestion 与 UpstreamTask。
        val task = UpstreamTask(
            packet = packet,
            dnsStart = dnsStart,
            dnsLength = length - dnsStart,
            question = DnsQuestion(domain, qtype, qclass, questionEndOffset),
            srcPort = srcPort,
            isIPv6 = isIPv6,
            ipHeaderLength = headerLength,
            cacheKeyHint = cacheKey,
            servers = serversSnapshot,
            rulesVersion = rulesVersion,
            blockedDomainsSnapshot = blockedSnapshot
        )
        if (!upstreamQueue.trySend(task).isSuccess) {
            // Queue full: return SERVFAIL immediately instead of blocking the main loop
            statisticsBuffer?.recordQuery(blocked = false, responseTime = 0, includeInAvg = false)
            val dnsResponseLength = patchDnsErrorResponse(
                packet, dnsStart, questionEndOffset, DNS_RCODE_SERVFAIL
            )
            writePrebuiltResponseDirect(packet, isIPv6, headerLength, srcPort, dnsResponseLength, writePacket)
            return true
        }
        return false
    }

    /**
     * 解析 IP 通用头；非 UDP 或长度不足时返回 0，否则返回 IP 头长度，
     * 版本由返回值符号区分：正数 = IPv4 的 IHL，负数 = IPv6（固定 [PacketRewriter.IPV6_HEADER_LENGTH]）。
     * 免去每包分配 PacketContext。
     */
    private fun probeIpHeader(packet: ByteArray, length: Int): Int {
        if (length < 20) return 0
        return when (packet[0].toInt() shr 4) {
            4 -> {
                if ((packet[9].toInt() and 0xFF) != 17) return 0
                val ihl = (packet[0].toInt() and 0x0F) * 4
                if (ihl < 20 || length < ihl) 0 else ihl
            }
            6 -> {
                if (length < PacketRewriter.IPV6_HEADER_LENGTH) return 0
                // 不处理 IPv6 扩展头，仅接受紧邻的 UDP
                if ((packet[6].toInt() and 0xFF) != 17) 0 else -PacketRewriter.IPV6_HEADER_LENGTH
            }
            else -> 0
        }
    }

    private suspend fun queryUpstream(run: VpnRun, task: UpstreamTask): DnsQueryResult {
        if (task.servers.isEmpty()) {
            AppLog.e(TAG) { "No DNS servers available" }
            return DnsQueryResult(false, null, 0, "No DNS servers available")
        }

        // Reader 已做过一次 L2 查询；这里不跳过缓存复查，使排队期间已由其他
        // worker 写入/刷新的 fresh 缓存可以直接命中，避免重复回源；in-flight
        // 合并仍由 executor 统一处理。
        return run.executor.query(
            domain = task.question.domain,
            servers = task.servers,
            query = task.packet,
            queryOffset = task.dnsStart,
            queryLength = task.dnsLength,
            qtype = task.question.qtype,
            qclass = task.question.qclass,
            cacheKeyHint = task.cacheKeyHint,
            // CNAME 判定用任务发起时的规则快照，而非执行时刻的实时规则集。
            cnameBlocklistCheck = { target -> task.blockedDomainsSnapshot.contains(target) }
        )
    }

    private suspend fun deliverUpstreamResult(
        task: UpstreamTask,
        result: DnsQueryResult,
        responseQueue: Channel<QueuedResponse>
    ) {
        val responseBytes = result.responseBytes
        if (result.success && responseBytes != null) {
            val currentRules = domainFilter?.rulesSnapshot()
            // 规则版本变化（例如刷新恰好发生在查询在途期间）时不能直接放行：
            // 用当前规则重新校验 CNAME 目标，仍命中则继续拦截但不缓存旧代次 verdict。
            val stillBlocked = result.blocked && (
                currentRules == null ||
                    currentRules.version == task.rulesVersion ||
                    anyCnameTargetMatches(responseBytes) { target ->
                        currentRules.blockedDomains.contains(target)
                    }
                )
            if (stillBlocked) {
                val rulesVersionForVerdict = currentRules?.version ?: task.rulesVersion
                val verdictTtl = minAnswerTtlSeconds(responseBytes) ?: 3600L
                cnameVerdicts.remember(
                    domain = task.question.domain,
                    ttlSeconds = verdictTtl,
                    nowMs = SystemClock.elapsedRealtime(),
                    queryRulesVersion = rulesVersionForVerdict,
                    currentRulesVersion = rulesVersionForVerdict
                )
                AppLog.d(TAG) { "DNS CNAME-cloak blocked: ${task.question.domain}" }
                statisticsBuffer?.recordQuery(blocked = true, responseTime = 0, includeInAvg = false)
                val dnsResponseLength = patchBlockedNxDomainResponse(
                    task.packet, task.dnsStart, task.question.questionEndOffset
                )
                sendPrebuiltResponse(task, dnsResponseLength, responseQueue)
                return
            }
            AppLog.d(TAG) { "DNS response: ${task.question.domain} (${result.responseTime}ms)" }
            statisticsBuffer?.recordQuery(
                blocked = false,
                responseTime = result.responseTime,
                includeInAvg = !result.fromCache && !result.stale
            )
            sendDnsPayload(task, responseBytes, responseQueue)
        } else {
            AppLog.e(TAG) { "DNS query failed: ${result.error}" }
            statisticsBuffer?.recordQuery(blocked = false, responseTime = 0, includeInAvg = false)
            writeErrorResponse(task, responseQueue, DNS_RCODE_SERVFAIL)
        }
    }

    /**
     * 把 DNS 响应负载写回客户端：复制进包内、还原事务 ID/RD 位、改写 IP/UDP 头。
     * 上游 TCP fallback 已保证大包完整；这里仅当响应仍塞不进 MTU 时才发 TC=1。
     */
    private suspend fun sendDnsPayload(
        task: UpstreamTask,
        dnsPayload: ByteArray,
        responseQueue: Channel<QueuedResponse>
    ) {
        val maxDnsResponseLength = task.packet.size - task.dnsStart
        if (dnsPayload.size > maxDnsResponseLength) {
            val truncatedLength = patchDnsTruncatedResponse(
                task.packet, task.dnsStart, task.question.questionEndOffset
            )
            sendPrebuiltResponse(task, truncatedLength, responseQueue)
            return
        }

        val transactionId0 = task.packet[task.dnsStart]
        val transactionId1 = task.packet[task.dnsStart + 1]
        val recursionDesired = task.packet[task.dnsStart + 2].toInt() and 0x01

        dnsPayload.copyInto(task.packet, destinationOffset = task.dnsStart)
        patchDnsResponseForClient(task.packet, task.dnsStart, transactionId0, transactionId1, recursionDesired)
        sendPrebuiltResponse(task, dnsPayload.size, responseQueue)
    }

    private suspend fun writeErrorResponse(
        task: UpstreamTask,
        responseQueue: Channel<QueuedResponse>,
        errorCode: Int
    ) {
        val dnsResponseLength = patchDnsErrorResponse(
            task.packet, task.dnsStart, task.question.questionEndOffset, errorCode
        )
        sendPrebuiltResponse(task, dnsResponseLength, responseQueue)
    }

    /** 改写 IP/UDP 头并送入单 writer 队列，由 writer 串行写入 TUN。 */
    private suspend fun sendPrebuiltResponse(
        task: UpstreamTask,
        dnsResponseLength: Int,
        responseQueue: Channel<QueuedResponse>
    ) {
        val responseLength = PacketRewriter.rewriteAsResponse(
            task.packet, task.isIPv6, task.ipHeaderLength, task.srcPort, dnsResponseLength
        )
        responseQueue.send(QueuedResponse(task.packet, responseLength))
    }

    /**
     * reader 线程直写版本：改写 IP/UDP 头后立即写入 TUN，省去 writer 协程的
     * 一次调度唤醒，且无需构造 [UpstreamTask]；缓冲区仍归 reader 所有，由调用方回收。
     */
    private fun writePrebuiltResponseDirect(
        packet: ByteArray,
        isIPv6: Boolean,
        ipHeaderLength: Int,
        srcPort: Int,
        dnsResponseLength: Int,
        writePacket: (ByteArray, Int) -> Unit
    ) {
        val responseLength = PacketRewriter.rewriteAsResponse(
            packet, isIPv6, ipHeaderLength, srcPort, dnsResponseLength
        )
        writePacket(packet, responseLength)
    }

    private fun createNotification(): Notification {
        return VpnNotifications.buildServiceNotification(this)
    }

    override fun onDestroy() {
        // 不在主线程 runBlocking/join。close + shutdown + cancel 会唤醒旧流，
        // runDnsLoop 的 NonCancellable 清理段随后负责 join 并回收两条队列。
        destroyed = true
        synchronized(runLifecycleLock) {
            val run = activeRun
            run?.state?.requestStop()
            activeRun = null
            cnameVerdicts.clear()
            vpnState?.setRunning(false)
            unregisterNetworkCallback()
            run?.let(::closeTun)
            run?.executor?.shutdown()
            run?.job?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        // 禁止已排队的 start/stop 在销毁后再次 establish；每轮清理仍可在
        // NonCancellable 中完成，不依赖 service scope 再启动新协程。
        scope.cancel()
        super.onDestroy()
    }

    private fun startRuleTracking(run: VpnRun) {
        val filter = domainFilter ?: return
        run.scope.launch {
            filter.rulesVersion.collect(cnameVerdicts::updateRulesVersion)
        }
    }

    /**
     * Always-on/START_STICKY 进程重建时 UI 可能从未创建，DomainFilter 的内存规则为空。
     * 这里先从磁盘二进制缓存发布已有规则（不下载、不阻塞 VPN 启动），再在缓存
     * 缺失/过期时触发既有的 single-flight 刷新，避免启动窗口内完全不过滤，
     * 也避免并发刷新用旧缓存覆盖已发布的新规则。
     */
    private fun startFilterListBootstrap(run: VpnRun, preferencesManager: PreferencesManager) {
        val filter = domainFilter ?: return
        run.scope.launch {
            try {
                val lists = preferencesManager.filterLists.first()
                val cachedRulesReady = filter.publishCachedRulesIfUnpublished(lists)
                // 缺失/损坏/URL 不匹配的缓存只有 loadFilterLists 能修复；不能因为
                // 元数据看似新鲜（hasStaleLists=false）或已有旧代次加载而跳过。
                if (!cachedRulesReady || !filter.isLoaded.value || filter.hasStaleLists()) {
                    ServiceLocator.provideFilterListRepository().loadFilterLists()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Failed to bootstrap filter lists" }
            }
        }
    }

    private fun startDnsServerTracking(
        run: VpnRun,
        preferencesManager: PreferencesManager
    ) {
        run.scope.launch {
            preferencesManager.dnsServers.collect { updatedServers ->
                val newServers = updatedServers.filter(::isSupportedDnsServer)
                // 只有真正参与竞速的地址集合变化才需要清 L2：改名/排序不应
                // 让用户平白损失缓存（清缓存意味着下一轮全部回源）。
                val addressesChanged = run.servers.mapTo(HashSet()) { it.address } !=
                    newServers.mapTo(HashSet()) { it.address }
                run.servers = newServers
                if (addressesChanged) {
                    // 先移除已删除地址的 socket/endpoint，再使 L2 失效并预热新集合。
                    run.executor.updateServers(newServers)
                    invalidateResponseCache(run, "upstream DNS servers changed")
                    // New addresses start with empty socket pools: warm them in
                    // the background so first queries skip create+protect.
                    run.scope.launch { run.executor.prewarm(newServers) }
                }
                AppLog.d(TAG) { "Updated active DNS servers: ${run.servers.size}" }
            }
        }
    }

    private fun registerNetworkCallback(run: VpnRun) {
        if (networkCallback != null) return
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        activeNetwork = connectivityManager.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!run.state.isRunning || activeRun !== run) return
                val previous = activeNetwork
                activeNetwork = network
                if (previous != network) {
                    softenResponseCacheForNetwork(run, "default network changed")
                }
            }

            override fun onLost(network: Network) {
                if (!run.state.isRunning || activeRun !== run) return
                if (activeNetwork == network) {
                    activeNetwork = null
                    softenResponseCacheForNetwork(run, "default network lost")
                }
            }
        }

        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            activeNetwork = null
            AppLog.w(TAG) { "Failed to register network callback: ${e.message}" }
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        activeNetwork = null
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    private fun invalidateResponseCache(run: VpnRun, reason: String) {
        run.executor.clearResponseCache()
        AppLog.d(TAG) { "DNS L2 cache cleared: $reason" }
    }

    /**
     * 切网时只丢弃 in-flight 合并（旧网络上的抓包不能再被 join），L2 条目
     * 保留：过期行以 serve-stale 先行应答并后台刷新，避免冷启动风暴。
     */
    private fun softenResponseCacheForNetwork(run: VpnRun, reason: String) {
        run.executor.onDefaultNetworkChanged()
        run.scope.launch { run.executor.prewarm(run.servers) }
        AppLog.d(TAG) { "DNS L2 cache kept for stale-serve: $reason" }
    }

    private fun isSupportedDnsServer(server: DnsServer): Boolean {
        return server.isEnabled
    }
}
