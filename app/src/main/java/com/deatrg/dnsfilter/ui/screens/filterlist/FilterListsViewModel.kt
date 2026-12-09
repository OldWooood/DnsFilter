package com.deatrg.dnsfilter.ui.screens.filterlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class FilterListUiModel(
    val filterList: FilterList,
    val lastUpdated: Long?
)

class FilterListsViewModel(
    private val repository: FilterListRepository
) : ViewModel() {

    val filterLists: StateFlow<List<FilterList>> = repository.filterLists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // getFilterLastUpdated 会同步读元数据文件（首次访问时），必须放在 IO 上执行，
    // 否则 viewModelScope(Main) 上的 combine 会阻塞主线程。用 flowOn 把上游切到 IO。
    val filterListsUi: StateFlow<List<FilterListUiModel>> = combine(
        repository.filterLists,
        repository.cacheVersion
    ) { lists, _ ->
        lists.map { FilterListUiModel(it, repository.getFilterLastUpdated(it)) }
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filterCount: StateFlow<Int> = repository.filterListCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val isLoaded: StateFlow<Boolean> = repository.isLoaded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isLoading: StateFlow<Boolean> = repository.isLoading
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // 操作失败事件（缓冲 Channel：无收集者时不丢，界面恢复后仍能消费并提示）。
    private val _errors = Channel<String>(Channel.BUFFERED)
    val errors: Flow<String> = _errors.receiveAsFlow()

    fun addFilterList(name: String, url: String) {
        launchOperation {
            val filterList = FilterList(
                id = UUID.randomUUID().toString(),
                name = name,
                url = url,
                isEnabled = true,
                isBuiltIn = false
            )
            repository.addFilterList(filterList)
        }
    }

    fun toggleFilterList(filterList: FilterList) {
        launchOperation {
            repository.updateFilterList(filterList.copy(isEnabled = !filterList.isEnabled))
        }
    }

    fun deleteFilterList(listId: String) {
        launchOperation {
            repository.deleteFilterList(listId)
        }
    }

    fun refreshLists() {
        launchOperation {
            repository.refreshLists()
        }
    }

    private fun launchOperation(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Filter list operation failed" }
                _errors.trySend(e.message ?: "Operation failed")
            }
        }
    }

    companion object {
        private const val TAG = "FilterListsViewModel"

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                FilterListsViewModel(ServiceLocator.provideFilterListRepository())
            }
        }
    }
}
