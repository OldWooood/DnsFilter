package com.deatrg.dnsfilter.data.remote

import android.content.Context
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.data.local.BlocklistCacheManager
import com.deatrg.dnsfilter.domain.model.FilterList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DomainFilter(
    private val context: Context,
    private val okHttpClient: OkHttpClient
) {

    companion object {
        private const val TAG = "DomainFilter"
        private const val HTTP_NOT_MODIFIED = 304

        // 下载硬上限：防止误配/恶意服务器用无限流或 slow-drip 耗尽内存与磁盘。
        // 超限即整单失败且不覆盖旧缓存（见 fetchAndApply）。
        private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
        private const val MAX_DOWNLOAD_LINES = 4_000_000L

        // 与二进制缓存格式上限对齐（decodeBlocklistBinary 同样拒绝超过此数目的文件）。
        private const val MAX_DOWNLOAD_DOMAINS = BlocklistCacheManager.BIN_MAX_DOMAINS

        // 并行下载上限：用户列表数通常为个位数，此上限只防病态配置下的并发洪泛。
        private const val MAX_PARALLEL_DOWNLOADS = 4
    }

    private val cacheManager = BlocklistCacheManager(context)

    @Volatile
    private var blockedDomains: Set<String> = emptySet()

    @Volatile
    private var filterListsToLoad: List<FilterList> = emptyList()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _filterListCount = MutableStateFlow(0)
    val filterListCount: StateFlow<Int> = _filterListCount.asStateFlow()

    // 下载进度：已下载数量 / 总数
    private val _downloadProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val downloadProgress: StateFlow<Pair<Int, Int>?> = _downloadProgress.asStateFlow()

    private val _cacheVersion = MutableStateFlow(0L)
    val cacheVersion: StateFlow<Long> = _cacheVersion.asStateFlow()

    private val cacheVersionCounter = AtomicLong(0L)

    /**
     * 设置要加载的过滤列表（从本地缓存加载，如果没有缓存则标记需要下载）
     */
    suspend fun setFilterLists(filterLists: List<FilterList>) = withContext(Dispatchers.IO) {
        val enabled = filterLists.filter { it.isEnabled }
        filterListsToLoad = enabled

        // 注意：这里不清 blockedDomains——旧集合一直服务到新数据 merge 完成并原子替换，
        // 避免更新窗口内出现"零拦截"的广告放行期。
        _isLoading.value = false
        _downloadProgress.value = null

        // 如果没有启用的过滤列表，直接标记为已加载（空 blocklist 是合法状态）
        if (enabled.isEmpty()) {
            blockedDomains = emptySet()
            _filterListCount.value = 0
            AppLog.d(TAG) { "No filter lists enabled, marking as loaded with empty blocklist" }
            _isLoaded.value = true
            return@withContext
        }

        // 并行从本地缓存加载
        val cachedBlocklists = coroutineScope {
            enabled.map { list -> async { cacheManager.loadBlocklist(list) } }.awaitAll()
        }
        applyMergedDomains(cachedBlocklists.filterNotNull())
    }

    /**
     * 仅更新待加载列表（不读缓存、不发布），供随后调用 [loadFilterLists] 的
     * 路径使用，避免"setFilterLists 预加载一遍 + loadFilterLists 再加载一遍"
     * 的重复全量解析。无启用列表时与 [setFilterLists] 语义一致：清空内存集。
     */
    fun updateFilterListsToLoad(filterLists: List<FilterList>) {
        val enabled = filterLists.filter { it.isEnabled }
        filterListsToLoad = enabled
        if (enabled.isEmpty()) {
            blockedDomains = emptySet()
            _filterListCount.value = 0
            _isLoaded.value = true
        }
    }

    /**
     * 下载并更新指定过滤列表
     * @return 下载的域名数量，null 表示下载失败
     */
    suspend fun downloadFilterList(filterList: FilterList): Int? = withContext(Dispatchers.IO) {
        downloadFilterListDomains(filterList)?.size
    }

    private suspend fun downloadFilterListDomains(filterList: FilterList): Set<String>? = withContext(Dispatchers.IO) {
        try {
            AppLog.d(TAG) { "Downloading filter list: ${filterList.name} from ${filterList.url}" }

            // 条件请求：内容未变时服务器回 304，省流量省电省解析（每日自动更新的主力路径）
            val conditionalHeaders = cacheManager.getConditionalHeaders(filterList)
            when (val outcome = fetchAndApply(filterList, conditionalHeaders)) {
                is DownloadOutcome.Success -> outcome.domains
                // 条件命中 304 但本地缓存文件缺失/损坏：本地没有消息体，无条件重拉一次
                DownloadOutcome.NotModifiedWithoutCache ->
                    when (val retry = fetchAndApply(filterList, null)) {
                        is DownloadOutcome.Success -> retry.domains
                        else -> null
                    }
                DownloadOutcome.Failed -> null
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to download ${filterList.name}" }
            null
        }
    }

    /** 下载结果：304 但本地缓存缺失时必须无条件重拉，区别于普通失败。 */
    private sealed interface DownloadOutcome {
        data class Success(val domains: Set<String>) : DownloadOutcome
        data object NotModifiedWithoutCache : DownloadOutcome
        data object Failed : DownloadOutcome
    }

    private suspend fun fetchAndApply(
        filterList: FilterList,
        conditionalHeaders: Map<String, String>?
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val requestBuilder = Request.Builder().url(filterList.url).get()
        conditionalHeaders?.forEach { (name, value) -> requestBuilder.header(name, value) }

        val response = try {
            okHttpClient.newCall(requestBuilder.build()).execute()
        } catch (e: Exception) {
            AppLog.w(TAG) { "Network error downloading ${filterList.name}: ${e.message}" }
            return@withContext DownloadOutcome.Failed
        }

        response.use {
            if (it.code == HTTP_NOT_MODIFIED) {
                val cached = cacheManager.loadBlocklist(filterList)
                if (cached != null) {
                    // 内容未变：只刷新元数据时间戳（并采纳 304 携带的新验证器），跳过解析与写盘
                    cacheManager.markCacheFresh(
                        filterList,
                        etag = it.header("ETag"),
                        lastModified = it.header("Last-Modified")
                    )
                    notifyCacheChanged()
                    AppLog.d(TAG) {
                        "Filter list ${filterList.name} unchanged (304), kept ${cached.size} domains"
                    }
                    DownloadOutcome.Success(cached)
                } else {
                    DownloadOutcome.NotModifiedWithoutCache
                }
            } else if (it.isSuccessful) {
                val body = it.body ?: return@withContext DownloadOutcome.Failed
                val domains = mutableSetOf<String>()
                // 流式计数三道上限（字节由 CountingInputStream 在读取层拦截，行/域名在此拦截）；
                // 任一超限整单失败且不写缓存，避免坏数据覆盖旧的有效规则。
                var lineCount = 0L
                var exceededLimit = false
                try {
                    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    val counting = CountingInputStream(body.byteStream(), MAX_DOWNLOAD_BYTES)
                    BufferedReader(InputStreamReader(counting, charset)).use { reader ->
                        while (true) {
                            val rawLine = reader.readLine() ?: break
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
                    // CountingInputStream 超限（或其它读错误）：与无数据时一致按失败处理。
                    AppLog.w(TAG) { "Failed to read ${filterList.name}: ${e.message}" }
                    exceededLimit = true
                }
                if (exceededLimit) {
                    AppLog.w(TAG) {
                        "Blocklist ${filterList.name} rejected: download limit exceeded " +
                            "(lines=$lineCount domains=${domains.size})"
                    }
                    return@withContext DownloadOutcome.Failed
                }

                // 保存到缓存（连同验证器头，供下次条件请求使用）
                cacheManager.saveBlocklist(
                    filterList,
                    domains,
                    etag = it.header("ETag"),
                    lastModified = it.header("Last-Modified")
                )
                notifyCacheChanged()

                AppLog.d(TAG) { "Downloaded ${domains.size} domains for ${filterList.name}" }
                DownloadOutcome.Success(domains)
            } else {
                AppLog.w(TAG) { "Failed to download ${filterList.name}: HTTP ${it.code}" }
                DownloadOutcome.Failed
            }
        }
    }

    /**
     * Load enabled filter lists from cache, downloading missing or expired lists.
     * @param forceReload Force a download and skip the 24-hour cache freshness check.
     * @return true when usable blocklist data is available.
     */
    suspend fun loadFilterLists(forceReload: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (_isLoading.value) return@withContext _isLoaded.value

        val lists = filterListsToLoad

        // 如果没有需要加载的列表，直接返回 true（空 blocklist 是合法状态）
        if (lists.isEmpty()) {
            _isLoaded.value = true
            AppLog.d(TAG) { "No filter lists to load, returning success with empty blocklist" }
            return@withContext true
        }

        _isLoading.value = true
        _downloadProgress.value = Pair(0, lists.size)

        try {
            // 各列表并行下载/加载（上限 MAX_PARALLEL_DOWNLOADS 个并发），互不阻塞
            val sources = coroutineScope {
                val completed = AtomicInteger(0)
                val semaphore = Semaphore(MAX_PARALLEL_DOWNLOADS)
                lists.map { filterList ->
                    async {
                        semaphore.withPermit {
                            val result = obtainDomains(filterList, forceReload)
                            _downloadProgress.value = Pair(completed.incrementAndGet(), lists.size)
                            result
                        }
                    }
                }.awaitAll()
            }

            applyMergedDomains(sources.filterNotNull())
            _isLoaded.value
        } finally {
            _isLoading.value = false
            _downloadProgress.value = null
        }
    }

    /** 缓存优先；过期或强制刷新时下载，下载失败回退旧缓存。 */
    private suspend fun obtainDomains(filterList: FilterList, forceReload: Boolean): Set<String>? {
        val hasCache = cacheManager.hasCache(filterList)

        return if (hasCache && !forceReload && !cacheManager.needsUpdate(filterList)) {
            cacheManager.loadBlocklist(filterList)
        } else {
            downloadFilterListDomains(filterList) ?: run {
                if (hasCache) {
                    AppLog.w(TAG) { "Download failed for ${filterList.name}, using old cache" }
                    cacheManager.loadBlocklist(filterList)
                } else {
                    null
                }
            }
        }
    }

    /**
     * 移除过滤列表
     */
    suspend fun removeFilterList(filterList: FilterList) = withContext(Dispatchers.IO) {
        cacheManager.clearCache(filterList)
    }

    /**
     * 从缓存重新加载所有列表
     */
    suspend fun reloadAllFromCache() = withContext(Dispatchers.IO) {
        val cachedBlocklists = coroutineScope {
            filterListsToLoad.map { list -> async { cacheManager.loadBlocklist(list) } }.awaitAll()
        }
        applyMergedDomains(cachedBlocklists.filterNotNull())
    }

    /** 合并各列表域名（忽略通配符条目）并原子发布到内存与状态流。 */
    private fun applyMergedDomains(sources: List<Set<String>>) {
        var capacityHint = 0
        sources.forEach { capacityHint += it.size }
        val merged = HashSet<String>(capacityHint.coerceAtLeast(1000))
        sources.forEach { source ->
            source.forEach { domain ->
                if (!domain.contains("*")) {
                    merged.add(domain)
                }
            }
        }

        // build-then-swap：先在临时集合里 merge 完再一次替换引用，旧数据一直服务到此刻。
        blockedDomains = merged
        _filterListCount.value = merged.size
        // 拿到任一可用数据源即视为"已就绪"：纯通配符列表 merge 为空是合法的空拦截状态；
        // 只有"启用的列表一个都拿不到数据"才算未加载（VPN 启动会被 NoBlocklistData 拦下）。
        _isLoaded.value = sources.isNotEmpty()
        AppLog.d(TAG) { "Blocklist updated: ${merged.size} domains from ${sources.size} lists" }
    }

    fun isDomainBlocked(domain: String): Boolean {
        return blockedDomains.contains(domain)
    }

    /**
     * 是否有待加载列表缺缓存或已过 24 小时新鲜度。含同步元数据文件 IO，
     * 调用方应在 IO 线程执行，且此前已通过 [updateFilterListsToLoad] 设定列表。
     * 供开机/启动时的"过期补跑"判断使用。
     */
    fun hasStaleLists(): Boolean =
        filterListsToLoad.any { list ->
            !cacheManager.hasCache(list) || cacheManager.needsUpdate(list)
        }

    /**
     * 获取指定过滤列表的最后更新时间
     */
    fun getFilterLastUpdated(filterList: FilterList): Long? {
        return cacheManager.getLastUpdated(filterList)
    }

    private fun notifyCacheChanged() {
        _cacheVersion.value = cacheVersionCounter.incrementAndGet()
    }
}

/**
 * 解析 hosts 格式行（`0.0.0.0 domain` / `127.0.0.1 domain`）或纯域名行，
 * 返回小写化并去掉尾部点的域名；无法解析时返回 null。
 */
internal fun parseHostLine(rawLine: String): String? {
    val line = rawLine.trim()
    if (line.isEmpty() || line[0] == '#') return null

    val firstWhitespace = line.indexOfFirst { it.isWhitespace() }
    if (firstWhitespace >= 0) {
        val firstToken = line.substring(0, firstWhitespace)
        if (firstToken != "0.0.0.0" && firstToken != "127.0.0.1") {
            // 纯域名行带行内注释/尾随 token（如 "ads.example.com # note"）：
            // 首 token 本身即域名；但 IP 字面量开头的行仍拒绝（保持历史语义，
            // 如 "192.168.1.1 ads.example.com" 与 "::1 localhost"）。
            val domain = firstToken.lowercase().trimEnd('.')
            return if (domain.contains(".") && !looksLikeIpLiteral(domain)) domain else null
        }

        var domainStart = firstWhitespace + 1
        while (domainStart < line.length && line[domainStart].isWhitespace()) {
            domainStart++
        }
        if (domainStart >= line.length) return null

        var domainEnd = domainStart
        while (domainEnd < line.length && !line[domainEnd].isWhitespace()) {
            domainEnd++
        }
        val domain = line.substring(domainStart, domainEnd).lowercase().trimEnd('.')
        return if (domain.isNotEmpty()) domain else null
    }

    return if (line.contains(".") && !looksLikeIpLiteral(line)) {
        line.lowercase().trimEnd('.')
    } else {
        null
    }
}

/** 仅由数字和点组成（如 `0.0.0.0`）的 token 是 IP 字面量，不是可拦截的域名。 */
private fun looksLikeIpLiteral(token: String): Boolean {
    return token.isNotEmpty() && token.all { it.isDigit() || it == '.' }
}

/**
 * 计数字节的输入流：累计读取超过 [maxBytes] 时抛 [IOException]，
 * 使下载方可以整单放弃而不继续消耗内存/流量。
 *
 * 注意调用方通常在其上套 BufferedReader（默认 8 KB 缓冲预读），
 * 因此实际多读的字节至多为一个缓冲块量级，相对上限可忽略。
 */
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
        if (bytesRead > maxBytes) {
            throw IOException("Download exceeds limit of $maxBytes bytes")
        }
    }
}
