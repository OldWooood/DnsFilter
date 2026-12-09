package com.deatrg.dnsfilter.data.repository

import com.deatrg.dnsfilter.data.local.PreferencesManager
import com.deatrg.dnsfilter.data.remote.DomainFilter
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

class FilterListRepositoryImpl(
    private val preferencesManager: PreferencesManager,
    private val domainFilter: DomainFilter
) : FilterListRepository {

    override val filterLists: Flow<List<FilterList>> = preferencesManager.filterLists
    override val filterListCount: Flow<Int> = domainFilter.filterListCount
    override val isLoaded: Flow<Boolean> = domainFilter.isLoaded
    override val isLoading: Flow<Boolean> = domainFilter.isLoading
    override val downloadProgress: Flow<Pair<Int, Int>?> = domainFilter.downloadProgress
    override val cacheVersion: Flow<Long> = domainFilter.cacheVersion

    /**
     * 添加过滤列表 - 立即下载并加载到内存
     */
    override suspend fun addFilterList(list: FilterList) {
        // URL 去重（scheme/host 大小写与首尾空白不敏感；路径大小写敏感）。
        var added = false
        val key = FilterList.normalizedUrlKey(list.url)
        preferencesManager.editFilterLists { current ->
            if (current.any { FilterList.normalizedUrlKey(it.url) == key }) {
                current
            } else {
                added = true
                current + list
            }
        }

        // 立即下载（重复 URL 已被去重拦截时不再重复下载）
        if (added && list.isEnabled) {
            domainFilter.downloadFilterList(list)
            // 更新 filterListsToLoad 并加载所有列表到内存（仅一次：
            // setFilterLists 内部已从缓存发布，此前还叠加 reloadAllFromCache 重复解析）
            syncEnabledLists()
        }
    }

    /**
     * 更新过滤列表 - 如果 URL 变化则重新下载
     */
    override suspend fun updateFilterList(list: FilterList) {
        var urlChanged = false
        preferencesManager.editFilterLists { current ->
            current.map { existing ->
                if (existing.id == list.id) {
                    urlChanged = existing.url != list.url
                    list
                } else {
                    existing
                }
            }
        }

        // 如果启用状态或 URL 变化，重新下载
        if (list.isEnabled && (urlChanged || !domainFilter.isLoaded.value)) {
            domainFilter.downloadFilterList(list)
        }
        // 更新 filterListsToLoad 并从磁盘缓存重新加载到内存
        syncEnabledLists()
    }

    /**
     * 删除过滤列表 - 清除缓存
     */
    override suspend fun deleteFilterList(listId: String) {
        val listToRemove = preferencesManager.filterLists.first().find { it.id == listId }
        preferencesManager.editFilterLists { current -> current.filterNot { it.id == listId } }

        // 清除缓存
        listToRemove?.let { domainFilter.removeFilterList(it) }

        syncEnabledLists()
    }

    /**
     * 初始化时从本地缓存加载（不下载）
     */
    override suspend fun loadFilterLists(): Boolean {
        // 只更新待加载列表，随后由 loadFilterLists 单次加载/下载并发布，
        // 避免 syncEnabledLists 预加载一遍缓存再重复加载。
        domainFilter.updateFilterListsToLoad(preferencesManager.filterLists.first())
        return domainFilter.loadFilterLists()
    }

    /**
     * 刷新过滤列表（强制重新下载所有列表）
     */
    override suspend fun refreshLists(): Boolean {
        domainFilter.updateFilterListsToLoad(preferencesManager.filterLists.first())
        return domainFilter.loadFilterLists(forceReload = true)
    }

    override fun getFilterLastUpdated(filterList: FilterList): Long? {
        return domainFilter.getFilterLastUpdated(filterList)
    }

    private suspend fun syncEnabledLists() {
        domainFilter.setFilterLists(preferencesManager.filterLists.first().filter { it.isEnabled })
    }
}
