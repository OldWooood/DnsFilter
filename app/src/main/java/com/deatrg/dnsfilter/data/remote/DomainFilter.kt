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
    private val refreshTimeoutMillis: Long = REFRESH_TIMEOUT_MILLIS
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

    @Volatile
    private var blockedDomains: Set<String> = emptySet()

    private val configurationLock = Any()

    @Volatile
    private var filterListsToLoad: List<FilterList> = emptyList()

    @Volatile
    private var configurationGeneration = 0L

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

    /** 更新配置并仅从缓存发布；不清空旧集后再加载，避免零拦截窗口。 */
    suspend fun setFilterLists(filterLists: List<FilterList>) = withContext(ioDispatcher) {
        updateFilterListsToLoad(filterLists)
        val lists = filterListsToLoad
        if (lists.isEmpty()) return@withContext
        val generation = configurationGeneration
        val merged = collectAndMerge(lists) { list ->
            ListDomains(list.id, cacheManager.loadBlocklist(list), refreshed = true)
        }
        if (!merged.exceededLimit) {
            // 配置同步必须发布空结果，以便删除/停用规则立即从内存消失。
            publishMergedDomains(generation, merged.domains, merged.usableSourceCount)
        }
    }

    /**
     * 只更新随后 loadFilterLists 使用的配置。内容真正变化时推进 generation，
     * 使正在进行的旧刷新无法重新发布已删除或停用的规则。
     */
    fun updateFilterListsToLoad(filterLists: List<FilterList>) {
        val enabled = filterLists.filter { it.isEnabled }
        synchronized(configurationLock) {
            if (filterListsToLoad != enabled) {
                filterListsToLoad = enabled
                configurationGeneration++
            }
            if (enabled.isEmpty()) {
                publishMergedDomainsLocked(configurationGeneration, emptySet(), usableSourceCount = 0)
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
                val cached = cacheManager.loadBlocklist(filterList)
                if (cached == null) return DownloadOutcome.NotModifiedWithoutCache

                // markCacheFresh 的写盘失败会向上抛出，本列表不会被算作刷新成功。
                cacheManager.markCacheFresh(
                    filterList,
                    domainCount = cached.size,
                    etag = it.header("ETag"),
                    lastModified = it.header("Last-Modified")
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
            val domains = mutableSetOf<String>()
            var lineCount = 0L
            var exceededLimit = false
            try {
                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                val counting = CountingInputStream(body.byteStream(), MAX_DOWNLOAD_BYTES)
                BufferedReader(InputStreamReader(counting, charset)).use { reader ->
                    while (true) {
                        // 阻塞 read 返回后及时响应整体 deadline/取消；Response.use 会终止后续读取。
                        currentCoroutineContext().ensureActive()
                        val rawLine = reader.readLineLimited(MAX_LINE_CHARS) ?: break
                        if (++lineCount > MAX_DOWNLOAD_LINES) {
                            exceededLimit = true
                            break
                        }
                        val line = rawLine.trim()
                        if (line.isEmpty() || line.startsWith("#")) continue
                        val domain = parseHostLine(line)
                        if (domain != null) {
                            domains.add(domain)
                            if (domains.size > MAX_DOWNLOAD_DOMAINS) {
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

            cacheManager.saveBlocklist(
                filterList,
                domains,
                etag = it.header("ETag"),
                lastModified = it.header("Last-Modified")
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
                if (operation.generation == configurationGeneration &&
                    (!forceReload || operation.forceReload)
                ) {
                    return@withContext result
                }
            }
            error("unreachable")
        }

    /** 调用方必须持有 loadOperationLock，并已完成 activeLoadOperation 发布。 */
    private fun newLoadOperation(forceReload: Boolean): LoadOperation {
        return LoadOperation(
            generation = configurationGeneration,
            lists = filterListsToLoad,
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
        if (merged.exceededLimit) {
            // 不发布截断的规则集。同配置保留旧数据；配置已变化则发布空集以移除旧规则。
            val published = if (publishedGeneration == operation.generation) {
                false
            } else {
                publishMergedDomains(operation.generation, emptySet(), usableSourceCount = 0)
            }
            return FilterRefreshResult(
                hasUsableData = hasUsableDataFor(operation.generation),
                allListsRefreshed = false,
                failedListIds = if (published || failedIds.isNotEmpty()) {
                    failedIds
                } else {
                    operation.lists.mapTo(mutableSetOf()) { it.id }
                }
            )
        }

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
                    val result = producer(list)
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
                usableSources++
                if (!exceededLimit) {
                    for (domain in source) {
                        if (domain.contains("*")) continue
                        if (merged.size >= MAX_MERGED_DOMAINS && !merged.contains(domain)) {
                            exceededLimit = true
                            failedIds += result.listId
                            break
                        }
                        merged += domain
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

        val fallback = if (hasCache) cacheManager.loadBlocklist(filterList) else null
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
        if (generation != configurationGeneration) return@synchronized false
        publishMergedDomainsLocked(generation, merged, usableSourceCount)
        true
    }

    private fun publishMergedDomainsLocked(
        generation: Long,
        merged: Set<String>,
        usableSourceCount: Int
    ) {
        // build-then-swap：merge 完整结束后才一次性替换，读取方永远看到完整旧集或新集。
        blockedDomains = merged
        _filterListCount.value = merged.size
        _isLoaded.value = usableSourceCount > 0 || filterListsToLoad.isEmpty()
        publishedGeneration = generation
        _rulesVersion.value = _rulesVersion.value + 1
        AppLog.d(TAG) { "Blocklist published: ${merged.size} domains from $usableSourceCount lists" }
    }

    private fun hasUsableDataFor(generation: Long): Boolean {
        return publishedGeneration == generation && _isLoaded.value
    }

    fun isDomainBlocked(domain: String): Boolean = blockedDomains.contains(domain)

    fun hasStaleLists(): Boolean = filterListsToLoad.any { list ->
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

/**
 * 有界行读取：不像 BufferedReader.readLine 那样先给异常单行分配无限内存。
 * 同时正确处理 LF、CRLF 与 CR；超限整表拒绝。
 */
internal fun BufferedReader.readLineLimited(maxChars: Int): String? {
    val line = StringBuilder()
    while (true) {
        val value = read()
        if (value == -1) return if (line.isEmpty()) null else line.toString()
        when (value.toChar()) {
            '\n' -> return line.toString()
            '\r' -> {
                mark(1)
                if (read() != '\n'.code) reset()
                return line.toString()
            }
            else -> {
                if (line.length >= maxChars) throw IOException("Blocklist line exceeds $maxChars characters")
                line.append(value.toChar())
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
            return if (domain.contains(".") && !looksLikeIpLiteral(domain)) domain else null
        }

        var domainStart = firstWhitespace + 1
        while (domainStart < line.length && line[domainStart].isWhitespace()) domainStart++
        if (domainStart >= line.length) return null
        var domainEnd = domainStart
        while (domainEnd < line.length && !line[domainEnd].isWhitespace()) domainEnd++
        val domain = line.substring(domainStart, domainEnd).lowercase().trimEnd('.')
        return domain.ifEmpty { null }
    }

    return if (line.contains(".") && !looksLikeIpLiteral(line)) {
        line.lowercase().trimEnd('.')
    } else {
        null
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
