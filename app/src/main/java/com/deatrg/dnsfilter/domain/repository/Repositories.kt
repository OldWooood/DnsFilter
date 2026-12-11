package com.deatrg.dnsfilter.domain.repository

import com.deatrg.dnsfilter.domain.model.DnsServer
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterListOperationResult
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import kotlinx.coroutines.flow.Flow

interface DnsServerRepository {
    val dnsServers: Flow<List<DnsServer>>
    suspend fun addDnsServer(server: DnsServer)
    suspend fun updateDnsServer(server: DnsServer)
    suspend fun deleteDnsServer(serverId: String)
    suspend fun resetToDefaults()
}

interface FilterListRepository {
    val filterLists: Flow<List<FilterList>>
    val filterListCount: Flow<Int>
    val isLoaded: Flow<Boolean>
    val isLoading: Flow<Boolean>
    /** 下载进度：已完成 / 总数；空闲时为 null。 */
    val downloadProgress: Flow<Pair<Int, Int>?>
    val cacheVersion: Flow<Long>

    /** 添加配置并尝试取得规则；下载失败时配置仍会保留并明确返回部分失败。 */
    suspend fun addFilterList(list: FilterList): FilterListOperationResult
    suspend fun updateFilterList(list: FilterList): FilterListOperationResult
    suspend fun deleteFilterList(listId: String)

    /** 从缓存加载启用的列表，缺失、损坏或过期时下载。 */
    suspend fun loadFilterLists(): FilterRefreshResult

    /** 强制重新下载所有启用列表；旧缓存可用不等于本次刷新全部成功。 */
    suspend fun refreshLists(): FilterRefreshResult
    fun getFilterLastUpdated(filterList: FilterList): Long?
}
