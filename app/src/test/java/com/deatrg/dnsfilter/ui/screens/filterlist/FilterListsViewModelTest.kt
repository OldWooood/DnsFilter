package com.deatrg.dnsfilter.ui.screens.filterlist

import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterListOperationResult
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FilterListsViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private class FakeFilterListRepository(
        initial: List<FilterList> = emptyList()
    ) : FilterListRepository {
        private val backing = MutableStateFlow(initial)
        override val filterLists: StateFlow<List<FilterList>> = backing.asStateFlow()
        override val filterListCount = MutableStateFlow(0)
        override val isLoaded = MutableStateFlow(false)
        override val isLoading = MutableStateFlow(false)
        override val downloadProgress = MutableStateFlow<Pair<Int, Int>?>(null)
        override val cacheVersion = MutableStateFlow(0L)

        var addedList: FilterList? = null
        var updatedList: FilterList? = null
        var deletedListId: String? = null
        var refreshCalls = 0
        var failWith: Exception? = null
        var addResult: FilterListOperationResult = FilterListOperationResult.Success
        var updateResult: FilterListOperationResult = FilterListOperationResult.Success
        var refreshResult = successfulRefresh()
        val lastUpdatedById = mutableMapOf<String, Long>()

        override suspend fun addFilterList(list: FilterList): FilterListOperationResult {
            failWith?.let { throw it }
            addedList = list
            backing.value = backing.value + list
            return addResult
        }

        override suspend fun updateFilterList(list: FilterList): FilterListOperationResult {
            failWith?.let { throw it }
            updatedList = list
            backing.value = backing.value.map { if (it.id == list.id) list else it }
            return updateResult
        }

        override suspend fun deleteFilterList(listId: String) {
            failWith?.let { throw it }
            deletedListId = listId
            backing.value = backing.value.filterNot { it.id == listId }
        }

        override suspend fun loadFilterLists(): FilterRefreshResult = successfulRefresh()

        override suspend fun refreshLists(): FilterRefreshResult {
            failWith?.let { throw it }
            refreshCalls++
            return refreshResult
        }

        override fun getFilterLastUpdated(filterList: FilterList): Long? =
            lastUpdatedById[filterList.id]
    }

    private lateinit var repository: FakeFilterListRepository
    private lateinit var viewModel: FilterListsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = FakeFilterListRepository()
        viewModel = FilterListsViewModel(repository, dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun addFilterListCreatesEnabledListWithGeneratedId() = runTest(dispatcher) {
        var dialogClosed = false
        viewModel.addFilterList("Mine", "https://example.com/hosts.txt") { dialogClosed = true }
        advanceUntilIdle()

        val added = repository.addedList
        assertEquals("Mine", added?.name)
        assertEquals("https://example.com/hosts.txt", added?.url)
        assertTrue(added?.isEnabled == true)
        assertTrue(added?.id?.isNotBlank() == true)
        assertTrue(dialogClosed)
        assertEquals(1, repository.filterLists.value.size)
    }

    @Test
    fun invalidUrlKeepsDialogOpenAndDoesNotCallRepository() = runTest(dispatcher) {
        var dialogClosed = false
        viewModel.addFilterList("Mine", "ftp://example.com/hosts.txt") { dialogClosed = true }
        advanceUntilIdle()

        assertFalse(dialogClosed)
        assertEquals(null, repository.addedList)
        assertEquals(FilterListUiEvent.InvalidUrl, viewModel.events.first())
    }

    @Test
    fun duplicateUrlEmitsSemanticEvent() = runTest(dispatcher) {
        repository.addResult = FilterListOperationResult.DuplicateUrl
        viewModel.addFilterList("Mine", "https://example.com/hosts.txt")
        advanceUntilIdle()

        assertEquals(FilterListUiEvent.DuplicateUrl, viewModel.events.first())
    }

    @Test
    fun duplicateUrlKeepsDialogOpenForCorrection() = runTest(dispatcher) {
        val existing = FilterList(
            id = "l1", name = "Existing", url = "https://example.com/hosts.txt", isEnabled = true
        )
        val duplicateRepository = FakeFilterListRepository(initial = listOf(existing))
        val duplicateViewModel = FilterListsViewModel(duplicateRepository, dispatcher)
        val collected = async { duplicateViewModel.filterListsUi.first { items -> items.isNotEmpty() } }
        advanceUntilIdle()
        collected.await()

        var dialogClosed = false
        duplicateViewModel.addFilterList("Mine", "https://EXAMPLE.com/hosts.txt") { dialogClosed = true }
        advanceUntilIdle()

        assertFalse(dialogClosed)
        assertEquals(null, duplicateRepository.addedList)
        assertEquals(FilterListUiEvent.DuplicateUrl, duplicateViewModel.events.first())
    }

    @Test
    fun savedListWithDownloadFailureEmitsExplicitSavedEvent() = runTest(dispatcher) {
        repository.addResult = FilterListOperationResult.SavedWithErrors(
            FilterRefreshResult(false, false, setOf("new-list"))
        )
        viewModel.addFilterList("Mine", "https://example.com/hosts.txt")
        advanceUntilIdle()

        assertEquals(FilterListUiEvent.AddSavedWithErrors, viewModel.events.first())
    }

    @Test
    fun toggleFilterListFlipsEnabledState() = runTest(dispatcher) {
        val existing = FilterList(id = "l1", name = "L", url = "https://e.example/h", isEnabled = true)
        repository.addFilterList(existing)

        viewModel.toggleFilterList(existing)
        advanceUntilIdle()

        assertEquals("l1", repository.updatedList?.id)
        assertEquals(false, repository.updatedList?.isEnabled)
        assertEquals(false, repository.filterLists.value.single().isEnabled)
    }

    @Test
    fun toggleDownloadFailureEmitsSavedWithErrorsEvent() = runTest(dispatcher) {
        val existing = FilterList(id = "l1", name = "L", url = "https://e.example/h", isEnabled = false)
        repository.addFilterList(existing)
        repository.updateResult = FilterListOperationResult.SavedWithErrors(
            FilterRefreshResult(false, false, setOf("l1"))
        )

        viewModel.toggleFilterList(existing)
        advanceUntilIdle()

        assertEquals(FilterListUiEvent.ToggleSavedWithErrors, viewModel.events.first())
    }

    @Test
    fun deleteFilterListPassesIdThrough() = runTest(dispatcher) {
        viewModel.deleteFilterList("l9")
        advanceUntilIdle()

        assertEquals("l9", repository.deletedListId)
    }

    @Test
    fun refreshListsDelegatesToRepository() = runTest(dispatcher) {
        viewModel.refreshLists()
        advanceUntilIdle()

        assertEquals(1, repository.refreshCalls)
    }

    @Test
    fun partialRefreshWithUsableCacheEmitsPartialFailure() = runTest(dispatcher) {
        repository.refreshResult = FilterRefreshResult(true, false, setOf("l1"))
        viewModel.refreshLists()
        advanceUntilIdle()

        assertEquals(FilterListUiEvent.RefreshPartialFailure, viewModel.events.first())
    }

    @Test
    fun operationFailureEmitsLocalizedEventInsteadOfRawException() = runTest(dispatcher) {
        repository.failWith = IllegalStateException("storage boom")

        viewModel.addFilterList("Mine", "https://example.com/hosts.txt")
        advanceUntilIdle()

        assertEquals(FilterListUiEvent.AddFailed, viewModel.events.first())
        assertEquals(null, repository.addedList)
    }

    @Test
    fun filterListsUiCombinesListsWithLastUpdatedTimes() = runTest(dispatcher) {
        val existing = FilterList(id = "l1", name = "Anti-Ad", url = "https://anti-ad.net/domains.txt")
        repository.addFilterList(existing)
        repository.lastUpdatedById["l1"] = 123_456L
        repository.cacheVersion.value = 1L

        val collected = async { viewModel.filterListsUi.first { items -> items.isNotEmpty() } }
        advanceUntilIdle()

        val items = collected.await()
        assertEquals(1, items.size)
        assertEquals(existing, items.single().filterList)
        assertEquals(123_456L, items.single().lastUpdated)
    }

    private companion object {
        fun successfulRefresh() = FilterRefreshResult(
            hasUsableData = true,
            allListsRefreshed = true,
            failedListIds = emptySet()
        )
    }
}
