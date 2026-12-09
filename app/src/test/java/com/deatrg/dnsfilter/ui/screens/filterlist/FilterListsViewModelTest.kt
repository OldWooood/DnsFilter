package com.deatrg.dnsfilter.ui.screens.filterlist

import com.deatrg.dnsfilter.domain.model.FilterList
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
        val lastUpdatedById = mutableMapOf<String, Long>()

        override suspend fun addFilterList(list: FilterList) {
            failWith?.let { throw it }
            addedList = list
            backing.value = backing.value + list
        }

        override suspend fun updateFilterList(list: FilterList) {
            updatedList = list
            backing.value = backing.value.map { if (it.id == list.id) list else it }
        }

        override suspend fun deleteFilterList(listId: String) {
            deletedListId = listId
            backing.value = backing.value.filterNot { it.id == listId }
        }

        override suspend fun loadFilterLists(): Boolean = true

        override suspend fun refreshLists(): Boolean {
            refreshCalls++
            return true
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
        viewModel = FilterListsViewModel(repository)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun addFilterListCreatesEnabledListWithGeneratedId() = runTest(dispatcher) {
        viewModel.addFilterList("Mine", "https://example.com/hosts.txt")
        advanceUntilIdle()

        val added = repository.addedList
        assertEquals("Mine", added?.name)
        assertEquals("https://example.com/hosts.txt", added?.url)
        assertTrue(added?.isEnabled == true)
        assertTrue(added?.id?.isNotBlank() == true)
        assertEquals(1, repository.filterLists.value.size)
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
    fun operationFailureEmitsErrorEventInsteadOfCrashing() = runTest(dispatcher) {
        repository.failWith = IllegalStateException("storage boom")

        viewModel.addFilterList("Mine", "https://example.com/hosts.txt")
        advanceUntilIdle()

        assertEquals("storage boom", viewModel.errors.first())
        assertEquals(null, repository.addedList)
    }

    @Test
    fun filterListsUiCombinesListsWithLastUpdatedTimes() = runTest(dispatcher) {
        val existing = FilterList(id = "l1", name = "Anti-Ad", url = "https://anti-ad.net/domains.txt")
        repository.addFilterList(existing)
        repository.lastUpdatedById["l1"] = 123_456L
        // cacheVersion 变化触发 UiModel 重新组合（ViewModel 以此为失效信号）。
        repository.cacheVersion.value = 1L

        val collected = async {
            viewModel.filterListsUi.first { items -> items.isNotEmpty() }
        }
        advanceUntilIdle()

        val items = collected.await()
        assertEquals(1, items.size)
        assertEquals(existing, items.single().filterList)
        assertEquals(123_456L, items.single().lastUpdated)
    }
}
