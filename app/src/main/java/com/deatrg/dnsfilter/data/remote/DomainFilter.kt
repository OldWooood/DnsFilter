package com.deatrg.dnsfilter.data.remote

import android.content.Context
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.data.local.BlocklistCacheManager
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class DomainFilter(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val refreshTimeoutMillis: Long = REFRESH_TIMEOUT_MILLIS,
    private val maxDownloadDomains: Int = MAX_DOWNLOAD_DOMAINS,
    private val maxMergedDomains: Int = MAX_MERGED_DOMAINS
) {

    companion object {
        private const val TAG = "DomainFilter"
        private const val HTTP_NOT_MODIFIED = 304

        // 下载与解析上限均为整表拒绝，防止异常响应耗尽内存；旧缓存始终保留到最后。
        private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
        private const val MAX_DOWNLOAD_LINES = 4_000_000L
        private const val MAX_LINE_CHARS = 16 * 1024
        // 线上堆预算独立于二进制格式的兼容上限。50 万域名在旧集+新集+
        // 并行源集合同时存在时仍可能占用数百 MB，不能再按磁盘大小估算堆。
        private const val MAX_DOWNLOAD_DOMAINS = 500_000
        private const val MAX_MERGED_DOMAINS = 500_000
        private const val MAX_PARALLEL_DOWNLOADS = 2

        // 整体刷新必须早于 Receiver 的 10 分钟 WakeLock 到期，留出清理和重试调度时间。
        internal const val REFRESH_TIMEOUT_MILLIS = 7 * 60 * 1000L
    }

    private val cacheManager = BlocklistCacheManager(context, ioDispatcher)

    /** 规则版本与规则集作为单个不可变快照发布/读取，避免读到跨发布的错配组合。 */
    @Volatile
    private var currentRules = RulesSnapshot(0L, emptySet())

    private val configurationLock = Any()

    // 列表与代次合为一个不可变快照单次 volatile 读出，避免两次读之间配置变更
    // 把旧列表配到新代次上（setFilterLists 的发布校验依赖这一配对一致性）。
    private data class ConfigurationSnapshot(
        val lists: List<FilterList>,
        val generation: Long
    )

    @Volatile
    private var configuration = ConfigurationSnapshot(emptyList(), 0L)

    @Volatile
    private var publishedGeneration: Long? = null

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _filterListCount = MutableStateFlow(0)
    val filterListCount: StateFlow<Int> = _filterListCount.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val downloadProgress: StateFlow<Pair<Int, Int>?> = _downloadProgress.asStateFlow()

    /** 仅表示磁盘元数据变化，用于刷新 UI 的更新时间。 */
    private val _cacheVersion = MutableStateFlow(0L)
    val cacheVersion: StateFlow<Long> = _cacheVersion.asStateFlow()

    /** 每次内存规则发布（包括合法空集）都递增，供 VPN 使派生 CNAME verdict 失效。 */
    private val _rulesVersion = MutableStateFlow(0L)
    val rulesVersion: StateFlow<Long> = _rulesVersion.asStateFlow()

    private val cacheVersionCounter = AtomicLong(0L)

    private data class LoadOperation(
        val generation: Long,
        val lists: List<FilterList>,
        val forceReload: Boolean,
        val result: CompletableDeferred<FilterRefreshResult> = CompletableDeferred()
    )

    private val loadOperationLock = Any()
    private val loadOperationScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var activeLoadOperation: LoadOperation? = null

    /** 缓存二进制文件名只按列表 id 生成，复用前必须确认它仍属于当前 URL。 */
    private suspend fun loadCachedBlocklistForCurrentUrl(filterList: FilterList): Set<String>? {
        if (!cacheManager.isCacheForCurrentUrl(filterList)) return null
        return cacheManager.loadBlocklist(filterList)
    }

    /** 更新配置并仅从缓存发布；不清空旧集后再加载，避免零拦截窗口。 */
    suspend fun setFilterLists(filterLists: List<FilterList>) = withContext(ioDispatcher) {
        updateFilterListsToLoad(filterLists)
        val snapshot = configuration
        val lists = snapshot.lists
        if (lists.isEmpty()) return@withContext
        val merged = collectAndMerge(lists) { list ->
            ListDomains(list.id, loadCachedBlocklistForCurrentUrl(list), refreshed = true)
        }
        // 配置同步必须发布本次合并结果（超限的源由 collectAndMerge 整表排除），
        // 否则删除/停用后旧规则会残留在内存集中。
        publishMergedDomains(snapshot.generation, merged.domains, merged.usableSourceCount)
    }

    /**
     * 进程启动兜底：只从磁盘缓存合并并发布规则，不下载、不覆盖并发刷新已经发布的
     * 新规则。用于 always-on/START_STICKY 且 UI 从未打开、内存规则为空的场景。
     *
     * @return true 表示当前配置已有可用规则（从缓存发布或此前已发布）；false 表示
     * 存在缺失/损坏/URL 不匹配或并发配置变更的列表，调用方应随后执行正常的
     * [loadFilterLists] 单飞刷新。
     */
    suspend fun publishCachedRulesIfUnpublished(filterLists: List<FilterList>): Boolean =
        withContext(ioDispatcher) {
            updateFilterListsToLoad(filterLists)
            val snapshot = configuration
            if (publishedGeneration == snapshot.generation && _isLoaded.value) return@withContext true
            val lists = snapshot.lists
            if (lists.isEmpty()) return@withContext true
            val merged = collectAndMerge(lists) { list ->
                ListDomains(list.id, loadCachedBlocklistForCurrentUrl(list), refreshed = true)
            }
            synchronized(configurationLock) {
                if (snapshot.generation != configuration.generation) return@synchronized false
                if (publishedGeneration == snapshot.generation && _isLoaded.value) return@synchronized true
                publishMergedDomainsLocked(snapshot.generation, merged.domains, merged.usableSourceCount)
                merged.failedListIds.isEmpty()
            }
        }

    /**
     * 只更新随后 loadFilterLists 使用的配置。内容真正变化时推进 generation，
     * 使正在进行的旧刷新无法重新发布已删除或停用的规则。
     */
    fun updateFilterListsToLoad(filterLists: List<FilterList>) {
        val enabled = filterLists.filter { it.isEnabled }
        synchronized(configurationLock) {
            val current = configuration
            if (current.lists != enabled) {
                configuration = ConfigurationSnapshot(enabled, current.generation + 1)
            }
            if (enabled.isEmpty()) {
                publishMergedDomainsLocked(configuration.generation, emptySet(), usableSourceCount = 0)
            }
        }
    }

    private suspend fun downloadFilterListDomains(filterList: FilterList): Set<String>? {
        return try {
            AppLog.d(TAG) { "Downloading filter list: ${filterList.name} from ${filterList.url}" }
            val conditionalHeaders = cacheManager.getConditionalHeaders(filterList)
            when (val outcome = fetchAndApply(filterList, conditionalHeaders)) {
                is DownloadOutcome.Success -> outcome.domains
                DownloadOutcome.NotModifiedWithoutCache -> {
                    // 304 没有响应体；坏缓存时只允许这一次无条件 GET。
                    when (val retry = fetchAndApply(filterList, null)) {
                        is DownloadOutcome.Success -> retry.domains
                        else -> null
                    }
                }
                DownloadOutcome.Failed -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to download or persist ${filterList.name}" }
            null
        }
    }

    private sealed interface DownloadOutcome {
        data class Success(val domains: Set<String>) : DownloadOutcome
        data object NotModifiedWithoutCache : DownloadOutcome
        data object Failed : DownloadOutcome
    }

    private suspend fun fetchAndApply(
        filterList: FilterList,
        conditionalHeaders: Map<String, String>?
    ): DownloadOutcome {
        // 下载期间配置可能被删除/停用：落盘前在缓存互斥内复核代次，迟到结果不写盘。
        val generationAtFetch = configuration.generation
        val saveGuard = { configuration.generation == generationAtFetch }
        val requestBuilder = Request.Builder().url(filterList.url).get()
        conditionalHeaders?.forEach { (name, value) -> requestBuilder.header(name, value) }

        val response = try {
            okHttpClient.newCall(requestBuilder.build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG) { "Network error downloading ${filterList.name}: ${e.message}" }
            return DownloadOutcome.Failed
        }

        response.use {
            if (it.code == HTTP_NOT_MODIFIED) {
                // 仅当磁盘二进制确属当前 URL 时才采纳 304；否则按无缓存处理走无条件重试，
                // 避免把旧 URL 的内容在当前 URL 下“续期”。
                val cached = if (cacheManager.isCacheForCurrentUrl(filterList)) {
                    cacheManager.loadBlocklist(filterList)
                } else {
                    null
                }
                if (cached == null) return DownloadOutcome.NotModifiedWithoutCache

                // markCacheFresh 的写盘失败会向上抛出，本列表不会被算作刷新成功。
                cacheManager.markCacheFresh(
                    filterList,
                    domainCount = cached.size,
                    etag = it.header("ETag"),
                    lastModified = it.header("Last-Modified"),
                    saveGuard = saveGuard
                )
                notifyCacheChanged()
                AppLog.d(TAG) { "Filter list ${filterList.name} unchanged (304)" }
                return DownloadOutcome.Success(cached)
            }

            if (!it.isSuccessful) {
                AppLog.w(TAG) { "Failed to download ${filterList.name}: HTTP ${it.code}" }
                return DownloadOutcome.Failed
            }
            val body = it.body
            // captive portal / 错误页常以 200+HTML 出现：整单按失败处理，保留旧缓存走回退，
            // 绝不把错误页当规则覆盖好缓存并续期。
            val contentType = body.contentType()
            if (contentType?.type == "text" && contentType.subtype == "html") {
                AppLog.w(TAG) { "Blocklist ${filterList.name} rejected: HTML response" }
                return DownloadOutcome.Failed
            }
            val domains = mutableSetOf<String>()
            var lineCount = 0L
            var exceededLimit = false
            try {
                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val counting = CountingInputStream(body.byteStream(), MAX_DOWNLOAD_BYTES)
                val fetchJob = currentCoroutineContext()[Job]
                BufferedReader(InputStreamReader(counting, charset)).use { reader ->
                    while (true) {
                        // 阻塞 read 返回后及时响应整体 deadline/取消；Response.use 会终止后续读取。
                        currentCoroutineContext().ensureActive()
                        val rawLine = try {
                            reader.readLineLimited(MAX_LINE_CHARS) { fetchJob?.ensureActive() }
                        } catch (_: LineTooLongException) {
                            // 单行超限只跳过该行（readLineLimited 已排空行尾），不整单拒绝。
                            continue
                        } ?: break
                        if (++lineCount > MAX_DOWNLOAD_LINES) {
                            exceededLimit = true
                            break
                        }
                        val line = rawLine.trim()
                        if (line.isEmpty() || line.startsWith("#")) continue
                        val domain = parseHostLine(line)
                        if (domain != null) {
                            domains.add(domain)
                            if (domains.size > maxDownloadDomains) {
                                exceededLimit = true
                                break
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                AppLog.w(TAG) { "Failed to read ${filterList.name}: ${e.message}" }
                exceededLimit = true
            }
            if (exceededLimit) {
                AppLog.w(TAG) {
                    "Blocklist ${filterList.name} rejected: size/line/domain limit exceeded " +
                        "(lines=$lineCount domains=${domains.size})"
                }
                return DownloadOutcome.Failed
            }

            if (domains.isEmpty()) {
                // 200 但无可用域名的响应多为错误页/空响应：按失败处理，
                // 由 obtainDomains 回退旧缓存而不是覆盖并续期。
                AppLog.w(TAG) { "Blocklist ${filterList.name} rejected: no usable domains" }
                return DownloadOutcome.Failed
            }

            cacheManager.saveBlocklist(
                filterList,
                domains,
                etag = it.header("ETag"),
                lastModified = it.header("Last-Modified"),
                saveGuard = saveGuard
            )
            notifyCacheChanged()
            AppLog.d(TAG) { "Downloaded ${domains.size} domains for ${filterList.name}" }
            return DownloadOutcome.Success(domains)
        }
    }

    /**
     * 真正 single-flight：并发调用等待同一个共享结果，而不是看到 isLoading 就返回。
     * 若等待期间配置 generation 改变，调用方会共同等待针对新配置的下一轮操作。
     */
    suspend fun loadFilterLists(forceReload: Boolean = false): FilterRefreshResult =
        withContext(ioDispatcher) {
            while (true) {
                val operation = synchronized(loadOperationLock) {
                    activeLoadOperation ?: newLoadOperation(forceReload).also {
                        activeLoadOperation = it
                        _isLoading.value = true
                        _downloadProgress.value = Pair(0, it.lists.size)
                        executeLoadOperation(it)
                    }
                }

                val result = operation.result.await()
                if (operation.generation == configuration.generation &&
                    (!forceReload || operation.forceReload)
                ) {
                    return@withContext result
                }
            }
            error("unreachable")
        }

    /** 调用方必须持有 loadOperationLock，并已完成 activeLoadOperation 发布。 */
    private fun newLoadOperation(forceReload: Boolean): LoadOperation {
        val snapshot = configuration
        return LoadOperation(
            generation = snapshot.generation,
            lists = snapshot.lists,
            forceReload = forceReload
        )
    }

    private fun executeLoadOperation(operation: LoadOperation) {
        loadOperationScope.launch {
            var result: FilterRefreshResult? = null
            var failure: Throwable? = null
            try {
                result = withTimeoutOrNull(refreshTimeoutMillis) {
                    performLoad(operation)
                } ?: FilterRefreshResult(
                    hasUsableData = hasUsableDataFor(operation.generation),
                    allListsRefreshed = false,
                    failedListIds = operation.lists.mapTo(mutableSetOf()) { it.id }
                )
            } catch (e: CancellationException) {
                failure = e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Unexpected blocklist refresh failure" }
                failure = e
            } catch (e: Throwable) {
                // Error（如合并大集时的 OOM）也必须走下面的复位与 deferred 完成，
                // 否则 single-flight 会留下一个无人完成的僵尸操作，之后所有调用永久挂起。
                AppLog.e(TAG, e) { "Unexpected blocklist refresh failure" }
                failure = e
            }

            synchronized(loadOperationLock) {
                // 只有仍是当前操作的那一轮才能复位共享 loading/progress。
                if (activeLoadOperation === operation) {
                    activeLoadOperation = null
                    _isLoading.value = false
                    _downloadProgress.value = null
                }
            }
            failure?.let { operation.result.completeExceptionally(it) }
                ?: operation.result.complete(result!!)
        }
    }

    private suspend fun performLoad(operation: LoadOperation): FilterRefreshResult {
        if (operation.lists.isEmpty()) {
            val published = publishMergedDomains(operation.generation, emptySet(), usableSourceCount = 0)
            return FilterRefreshResult(
                hasUsableData = published || hasUsableDataFor(operation.generation),
                allListsRefreshed = published,
                failedListIds = if (published) emptySet() else operation.lists.mapTo(mutableSetOf()) { it.id }
            )
        }

        val merged = collectAndMerge(operation.lists) { list -> obtainDomains(list, operation.forceReload) }
        val failedIds = merged.failedListIds
        // 合并超限的源已在 collectAndMerge 中整表排除并计入 failedIds，
        // 其余源照常发布子集；不再发布空集清空全部过滤。
        val canPreserveCurrentRules = publishedGeneration == operation.generation && _isLoaded.value
        val shouldPublish = merged.usableSourceCount > 0 || !canPreserveCurrentRules
        val published = if (shouldPublish) {
            publishMergedDomains(operation.generation, merged.domains, merged.usableSourceCount)
        } else {
            true // 同配置全部下载失败，继续原子保留上一轮已发布规则。
        }
        val currentFailures = if (published) failedIds else operation.lists.mapTo(mutableSetOf()) { it.id }
        return FilterRefreshResult(
            hasUsableData = hasUsableDataFor(operation.generation),
            allListsRefreshed = published && failedIds.isEmpty(),
            failedListIds = currentFailures
        )
    }

    private data class ListDomains(
        val listId: String,
        val domains: Set<String>?,
        val refreshed: Boolean
    )

    private data class MergeResult(
        val domains: Set<String>,
        val usableSourceCount: Int,
        val failedListIds: Set<String>,
        val exceededLimit: Boolean
    )

    /**
     * 下载仍最多四路并行，但结果通过 rendezvous channel 逐表交给消费者合并。
     * 不使用 awaitAll，完成后不会同时保留所有源 Set；每一源合并完即可被 GC。
     */
    private suspend fun collectAndMerge(
        lists: List<FilterList>,
        producer: suspend (FilterList) -> ListDomains
    ): MergeResult = coroutineScope {
        val merged = HashSet<String>()
        val failedIds = mutableSetOf<String>()
        var usableSources = 0
        var exceededLimit = false
        val results = Channel<ListDomains>(Channel.RENDEZVOUS)
        val semaphore = Semaphore(MAX_PARALLEL_DOWNLOADS)

        lists.forEach { list ->
            launch {
                semaphore.withPermit {
                    // 单表生产/读缓存抛错只记为该表失败，不取消整轮（其余表照常合并发布）。
                    val result = try {
                        producer(list)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.e(TAG, e) { "Failed to obtain blocklist ${list.name}" }
                        ListDomains(list.id, null, refreshed = false)
                    }
                    // 发送也纳入许可：最多只有 MAX_PARALLEL_DOWNLOADS 个完整源 Set
                    // 能同时等待消费者，避免大列表在 rendezvous channel 前堆积。
                    results.send(result)
                }
            }
        }

        repeat(lists.size) { index ->
            val result = results.receive()
            if (!result.refreshed || result.domains == null) failedIds += result.listId
            val source = result.domains
            if (source != null) {
                // 合并上限按整表判断：整表加入会超限时整表排除（记失败、其余表照常），
                // 不做命中上限即截断的半成品合并——截断子集的构成取决于完成顺序，不可预测。
                var additions = 0
                for (domain in source) {
                    if (!domain.contains("*") && !merged.contains(domain)) additions++
                }
                if (merged.size + additions > maxMergedDomains) {
                    exceededLimit = true
                    failedIds += result.listId
                } else {
                    usableSources++
                    for (domain in source) {
                        if (!domain.contains("*")) merged += domain
                    }
                }
            }
            if (activeLoadOperation?.let { it.lists === lists } == true) {
                _downloadProgress.value = Pair(index + 1, lists.size)
            }
        }
        MergeResult(merged, usableSources, failedIds, exceededLimit)
    }

    /** 缓存优先；新鲜但损坏的缓存会继续走下载，下载失败才尝试旧缓存回退。 */
    private suspend fun obtainDomains(filterList: FilterList, forceReload: Boolean): ListDomains {
        val hasCache = cacheManager.hasCache(filterList)
        if (hasCache && !forceReload && !cacheManager.needsUpdate(filterList)) {
            cacheManager.loadBlocklist(filterList)?.let {
                return ListDomains(filterList.id, it, refreshed = true)
            }
            AppLog.w(TAG) { "Fresh cache for ${filterList.name} is unreadable; downloading again" }
        }

        val downloaded = downloadFilterListDomains(filterList)
        if (downloaded != null) return ListDomains(filterList.id, downloaded, refreshed = true)

        // 回退只允许用确属当前 URL 的缓存；URL 已变更时旧二进制是上一来源的规则，不再续用。
        val fallback = if (hasCache && cacheManager.isCacheForCurrentUrl(filterList)) {
            cacheManager.loadBlocklist(filterList)
        } else {
            null
        }
        if (fallback != null) {
            AppLog.w(TAG) { "Download failed for ${filterList.name}, using old cache" }
        }
        return ListDomains(filterList.id, fallback, refreshed = false)
    }

    suspend fun removeFilterList(filterList: FilterList) = withContext(ioDispatcher) {
        cacheManager.clearCache(filterList)
    }

    /** generation 检查与交换引用在同一锁内，配置变更不能和发布交错。 */
    private fun publishMergedDomains(
        generation: Long,
        merged: Set<String>,
        usableSourceCount: Int
    ): Boolean = synchronized(configurationLock) {
        if (generation != configuration.generation) return@synchronized false
        publishMergedDomainsLocked(generation, merged, usableSourceCount)
        true
    }

    private fun publishMergedDomainsLocked(
        generation: Long,
        merged: Set<String>,
        usableSourceCount: Int
    ) {
        // build-then-swap：merge 完整结束后才一次性替换，读取方永远看到完整旧集或新集。
        val previousRules = currentRules
        if (merged != previousRules.blockedDomains) {
            val nextVersion = _rulesVersion.value + 1
            currentRules = RulesSnapshot(nextVersion, merged)
            _rulesVersion.value = nextVersion
        }
        _filterListCount.value = merged.size
        _isLoaded.value = usableSourceCount > 0 || configuration.lists.isEmpty()
        publishedGeneration = generation
        AppLog.d(TAG) { "Blocklist published: ${merged.size} domains from $usableSourceCount lists" }
    }

    private fun hasUsableDataFor(generation: Long): Boolean {
        return publishedGeneration == generation && _isLoaded.value
    }

    /** 一次发布对应的规则版本与不可变规则集引用（两者作为单个 volatile 值整体替换）。 */
    internal data class RulesSnapshot(
        val version: Long,
        val blockedDomains: Set<String>
    )

    /** 无锁一致快照：一次 volatile 读取得到互相匹配的版本号与规则集。 */
    internal fun rulesSnapshot(): RulesSnapshot = currentRules

    fun isDomainBlocked(domain: String): Boolean = currentRules.blockedDomains.contains(domain)

    fun hasStaleLists(): Boolean = configuration.lists.any { list ->
        !cacheManager.hasCache(list) || cacheManager.needsUpdate(list)
    }

    fun getFilterLastUpdated(filterList: FilterList): Long? = cacheManager.getLastUpdated(filterList)

    private fun notifyCacheChanged() {
        _cacheVersion.value = cacheVersionCounter.incrementAndGet()
    }
}

/** 可取消的 OkHttp 请求：整体 deadline 到期会 cancel Call，而非卡在 blocking receive/read。 */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWith(Result.failure(e))
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, value, _ -> value.close() }
        }
    })
}

/** 单行超过上限：行尾已由 [readLineLimited] 排空，调用方跳过该行并继续读后续行。 */
internal class LineTooLongException(maxChars: Int) :
    IOException("Blocklist line exceeds $maxChars characters")

/**
 * 有界行读取：不像 BufferedReader.readLine 那样先给异常单行分配无限内存。
 * 同时正确处理 LF、CRLF 与 CR。超限行排空到行尾后抛 [LineTooLongException]，
 * 由调用方跳过该行（单行垃圾不再整单拒绝）；[checkActive] 在每字符前响应取消，
 * 使整体 deadline 不必等到一行读完（慢速滴灌亦然）。
 */
internal fun BufferedReader.readLineLimited(maxChars: Int, checkActive: () -> Unit = {}): String? {
    val line = StringBuilder()
    var tooLong = false
    while (true) {
        checkActive()
        val value = read()
        if (value == -1) {
            if (tooLong) throw LineTooLongException(maxChars)
            return if (line.isEmpty()) null else line.toString()
        }
        when (value.toChar()) {
            '\n' -> {
                if (tooLong) throw LineTooLongException(maxChars)
                return line.toString()
            }
            '\r' -> {
                mark(1)
                if (read() != '\n'.code) reset()
                if (tooLong) throw LineTooLongException(maxChars)
                return line.toString()
            }
            else -> {
                if (line.length >= maxChars) {
                    tooLong = true
                } else if (!tooLong) {
                    line.append(value.toChar())
                }
            }
        }
    }
}

internal fun parseHostLine(rawLine: String): String? {
    val line = rawLine.trim()
    if (line.isEmpty() || line[0] == '#') return null

    val firstWhitespace = line.indexOfFirst { it.isWhitespace() }
    if (firstWhitespace >= 0) {
        val firstToken = line.substring(0, firstWhitespace)
        if (firstToken != "0.0.0.0" && firstToken != "127.0.0.1") {
            val domain = firstToken.lowercase().trimEnd('.')
            return if (domain.contains(".") && !looksLikeIpLiteral(domain)) {
                validBlocklistDomain(domain)
            } else {
                null
            }
        }

        var domainStart = firstWhitespace + 1
        while (domainStart < line.length && line[domainStart].isWhitespace()) domainStart++
        if (domainStart >= line.length) return null
        var domainEnd = domainStart
        while (domainEnd < line.length && !line[domainEnd].isWhitespace()) domainEnd++
        val domain = line.substring(domainStart, domainEnd).lowercase().trimEnd('.')
        return validBlocklistDomain(domain)
    }

    return if (line.contains(".") && !looksLikeIpLiteral(line)) {
        validBlocklistDomain(line.lowercase().trimEnd('.'))
    } else {
        null
    }
}

/** 超过二进制缓存单域名字节上限的 token 按垃圾行跳过，而不是让整表保存失败。 */
private fun validBlocklistDomain(domain: String): String? {
    if (domain.isEmpty() || domain.length > BlocklistCacheManager.BIN_MAX_DOMAIN_BYTES) return null
    return domain.takeIf {
        it.toByteArray(Charsets.UTF_8).size <= BlocklistCacheManager.BIN_MAX_DOMAIN_BYTES
    }
}

private fun looksLikeIpLiteral(token: String): Boolean =
    token.isNotEmpty() && token.all { it.isDigit() || it == '.' }

internal class CountingInputStream(
    delegate: InputStream,
    private val maxBytes: Long
) : FilterInputStream(delegate) {

    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val result = super.read()
        if (result != -1) increment(1)
        return result
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val result = super.read(buffer, offset, length)
        if (result > 0) increment(result)
        return result
    }

    private fun increment(count: Int) {
        bytesRead += count
        if (bytesRead > maxBytes) throw IOException("Download exceeds limit of $maxBytes bytes")
    }
}
