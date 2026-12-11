package com.deatrg.dnsfilter.data.repository

import com.deatrg.dnsfilter.data.local.PreferencesManager
import com.deatrg.dnsfilter.data.remote.DomainFilter
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterListOperationResult
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import com.deatrg.dnsfilter.domain.model.isValidFilterListHttpUrl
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

    override suspend fun addFilterList(list: FilterList): FilterListOperationResult {
        if (!isValidFilterListHttpUrl(list.url)) return FilterListOperationResult.InvalidUrl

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
        if (!added) return FilterListOperationResult.DuplicateUrl

        // 新启用列表缺缓存时由统一加载管线下载，不依赖全局 isLoaded。
        return loadFilterLists().toMutationResult(list.id)
    }

    override suspend fun updateFilterList(list: FilterList): FilterListOperationResult {
        if (!isValidFilterListHttpUrl(list.url)) return FilterListOperationResult.InvalidUrl

        var found = false
        var duplicate = false
        val key = FilterList.normalizedUrlKey(list.url)
        preferencesManager.editFilterLists { current ->
            if (current.any { it.id != list.id && FilterList.normalizedUrlKey(it.url) == key }) {
                duplicate = true
                current
            } else {
                current.map { existing ->
                    if (existing.id == list.id) {
                        found = true
                        list
                    } else {
                        existing
                    }
                }
            }
        }
        if (duplicate) return FilterListOperationResult.DuplicateUrl
        if (!found) return FilterListOperationResult.NotFound

        // 每次按最新配置走加载：禁用会移除规则；重新启用且缺缓存会下载；URL 变化
        // 会因 meta.url 不匹配而重新下载且绝不复用旧 URL 的条件请求头。
        return loadFilterLists().toMutationResult(list.id)
    }

    override suspend fun deleteFilterList(listId: String) {
        val listToRemove = preferencesManager.filterLists.first().find { it.id == listId }
        var remaining = preferencesManager.filterLists.first()
        preferencesManager.editFilterLists { current ->
            current.filterNot { it.id == listId }.also { remaining = it }
        }

        // 先推进 generation，再进行可能较慢/失败的磁盘删除，旧刷新不能复活规则。
        domainFilter.updateFilterListsToLoad(remaining)
        try {
            listToRemove?.let { domainFilter.removeFilterList(it) }
        } finally {
            domainFilter.setFilterLists(remaining)
        }
    }

    override suspend fun loadFilterLists(): FilterRefreshResult {
        domainFilter.updateFilterListsToLoad(preferencesManager.filterLists.first())
        return domainFilter.loadFilterLists()
    }

    override suspend fun refreshLists(): FilterRefreshResult {
        domainFilter.updateFilterListsToLoad(preferencesManager.filterLists.first())
        return domainFilter.loadFilterLists(forceReload = true)
    }

    override fun getFilterLastUpdated(filterList: FilterList): Long? =
        domainFilter.getFilterLastUpdated(filterList)

    /**
     * 只把“被改动列表本身”的失败算到本次变更头上：另一张既存表刷新失败、
     * 或被改动列表被禁用而不在加载集合内时，本次变更本身已成功，不误报。
     */
    private fun FilterRefreshResult.toMutationResult(mutatedListId: String): FilterListOperationResult {
        return if (allListsRefreshed || mutatedListId !in failedListIds) {
            FilterListOperationResult.Success
        } else {
            FilterListOperationResult.SavedWithErrors(this)
        }
    }
}
