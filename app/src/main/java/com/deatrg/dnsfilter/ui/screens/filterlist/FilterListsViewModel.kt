package com.deatrg.dnsfilter.ui.screens.filterlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterListOperationResult
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import com.deatrg.dnsfilter.domain.model.isValidFilterListHttpUrl
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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

/** UI 只接收可映射到本地资源的语义事件，绝不把异常 message 直接展示给用户。 */
sealed interface FilterListUiEvent {
    data object InvalidUrl : FilterListUiEvent
    data object DuplicateUrl : FilterListUiEvent
    data object AddSavedWithErrors : FilterListUiEvent
    data object AddFailed : FilterListUiEvent
    data object ToggleSavedWithErrors : FilterListUiEvent
    data object ToggleFailed : FilterListUiEvent
    data object RefreshPartialFailure : FilterListUiEvent
    data object RefreshFailed : FilterListUiEvent
    data object DeleteFailed : FilterListUiEvent
}

class FilterListsViewModel(
    private val repository: FilterListRepository,
    private val operationDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    val filterLists: StateFlow<List<FilterList>> = repository.filterLists
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filterListsUi: StateFlow<List<FilterListUiModel>> = combine(
        repository.filterLists,
        repository.cacheVersion
    ) { lists, _ ->
        lists.map { FilterListUiModel(it, repository.getFilterLastUpdated(it)) }
    }
        .flowOn(operationDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filterCount: StateFlow<Int> = repository.filterListCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val isLoaded: StateFlow<Boolean> = repository.isLoaded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isLoading: StateFlow<Boolean> = repository.isLoading
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val downloadProgress: StateFlow<Pair<Int, Int>?> = repository.downloadProgress
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _events = Channel<FilterListUiEvent>(Channel.BUFFERED)
    val events: Flow<FilterListUiEvent> = _events.receiveAsFlow()

    /** URL 合法后才回调关闭对话框；重复 URL 和网络结果随后通过 Snackbar 反馈。 */
    fun addFilterList(name: String, url: String, onValidUrl: () -> Unit = {}) {
        val trimmedName = name.trim()
        val trimmedUrl = url.trim()
        if (!isValidFilterListHttpUrl(trimmedUrl)) {
            _events.trySend(FilterListUiEvent.InvalidUrl)
            return
        }
        // 同步查重命中时保留对话框与输入（列表 UI 值即当前已加载配置）；
        // 仓库层仍做权威去重，竞态下以其 DuplicateUrl 结果为准。
        val duplicateKey = FilterList.normalizedUrlKey(trimmedUrl)
        if (filterListsUi.value.any {
                FilterList.normalizedUrlKey(it.filterList.url) == duplicateKey
            }
        ) {
            _events.trySend(FilterListUiEvent.DuplicateUrl)
            return
        }
        onValidUrl()
        launchOperation(FilterListUiEvent.AddFailed) {
            val filterList = FilterList(
                id = UUID.randomUUID().toString(),
                name = trimmedName,
                url = trimmedUrl,
                isEnabled = true,
                isBuiltIn = false
            )
            handleMutationResult(
                repository.addFilterList(filterList),
                savedWithErrors = FilterListUiEvent.AddSavedWithErrors
            )
        }
    }

    fun toggleFilterList(filterList: FilterList) {
        launchOperation(FilterListUiEvent.ToggleFailed) {
            handleMutationResult(
                repository.updateFilterList(filterList.copy(isEnabled = !filterList.isEnabled)),
                savedWithErrors = FilterListUiEvent.ToggleSavedWithErrors
            )
        }
    }

    fun deleteFilterList(listId: String) {
        launchOperation(FilterListUiEvent.DeleteFailed) {
            repository.deleteFilterList(listId)
        }
    }

    fun refreshLists() {
        launchOperation(FilterListUiEvent.RefreshFailed) {
            val result = repository.refreshLists()
            if (!result.allListsRefreshed) {
                _events.trySend(refreshFailureEvent(result))
            }
        }
    }

    private fun handleMutationResult(
        result: FilterListOperationResult,
        savedWithErrors: FilterListUiEvent
    ) {
        val event = when (result) {
            FilterListOperationResult.Success -> null
            is FilterListOperationResult.SavedWithErrors -> savedWithErrors
            FilterListOperationResult.DuplicateUrl -> FilterListUiEvent.DuplicateUrl
            FilterListOperationResult.InvalidUrl -> FilterListUiEvent.InvalidUrl
            FilterListOperationResult.NotFound -> FilterListUiEvent.ToggleFailed
        }
        event?.let(_events::trySend)
    }

    private fun refreshFailureEvent(result: FilterRefreshResult): FilterListUiEvent {
        return if (result.hasUsableData) {
            FilterListUiEvent.RefreshPartialFailure
        } else {
            FilterListUiEvent.RefreshFailed
        }
    }

    private fun launchOperation(failureEvent: FilterListUiEvent, block: suspend () -> Unit) {
        viewModelScope.launch(operationDispatcher) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Filter list operation failed" }
                _events.trySend(failureEvent)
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
