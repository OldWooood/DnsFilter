package com.deatrg.dnsfilter.data.local

import android.content.Context
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.domain.model.FilterList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Blocklist 本地缓存管理器。
 *
 * 二进制文件与元数据的每次变更都在同一互斥锁内完成，并先写同目录临时文件，
 * 再以 REPLACE_EXISTING 原子替换。任何持久化失败都会抛给调用方，绝不把仅下载成功
 * 误报为完整刷新成功。
 */
class BlocklistCacheManager(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis
) {

    companion object {
        private const val TAG = "BlocklistCache"
        private const val CACHE_DIR = "blocklist_cache"
        private const val META_FILE = "cache_meta.json"
        private const val CACHE_BIN_SUFFIX = ".bin"
        private const val TMP_SUFFIX = ".tmp"
        private const val UPDATE_INTERVAL_HOURS = 24L

        internal const val BIN_MAGIC = 0x444E5342 // "DNSB"
        internal const val BIN_VERSION = 1
        internal const val BIN_MAX_DOMAINS = 2_000_000
        internal const val BIN_MAX_DOMAIN_BYTES = 256

        internal fun cacheBinFileName(filterListId: String): String = "$filterListId$CACHE_BIN_SUFFIX"
        internal fun cacheBinTmpFileName(filterListId: String): String =
            "$filterListId$CACHE_BIN_SUFFIX$TMP_SUFFIX"

        /** MAGIC u32 | VERSION u32 | COUNT u32 | (LEN u32 + UTF-8 bytes)…。 */
        internal fun encodeBlocklistBinary(domains: Set<String>): ByteArray {
            val out = java.io.ByteArrayOutputStream(domains.size.coerceAtMost(1 shl 20) * 24 + 12)
            writeBlocklistBinary(out, domains)
            return out.toByteArray()
        }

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

        private fun validateDomainsForSave(domains: Set<String>) {
            if (domains.size > BIN_MAX_DOMAINS) throw IOException("Too many blocklist domains")
            domains.forEach { domain ->
                val bytes = domain.toByteArray(Charsets.UTF_8)
                if (bytes.isEmpty() || bytes.size > BIN_MAX_DOMAIN_BYTES) {
                    throw IOException("Invalid blocklist domain length")
                }
            }
        }

        internal fun decodeBlocklistBinary(bytes: ByteArray): Set<String>? =
            decodeBlocklistBinary(java.io.ByteArrayInputStream(bytes))

        internal fun decodeBlocklistBinary(input: java.io.InputStream): Set<String>? {
            return try {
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
                if (data.read() != -1) return null
                domains
            } catch (_: Exception) {
                null
            }
        }

        private data class CacheMeta(
            val id: String,
            val url: String,
            val lastUpdated: Long,
            val domainCount: Int,
            val etag: String? = null,
            val lastModified: String? = null
        )

        /** 同目录替换，不采用 delete-first，避免失败时丢掉最后一份有效缓存。 */
        private fun replaceFile(tmp: File, target: File) {
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private val cacheDir: File by lazy {
        File(context.cacheDir, CACHE_DIR).apply {
            if (!exists() && !mkdirs() && !exists()) {
                throw IOException("Unable to create blocklist cache directory")
            }
        }
    }
    private val metaLock = Any()
    private val cacheMutationMutex = Mutex()

    @Volatile
    private var metaCache: MutableMap<String, CacheMeta>? = null

    private fun getCacheBinFile(filterListId: String): File = File(cacheDir, cacheBinFileName(filterListId))

    suspend fun saveBlocklist(
        filterList: FilterList,
        domains: Set<String>,
        etag: String? = null,
        lastModified: String? = null,
        saveGuard: (() -> Boolean)? = null
    ) = withContext(ioDispatcher) {
        cacheMutationMutex.withLock {
            // 配置代次可能在下载期间变化（删除/停用）：守卫在互斥内求值，
            // 与 clearCache 原子竞争，已删除列表的迟到保存不会复活缓存文件。
            if (saveGuard != null && !saveGuard()) {
                throw IOException("Configuration changed while downloading ${filterList.name}")
            }
            val target = getCacheBinFile(filterList.id)
            val tmp = File(cacheDir, cacheBinTmpFileName(filterList.id))
            try {
                validateDomainsForSave(domains)
                FileOutputStream(tmp).use { out ->
                    writeBlocklistBinary(out, domains)
                    out.fd.sync()
                }
                replaceFile(tmp, target)
                updateMetaLocked(filterList, domains.size, etag, lastModified)
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Failed to save blocklist cache for ${filterList.name}" }
                throw e
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    /** 只有 URL 仍与元数据一致时才复用该 URL 的 HTTP 验证器。 */
    fun getConditionalHeaders(filterList: FilterList): Map<String, String>? {
        val meta = getMetaCompat(filterList) ?: return null
        meta.etag?.takeIf { it.isNotEmpty() }?.let { return mapOf("If-None-Match" to it) }
        meta.lastModified?.takeIf { it.isNotEmpty() }?.let {
            return mapOf("If-Modified-Since" to it)
        }
        return null
    }

    /** 磁盘上的二进制缓存是否确属于当前 URL（元数据 URL 匹配）；无元数据或 URL 已变更时为 false。 */
    fun isCacheForCurrentUrl(filterList: FilterList): Boolean = getMetaCompat(filterList) != null

    suspend fun markCacheFresh(
        filterList: FilterList,
        domainCount: Int,
        etag: String? = null,
        lastModified: String? = null,
        saveGuard: (() -> Boolean)? = null
    ) = withContext(ioDispatcher) {
        cacheMutationMutex.withLock {
            if (saveGuard != null && !saveGuard()) {
                throw IOException("Configuration changed while refreshing ${filterList.name}")
            }
            val existing = getMetaCompat(filterList)
            updateMetaLocked(
                filterList,
                domainCount = existing?.domainCount ?: domainCount,
                etag = etag?.takeIf { it.isNotEmpty() } ?: existing?.etag,
                lastModified = lastModified?.takeIf { it.isNotEmpty() } ?: existing?.lastModified
            )
        }
    }

    suspend fun loadBlocklist(filterList: FilterList): Set<String>? = withContext(ioDispatcher) {
        loadBlocklistBinary(filterList)
    }

    private fun loadBlocklistBinary(filterList: FilterList): Set<String>? {
        val binFile = getCacheBinFile(filterList.id)
        if (!binFile.isFile) return null
        return try {
            FileInputStream(binFile).buffered().use { input -> decodeBlocklistBinary(input) }
        } catch (e: Exception) {
            AppLog.w(TAG) { "Binary cache unreadable for ${filterList.name}" }
            null
        }
    }

    fun hasCache(filterList: FilterList): Boolean = getCacheBinFile(filterList.id).isFile

    /** 未来时间戳说明时钟或元数据异常，必须重新验证而不是长期信任缓存。 */
    fun needsUpdate(filterList: FilterList): Boolean {
        val meta = getMetaCompat(filterList) ?: return true
        val now = clock()
        if (meta.lastUpdated > now) return true
        return now - meta.lastUpdated >= TimeUnit.HOURS.toMillis(UPDATE_INTERVAL_HOURS)
    }

    fun getLastUpdated(filterList: FilterList): Long? = getMetaCompat(filterList)?.lastUpdated

    suspend fun clearCache(filterList: FilterList) = withContext(ioDispatcher) {
        cacheMutationMutex.withLock {
            // 先可靠提交元数据删除，再删数据；元数据失败时保留最后可用缓存。
            removeMetaLocked(filterList)
            val binary = getCacheBinFile(filterList.id)
            if (binary.exists() && !binary.delete()) {
                throw IOException("Failed to delete binary cache ${binary.name}")
            }
        }
    }

    /** 调用方必须持有 cacheMutationMutex。磁盘提交成功后才更新内存快照。 */
    private fun updateMetaLocked(
        filterList: FilterList,
        domainCount: Int,
        etag: String? = null,
        lastModified: String? = null
    ) {
        val updated = synchronized(metaLock) {
            val current = getOrLoadMetaCache().toMap()
            current + (filterList.id to CacheMeta(
                id = filterList.id,
                url = filterList.url,
                lastUpdated = clock(),
                domainCount = domainCount,
                etag = etag,
                lastModified = lastModified
            ))
        }.filterKeys { it != filterList.url || it == filterList.id }

        saveAllMeta(updated)
        synchronized(metaLock) { metaCache = updated.toMutableMap() }
    }

    private fun getMeta(id: String): CacheMeta? = synchronized(metaLock) { getOrLoadMetaCache()[id] }

    /**
     * id 与旧版 URL-key 条目都必须校验 meta.url。编辑 URL 后，旧 ETag/Last-Modified
     * 和旧 fresh 时间均不再适用于新地址。
     */
    private fun getMetaCompat(filterList: FilterList): CacheMeta? {
        val byId = getMeta(filterList.id)?.takeIf { it.url == filterList.url }
        if (byId != null) return byId
        return getMeta(filterList.url)?.takeIf { it.url == filterList.url }
    }

    /** 调用方必须持有 cacheMutationMutex。 */
    private fun removeMetaLocked(filterList: FilterList) {
        val updated = synchronized(metaLock) {
            getOrLoadMetaCache().toMutableMap().apply {
                remove(filterList.id)
                remove(filterList.url)
            }.toMap()
        }
        saveAllMeta(updated)
        synchronized(metaLock) { metaCache = updated.toMutableMap() }
    }

    private fun loadAllMetaFromDisk(): Map<String, CacheMeta> {
        val metaFile = File(cacheDir, META_FILE)
        if (!metaFile.exists()) return emptyMap()
        return try {
            BufferedReader(InputStreamReader(FileInputStream(metaFile), Charsets.UTF_8)).use { reader ->
                parseMetaJson(reader.readText())
            }
        } catch (e: Exception) {
            AppLog.w(TAG) { "Failed to load cache meta: ${e.message}" }
            emptyMap()
        }
    }

    private fun getOrLoadMetaCache(): MutableMap<String, CacheMeta> {
        metaCache?.let { return it }
        val loaded = loadAllMetaFromDisk().toMutableMap()
        metaCache = loaded
        return loaded
    }

    /** 失败直接向上传播；调用方据此将对应列表标记为本次刷新失败。 */
    private fun saveAllMeta(metaMap: Map<String, CacheMeta>) {
        val tmp = File(cacheDir, "$META_FILE$TMP_SUFFIX")
        try {
            FileOutputStream(tmp).use { out ->
                OutputStreamWriter(out, Charsets.UTF_8).buffered().use { writer ->
                    writer.write(metaMapToJson(metaMap))
                    writer.flush()
                    out.fd.sync()
                }
            }
            replaceFile(tmp, File(cacheDir, META_FILE))
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save cache meta" }
            throw e
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun parseMetaJson(json: String): Map<String, CacheMeta> {
        val map = mutableMapOf<String, CacheMeta>()
        try {
            val obj = JSONObject(json)
            obj.keys().forEach { id ->
                try {
                    val metaObj = obj.getJSONObject(id)
                    map[id] = CacheMeta(
                        id = id,
                        url = metaObj.optString("url"),
                        lastUpdated = metaObj.getLong("lastUpdated"),
                        domainCount = metaObj.optInt("domainCount"),
                        etag = metaObj.optString("etag").ifEmpty { null },
                        lastModified = metaObj.optString("lastModified").ifEmpty { null }
                    )
                } catch (e: Exception) {
                    AppLog.w(TAG) { "Ignoring malformed cache metadata for $id: ${e.message}" }
                }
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
