package com.deatrg.dnsfilter.data.remote

import android.content.ContextWrapper
import com.deatrg.dnsfilter.data.local.BlocklistCacheManager
import com.deatrg.dnsfilter.domain.model.FilterList
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DomainFilterPipelineTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var cacheRoot: File
    private lateinit var httpServer: StubHttpServer

    @Before
    fun setUp() {
        cacheRoot = temporaryFolder.newFolder("cache")
        httpServer = StubHttpServer()
    }

    @After
    fun tearDown() {
        httpServer.close()
    }

    @Test
    fun freshButCorruptCacheFallsBackToDownload() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("old.example"))
        binaryFile(list).writeBytes(byteArrayOf(1, 2, 3))
        httpServer.handler = { exchange, _ -> exchange.respondText("new.example\n") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists()

        assertTrue(result.hasUsableData)
        assertTrue(result.allListsRefreshed)
        assertEquals(1, httpServer.requests.size)
        assertTrue(filter.isDomainBlocked("new.example"))
        assertFalse(filter.isDomainBlocked("old.example"))
    }

    @Test
    fun notModifiedWithCorruptCacheRetriesExactlyOneUnconditionalGet() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("old.example"), etag = "\"v1\"")
        binaryFile(list).writeText("corrupt")
        httpServer.handler = { exchange, _ ->
            if (exchange.requestHeaders.getFirst("If-None-Match") == "\"v1\"") {
                exchange.respondNotModified()
            } else {
                exchange.respondText("fresh.example\n")
            }
        }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists()

        assertTrue(result.allListsRefreshed)
        assertEquals(2, httpServer.requests.size)
        assertEquals(1, httpServer.requests.count { it.etag == null })
        assertEquals("\"v1\"", httpServer.requests.single { it.etag != null }.etag)
        assertTrue(filter.isDomainBlocked("fresh.example"))
    }

    @Test
    fun oldCacheAfterDownloadFailureIsUsableButNotFullyRefreshed() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        httpServer.handler = { exchange, _ -> exchange.respondError(500) }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists(forceReload = true)

        assertTrue(result.hasUsableData)
        assertFalse(result.allListsRefreshed)
        assertEquals(setOf(list.id), result.failedListIds)
        assertTrue(filter.isDomainBlocked("cached.example"))
    }

    @Test
    fun mergedCapExcludesWholeSourceInsteadOfPublishingEmpty() = runBlocking {
        val first = filterList("/first").copy(id = "list-a")
        val second = filterList("/second").copy(id = "list-b")
        seedCache(first, (0 until 100).map { "a$it.example.com" }.toSet())
        seedCache(second, (0 until 100).map { "b$it.example.com" }.toSet())
        val filter = newFilter(maxMergedDomains = 150)
        filter.updateFilterListsToLoad(listOf(first, second))

        val result = filter.loadFilterLists()

        // 总量超限时整表排除一个源并记失败，其余源正常发布，而不是发布空集。
        assertTrue(result.hasUsableData)
        assertFalse(result.allListsRefreshed)
        assertEquals(1, result.failedListIds.size)
        assertEquals(100, filter.filterListCount.value)
        assertTrue(filter.isLoaded.value)
        assertTrue(
            filter.isDomainBlocked("a0.example.com") xor filter.isDomainBlocked("b0.example.com")
        )
    }

    @Test
    fun htmlResponseIsRejectedAndOldCacheRetained() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        httpServer.handler = { exchange, _ ->
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.respondText("<html><body>portal.example.com</body></html>")
        }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists(forceReload = true)

        assertTrue(result.hasUsableData)
        assertFalse(result.allListsRefreshed)
        assertEquals(setOf(list.id), result.failedListIds)
        assertTrue(filter.isDomainBlocked("cached.example"))
    }

    @Test
    fun emptyResponseIsRejectedAndOldCacheRetained() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        httpServer.handler = { exchange, _ -> exchange.respondText("") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists(forceReload = true)

        assertTrue(result.hasUsableData)
        assertFalse(result.allListsRefreshed)
        assertTrue(filter.isDomainBlocked("cached.example"))
    }

    @Test
    fun overlongLinesAreSkippedWithoutRejectingList() = runBlocking {
        val list = filterList("/hosts")
        val longLine = "a".repeat(17_000) + ".example.com"
        val longDomainLine = "0.0.0.0 " + "b".repeat(300) + ".example.com"
        httpServer.handler = { exchange, _ ->
            exchange.respondText("$longLine\n$longDomainLine\nvalid.example\n")
        }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists()

        assertTrue(result.allListsRefreshed)
        assertTrue(filter.isDomainBlocked("valid.example"))
        assertEquals(1, filter.filterListCount.value)
    }

    @Test
    fun rulesSnapshotMatchesPublishedVersionAndSet() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("old.example"))
        val filter = newFilter()
        filter.setFilterLists(listOf(list))

        val snapshot = filter.rulesSnapshot()

        assertEquals(filter.rulesVersion.value, snapshot.version)
        assertTrue(snapshot.blockedDomains.contains("old.example"))
    }

    @Test
    fun republishingSameRulesKeepsRuleVersionAndSnapshotConsistent() = runBlocking {
        val list = filterList("/same")
        seedCache(list, setOf("same.example"))
        val filter = newFilter()
        filter.setFilterLists(listOf(list))
        val versionBefore = filter.rulesVersion.value
        val snapshotBefore = filter.rulesSnapshot()

        filter.setFilterLists(listOf(list))

        val snapshotAfter = filter.rulesSnapshot()
        assertEquals(versionBefore, filter.rulesVersion.value)
        assertEquals(snapshotBefore.version, snapshotAfter.version)
        assertTrue(snapshotAfter.blockedDomains.contains("same.example"))
    }

    @Test
    fun publishCachedRulesIfUnpublishedRestoresDiskRulesWithoutNetwork() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        val filter = newFilter()

        assertTrue(filter.publishCachedRulesIfUnpublished(listOf(list)))

        assertTrue(filter.isLoaded.value)
        assertTrue(filter.isDomainBlocked("cached.example"))
        assertTrue(httpServer.requests.isEmpty())
    }

    @Test
    fun publishCachedRulesReportsCorruptFreshCacheAsNotReady() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        binaryFile(list).writeBytes(byteArrayOf(1, 2, 3))
        val filter = newFilter()

        val ready = filter.publishCachedRulesIfUnpublished(listOf(list))

        assertFalse(ready)
        assertFalse(filter.isLoaded.value)
        assertFalse(filter.isDomainBlocked("cached.example"))
        // Metadata is still fresh, so hasStaleLists() alone cannot signal this case;
        // the return value is what tells the VPN bootstrap to run loadFilterLists().
        assertFalse(filter.hasStaleLists())
    }

    @Test
    fun publishCachedRulesIgnoresCacheFromPreviousUrl() = runBlocking {
        val original = filterList("/old")
        val changed = original.copy(url = httpServer.url("/new"))
        seedCache(original, setOf("old.example"))
        val filter = newFilter()

        val ready = filter.publishCachedRulesIfUnpublished(listOf(changed))

        assertFalse(ready)
        assertFalse(filter.isLoaded.value)
        assertFalse(filter.isDomainBlocked("old.example"))
    }

    @Test
    fun publishCachedRulesIfUnpublishedDoesNotOverwritePublishedRules() = runBlocking {
        val list = filterList("/hosts")
        httpServer.handler = { exchange, _ -> exchange.respondText("new.example\n") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))
        assertTrue(filter.loadFilterLists().allListsRefreshed)
        assertTrue(filter.isDomainBlocked("new.example"))

        // Even if the on-disk cache is replaced by an older/stale snapshot, the
        // cache-only bootstrap must not overwrite rules already published for
        // this configuration generation.
        seedCache(list, setOf("stale.example"))
        assertTrue(filter.publishCachedRulesIfUnpublished(listOf(list)))

        assertTrue(filter.isDomainBlocked("new.example"))
        assertFalse(filter.isDomainBlocked("stale.example"))
    }

    @Test
    fun concurrentLoadsShareOneInFlightResult() = runBlocking {
        val list = filterList("/slow")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        httpServer.handler = { exchange, _ ->
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            exchange.respondText("shared.example\n")
        }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val first = async(Dispatchers.IO) { filter.loadFilterLists(forceReload = true) }
        val second = async(Dispatchers.IO) { filter.loadFilterLists(forceReload = true) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(filter.isLoading.value)
        assertEquals(1, httpServer.requests.size)
        release.countDown()

        val firstResult = first.await()
        val secondResult = second.await()
        assertEquals(firstResult, secondResult)
        assertTrue(firstResult.allListsRefreshed)
        assertEquals(1, httpServer.requests.size)
        assertFalse(filter.isLoading.value)
        assertNull(filter.downloadProgress.value)
    }

    @Test
    fun forceCallerRunsAnotherRefreshAfterJoiningOrdinaryLoad() = runBlocking {
        val list = filterList("/upgrade")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        httpServer.handler = { exchange, count ->
            if (count == 1) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                exchange.respondText("first.example\n", etag = "\"v1\"")
            } else {
                exchange.respondNotModified()
            }
        }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val ordinary = async(Dispatchers.IO) { filter.loadFilterLists(forceReload = false) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val forced = async(Dispatchers.IO) { filter.loadFilterLists(forceReload = true) }
        release.countDown()

        assertTrue(ordinary.await().allListsRefreshed)
        assertTrue(forced.await().allListsRefreshed)
        assertEquals(2, httpServer.requests.size)
        assertEquals("\"v1\"", httpServer.requests[1].etag)
    }

    @Test
    fun configurationGenerationPreventsOldRefreshPublishingDeletedRules() = runBlocking {
        val list = filterList("/slow")
        seedCache(list, setOf("cached.example"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        httpServer.handler = { exchange, _ ->
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            exchange.respondText("deleted.example\n")
        }
        val filter = newFilter()
        filter.setFilterLists(listOf(list))
        val initialRulesVersion = filter.rulesVersion.value

        val refresh = async(Dispatchers.IO) { filter.loadFilterLists(forceReload = true) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        filter.updateFilterListsToLoad(emptyList())
        release.countDown()
        refresh.await()

        assertFalse(filter.isDomainBlocked("cached.example"))
        assertFalse(filter.isDomainBlocked("deleted.example"))
        assertEquals(0, filter.filterListCount.value)
        assertTrue(filter.rulesVersion.value > initialRulesVersion)
    }

    @Test
    fun reenabledListWithoutCacheDownloadsEvenWhenFilterWasAlreadyLoaded() = runBlocking {
        val disabled = filterList("/reenabled").copy(isEnabled = false)
        httpServer.handler = { exchange, _ -> exchange.respondText("reenabled.example\n") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(disabled))
        filter.loadFilterLists()
        assertTrue(filter.isLoaded.value) // 合法空配置已加载，不代表新列表有缓存。

        filter.updateFilterListsToLoad(listOf(disabled.copy(isEnabled = true)))
        val result = filter.loadFilterLists()

        assertTrue(result.allListsRefreshed)
        assertEquals(1, httpServer.requests.size)
        assertTrue(filter.isDomainBlocked("reenabled.example"))
    }

    @Test
    fun changedUrlDoesNotReuseOldUrlValidator() = runBlocking {
        val original = filterList("/old")
        seedCache(original, setOf("old.example"), etag = "\"old-url\"")
        httpServer.handler = { exchange, _ -> exchange.respondText("new-url.example\n") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(original))

        filter.updateFilterListsToLoad(listOf(original.copy(url = httpServer.url("/new"))))
        val result = filter.loadFilterLists()

        assertTrue(result.allListsRefreshed)
        val request = httpServer.requests.single()
        assertEquals("/new", request.path)
        assertNull(request.etag)
        assertNull(request.lastModified)
    }

    @Test
    fun metadataSaveFailureMakesRefreshPartialInsteadOfReportingSuccess() = runBlocking {
        val list = filterList("/hosts")
        seedCache(list, setOf("cached.example"))
        File(cacheRoot, "blocklist_cache/cache_meta.json.tmp").mkdirs()
        httpServer.handler = { exchange, _ -> exchange.respondText("downloaded.example\n") }
        val filter = newFilter()
        filter.updateFilterListsToLoad(listOf(list))

        val result = filter.loadFilterLists(forceReload = true)

        assertFalse(result.allListsRefreshed)
        assertEquals(setOf(list.id), result.failedListIds)
        assertTrue(result.hasUsableData) // 原子替换后的有效二进制仍可作为回退数据。
        assertTrue(filter.isDomainBlocked("downloaded.example"))
    }

    private fun newFilter(
        maxDownloadDomains: Int = 500_000,
        maxMergedDomains: Int = 500_000
    ): DomainFilter {
        return DomainFilter(
            context = TestContext(cacheRoot),
            okHttpClient = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
            ioDispatcher = Dispatchers.IO,
            refreshTimeoutMillis = 5_000L,
            maxDownloadDomains = maxDownloadDomains,
            maxMergedDomains = maxMergedDomains
        ).also { filter ->
            // 各测试随后可按需覆盖配置；默认配置不主动发请求。
            filter.updateFilterListsToLoad(emptyList())
        }
    }

    private suspend fun seedCache(list: FilterList, domains: Set<String>, etag: String? = null) {
        BlocklistCacheManager(TestContext(cacheRoot)).saveBlocklist(list, domains, etag = etag)
    }

    private fun filterList(path: String): FilterList {
        return FilterList(
            id = "list-1",
            name = "Test",
            url = httpServer.url(path),
            isEnabled = true
        )
    }

    private fun binaryFile(list: FilterList): File {
        return File(cacheRoot, "blocklist_cache/${BlocklistCacheManager.cacheBinFileName(list.id)}")
    }

    private class TestContext(private val root: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = root
    }

    private data class RecordedRequest(
        val path: String,
        val etag: String?,
        val lastModified: String?
    )

    private class StubHttpServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val requestCounter = AtomicInteger(0)
        val requests = CopyOnWriteArrayList<RecordedRequest>()

        var handler: (HttpExchange, Int) -> Unit = { exchange, _ -> exchange.respondError(500) }

        init {
            server.createContext("/") { exchange ->
                requests += RecordedRequest(
                    path = exchange.requestURI.path,
                    etag = exchange.requestHeaders.getFirst("If-None-Match"),
                    lastModified = exchange.requestHeaders.getFirst("If-Modified-Since")
                )
                handler(exchange, requestCounter.incrementAndGet())
            }
            server.start()
        }

        fun url(path: String): String = "http://127.0.0.1:${server.address.port}$path"

        override fun close() {
            server.stop(0)
        }
    }

    private companion object {
        fun HttpExchange.respondText(body: String, etag: String? = null) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            etag?.let { responseHeaders.add("ETag", it) }
            sendResponseHeaders(200, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
            close()
        }

        fun HttpExchange.respondNotModified() {
            sendResponseHeaders(304, -1)
            close()
        }

        fun HttpExchange.respondError(code: Int) {
            sendResponseHeaders(code, -1)
            close()
        }
    }
}
