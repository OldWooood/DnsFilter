package com.deatrg.dnsfilter.data.local

import android.content.Context
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.domain.model.FilterList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Blocklist 本地缓存管理器
 * 将下载的过滤规则持久化到磁盘，避免每次启动都重新下载
 *
 * 缓存文件与元数据均按 filterList.id 做 key，保证编辑 URL 后元数据一致。
 */
class BlocklistCacheManager(private val context: Context) {

    companion object {
        private const val TAG = "BlocklistCache"
        private const val CACHE_DIR = "blocklist_cache"
        private const val META_FILE = "cache_meta.json"
        private const val CACHE_BIN_SUFFIX = ".bin"
        private const val TMP_SUFFIX = ".tmp"
        private const val UPDATE_INTERVAL_HOURS = 24L // Cache freshness window; manual refresh bypasses this.

        internal const val BIN_MAGIC = 0x444E5342 // "DNSB"
        internal const val BIN_VERSION = 1
        internal const val BIN_MAX_DOMAINS = 2_000_000
        internal const val BIN_MAX_DOMAIN_BYTES = 256

        internal fun cacheBinFileName(filterListId: String): String {
            return "$filterListId$CACHE_BIN_SUFFIX"
        }

        internal fun cacheBinTmpFileName(filterListId: String): String {
            return "${filterListId}$CACHE_BIN_SUFFIX$TMP_SUFFIX"
        }

        /**
         * 紧凑二进制格式：MAGIC u32 | VERSION u32 | COUNT u32 | 条目…。
         * 每条目：LEN u32 + UTF-8 bytes。纯函数，便于单测与发版校验。
         */
        internal fun encodeBlocklistBinary(domains: Set<String>): ByteArray {
            val out = java.io.ByteArrayOutputStream(domains.size.coerceAtMost(1 shl 20) * 24 + 12)
            writeBlocklistBinary(out, domains)
            return out.toByteArray()
        }

        /** 流式写入：大列表直接落盘，不再先在内存拼出完整 ByteArray。 */
        internal fun writeBlocklistBinary(out: java.io.OutputStream, domains: Set<String>) {
            val data = java.io.DataOutputStream(out)
            data.writeInt(BIN_MAGIC)
            data.writeInt(BIN_VERSION)
            data.writeInt(domains.size)
            domains.forEach { domain ->
                val bytes = domain.toByteArray(Charsets.UTF_8)
                data.writeInt(bytes.size)
                data.write(bytes)
            }
            data.flush()
        }

        /**
         * 解析二进制缓存；MAGIC/VERSION/长度任一非法即返回 null，
         * 调用方回退到文本缓存。
         */
        internal fun decodeBlocklistBinary(bytes: ByteArray): Set<String>? =
            decodeBlocklistBinary(java.io.ByteArrayInputStream(bytes))

        /** 流式解析：不要求先把整个缓存文件读进内存。 */
        internal fun decodeBlocklistBinary(input: java.io.InputStream): Set<String>? {
            try {
                val data = java.io.DataInputStream(input)
                if (data.readInt() != BIN_MAGIC) return null
                if (data.readInt() != BIN_VERSION) return null
                val count = data.readInt()
                if (count < 0 || count > BIN_MAX_DOMAINS) return null
                val domains = HashSet<String>((count * 4 / 3).coerceAtLeast(16))
                repeat(count) {
                    val len = data.readInt()
                    if (len <= 0 || len > BIN_MAX_DOMAIN_BYTES) return null
                    val buf = ByteArray(len)
                    data.readFully(buf)
                    val domain = String(buf, Charsets.UTF_8).trim()
                    if (domain.isEmpty()) return null
                    domains.add(domain)
                }
                // 尾部有多余字节视为损坏，避免半截写入被误用。
                // 用 read() 探测而非 available()，文件流下同样可靠。
                if (data.read() != -1) return null
                return domains
            } catch (_: Exception) {
                return null
            }
        }

        // 缓存元数据（etag/lastModified 为 HTTP 验证器，供条件请求使用）
        private data class CacheMeta(
            val id: String,
            val url: String,
            val lastUpdated: Long,
            val domainCount: Int,
            val etag: String? = null,
            val lastModified: String? = null
        )
    }

    private val cacheDir: File by lazy {
        File(context.cacheDir, CACHE_DIR).apply {
            if (!exists()) mkdirs()
        }
    }
    private val metaLock = Any()
    @Volatile
    private var metaCache: MutableMap<String, CacheMeta>? = null

    private fun getCacheBinFile(filterListId: String): File {
        return File(cacheDir, cacheBinFileName(filterListId))
    }

    /**
     * 保存 blocklist 到缓存：只写二进制格式。
     * 先写临时文件再原子 rename，避免写一半崩溃留下损坏的缓存。
     * [etag]/[lastModified] 来自下载响应的验证器头，供下次条件请求使用。
     */
    suspend fun saveBlocklist(
        filterList: FilterList,
        domains: Set<String>,
        etag: String? = null,
        lastModified: String? = null
    ) = withContext(Dispatchers.IO) {
        val target = getCacheBinFile(filterList.id)
        val tmp = File(cacheDir, cacheBinTmpFileName(filterList.id))
        try {
            tmp.outputStream().use { out -> writeBlocklistBinary(out, domains) }
            if (!tmp.renameTo(target)) {
                // 某些文件系统上 rename 不能覆盖已存在的文件
                if (target.exists() && !target.delete()) {
                    throw IOException("Failed to delete old binary cache ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    throw IOException("Failed to rename binary cache ${tmp.name}")
                }
            }

            // 更新元数据
            updateMeta(filterList, domains.size, etag, lastModified)
        } catch (e: Exception) {
            tmp.delete()
            AppLog.e(TAG, e) { "Failed to save blocklist cache for ${filterList.name}" }
        }
    }

    /**
     * 条件请求头：有 ETag 用 If-None-Match，否则有 Last-Modified 用 If-Modified-Since。
     * 两者皆无（或无元数据）返回 null，走无条件 GET。
     */
    fun getConditionalHeaders(filterList: FilterList): Map<String, String>? {
        val meta = getMetaCompat(filterList) ?: return null
        val etag = meta.etag
        if (!etag.isNullOrEmpty()) return mapOf("If-None-Match" to etag)
        val lastModified = meta.lastModified
        if (!lastModified.isNullOrEmpty()) return mapOf("If-Modified-Since" to lastModified)
        return null
    }

    /**
     * 服务器 304 确认内容未变：只刷新时间戳（保留验证器与 domainCount），
     * 不重新解析、不重写数据文件。
     */
    /** [etag]/[lastModified] 可传入 304 响应携带的新验证器，缺省保留既有值。 */
    fun markCacheFresh(filterList: FilterList, etag: String? = null, lastModified: String? = null) {
        val existing = getMetaCompat(filterList)
        updateMeta(
            filterList,
            domainCount = existing?.domainCount ?: 0,
            etag = etag?.takeIf { it.isNotEmpty() } ?: existing?.etag,
            lastModified = lastModified?.takeIf { it.isNotEmpty() } ?: existing?.lastModified
        )
    }

    /**
     * 从缓存加载 blocklist：只读二进制。缺失或损坏时返回 null，
     * 调用方按无缓存处理并重新下载。
     */
    suspend fun loadBlocklist(filterList: FilterList): Set<String>? = withContext(Dispatchers.IO) {
        loadBlocklistBinary(filterList)
    }

    private fun loadBlocklistBinary(filterList: FilterList): Set<String>? {
        val binFile = getCacheBinFile(filterList.id)
        if (!binFile.exists()) return null
        return try {
            binFile.inputStream().buffered().use { input ->
                decodeBlocklistBinary(input)
            }
        } catch (e: Exception) {
            AppLog.w(TAG) { "Binary cache unreadable for ${filterList.name}" }
            null
        }
    }

    /**
     * 检查是否有缓存
     */
    fun hasCache(filterList: FilterList): Boolean {
        return getCacheBinFile(filterList.id).exists()
    }

    /**
     * 检查缓存是否需要更新
     */
    fun needsUpdate(filterList: FilterList): Boolean {
        val meta = getMetaCompat(filterList)
        if (meta == null) return true

        val hoursSinceUpdate = (System.currentTimeMillis() - meta.lastUpdated) / TimeUnit.HOURS.toMillis(1)
        return hoursSinceUpdate >= UPDATE_INTERVAL_HOURS
    }

    /**
     * 获取指定列表的最后更新时间
     */
    fun getLastUpdated(filterList: FilterList): Long? {
        return getMetaCompat(filterList)?.lastUpdated
    }

    /**
     * 清除指定 blocklist 的缓存
     */
    suspend fun clearCache(filterList: FilterList) = withContext(Dispatchers.IO) {
        getCacheBinFile(filterList.id).delete()
        removeMeta(filterList)
    }

    private fun updateMeta(
        filterList: FilterList,
        domainCount: Int,
        etag: String? = null,
        lastModified: String? = null
    ) {
        val snapshot = synchronized(metaLock) {
            val metaMap = getOrLoadMetaCache()
            metaMap[filterList.id] = CacheMeta(
                id = filterList.id,
                url = filterList.url,
                lastUpdated = System.currentTimeMillis(),
                domainCount = domainCount,
                etag = etag,
                lastModified = lastModified
            )
            // 清理 3.0.2 之前按 URL 做 key 的遗留条目
            metaMap.remove(filterList.url)
            metaMap.toMap()
        }
        saveAllMeta(snapshot)
    }

    private fun getMeta(id: String): CacheMeta? {
        return synchronized(metaLock) {
            getOrLoadMetaCache()[id]
        }
    }

    /**
     * 兼容历史数据：3.0.2 之前元数据以 URL 为 key，之后改为 id。
     * 升级用户磁盘上的旧 meta 只有 URL 键，按 id 查不到时回退 URL。
     */
    private fun getMetaCompat(filterList: FilterList): CacheMeta? {
        return getMeta(filterList.id) ?: getMeta(filterList.url)
    }

    private fun removeMeta(filterList: FilterList) {
        val snapshot = synchronized(metaLock) {
            val metaMap = getOrLoadMetaCache()
            metaMap.remove(filterList.id)
            metaMap.remove(filterList.url)
            metaMap.toMap()
        }
        saveAllMeta(snapshot)
    }

    private fun loadAllMetaFromDisk(): Map<String, CacheMeta> {
        val metaFile = File(cacheDir, META_FILE)
        if (!metaFile.exists()) return emptyMap()

        return try {
            BufferedReader(FileReader(metaFile)).use { reader ->
                val json = reader.readText()
                parseMetaJson(json)
            }
        } catch (e: Exception) {
            AppLog.w(TAG) { "Failed to load cache meta: ${e.message}" }
            emptyMap()
        }
    }

    private fun getOrLoadMetaCache(): MutableMap<String, CacheMeta> {
        val cached = metaCache
        if (cached != null) {
            return cached
        }
        val loaded = loadAllMetaFromDisk().toMutableMap()
        metaCache = loaded
        return loaded
    }

    private fun saveAllMeta(metaMap: Map<String, CacheMeta>) {
        val tmp = File(cacheDir, "$META_FILE$TMP_SUFFIX")
        try {
            BufferedWriter(FileWriter(tmp)).use { writer ->
                writer.write(metaMapToJson(metaMap))
            }
            val target = File(cacheDir, META_FILE)
            if (!tmp.renameTo(target)) {
                if (target.exists() && !target.delete()) {
                    throw IOException("Failed to delete old meta file")
                }
                if (!tmp.renameTo(target)) {
                    throw IOException("Failed to rename meta file")
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            AppLog.e(TAG, e) { "Failed to save cache meta" }
        }
    }

    private fun parseMetaJson(json: String): Map<String, CacheMeta> {
        val map = mutableMapOf<String, CacheMeta>()
        try {
            val obj = JSONObject(json)
            obj.keys().forEach { id ->
                val metaObj = obj.getJSONObject(id)
                map[id] = CacheMeta(
                    id = id,
                    url = metaObj.optString("url"),
                    lastUpdated = metaObj.getLong("lastUpdated"),
                    domainCount = metaObj.optInt("domainCount"),
                    etag = metaObj.optString("etag").ifEmpty { null },
                    lastModified = metaObj.optString("lastModified").ifEmpty { null }
                )
            }
        } catch (e: Exception) {
            AppLog.w(TAG) { "Failed to parse cache meta: ${e.message}" }
        }
        return map
    }

    private fun metaMapToJson(metaMap: Map<String, CacheMeta>): String {
        val obj = JSONObject()
        metaMap.forEach { (id, meta) ->
            val metaObj = JSONObject()
            metaObj.put("url", meta.url)
            metaObj.put("lastUpdated", meta.lastUpdated)
            metaObj.put("domainCount", meta.domainCount)
            meta.etag?.let { metaObj.put("etag", it) }
            meta.lastModified?.let { metaObj.put("lastModified", it) }
            obj.put(id, metaObj)
        }
        return obj.toString()
    }
}
