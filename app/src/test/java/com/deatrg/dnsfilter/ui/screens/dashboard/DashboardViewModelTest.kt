package com.deatrg.dnsfilter.ui.screens.dashboard

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.deatrg.dnsfilter.data.local.StatisticsBuffer
import com.deatrg.dnsfilter.domain.model.DnsServer
import com.deatrg.dnsfilter.domain.model.FilterList
import com.deatrg.dnsfilter.domain.model.FilterListOperationResult
import com.deatrg.dnsfilter.domain.model.FilterRefreshResult
import com.deatrg.dnsfilter.domain.repository.DnsServerRepository
import com.deatrg.dnsfilter.domain.repository.FilterListRepository
import com.deatrg.dnsfilter.service.VpnStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private class FakeDnsServerRepository(
        enabledCount: Int
    ) : DnsServerRepository {
        override val dnsServers = MutableStateFlow(
            List(enabledCount) { index ->
                DnsServer(
                    id = index.toString(),
                    name = "DNS $index",
                    address = "1.1.1.$index",
                    isEnabled = true
                )
            }
        )

        override suspend fun addDnsServer(server: DnsServer) = Unit
        override suspend fun updateDnsServer(server: DnsServer) = Unit
        override suspend fun deleteDnsServer(serverId: String) = Unit
        override suspend fun resetToDefaults() = Unit
    }

    private class FakeFilterListRepository(
        private val result: FilterRefreshResult
    ) : FilterListRepository {
        override val filterLists = MutableStateFlow<List<FilterList>>(emptyList())
        override val filterListCount = MutableStateFlow(0)
        override val isLoaded = MutableStateFlow(false)
        override val isLoading = MutableStateFlow(false)
        override val downloadProgress = MutableStateFlow<Pair<Int, Int>?>(null)
        override val cacheVersion = MutableStateFlow(0L)

        override suspend fun addFilterList(list: FilterList): FilterListOperationResult =
            FilterListOperationResult.Success

        override suspend fun updateFilterList(list: FilterList): FilterListOperationResult =
            FilterListOperationResult.Success

        override suspend fun deleteFilterList(listId: String) = Unit

        override suspend fun loadFilterLists(): FilterRefreshResult {
            isLoaded.value = true
            filterListCount.value = if (result.hasUsableData) 1 else 0
            return result
        }

        override suspend fun refreshLists(): FilterRefreshResult = loadFilterLists()
        override fun getFilterLastUpdated(filterList: FilterList): Long? = null
    }

    private class FakeServiceIntentEmitter(
        private val onStart: () -> Unit = {},
        private val onStop: () -> Unit = {}
    ) : VpnServiceIntentEmitter {
        var startCalls = 0
            private set
        var stopCalls = 0
            private set

        override fun emitStart() {
            startCalls++
            onStart()
        }

        override fun emitStop() {
            stopCalls++
            onStop()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun startWithoutEnabledDnsServerReportsErrorAndDoesNotEmitIntent() = runTest(dispatcher) {
        val fixture = createFixture(enabledDnsServers = 0)

        fixture.viewModel.toggleVpn(true)
        advanceUntilIdle()

        assertEquals(VpnError.NoDnsServers, fixture.viewModel.vpnErrors.firstOrTimeout())
        assertEquals(0, fixture.emitter.startCalls)
        assertFalse(fixture.viewModel.isVpnProcessing.value)
    }

    @Test
    fun startWithoutUsableBlocklistReportsErrorAndDoesNotEmitIntent() = runTest(dispatcher) {
        val fixture = createFixture(filterResult = filterResult(hasUsableData = false))

        fixture.viewModel.toggleVpn(true)
        advanceUntilIdle()

        assertEquals(VpnError.NoBlocklistData, fixture.viewModel.vpnErrors.firstOrTimeout())
        assertEquals(0, fixture.emitter.startCalls)
        assertFalse(fixture.viewModel.isVpnProcessing.value)
    }

    @Test
    fun consecutiveStartsAreSerializedAndSecondRechecksState() = runTest(dispatcher) {
        val fixture = createFixture()

        fixture.viewModel.toggleVpn(true)
        fixture.viewModel.toggleVpn(true)
        runCurrent()

        assertTrue(fixture.viewModel.isVpnProcessing.value)
        assertEquals(1, fixture.emitter.startCalls)

        fixture.vpnState.setRunning(true)
        advanceUntilIdle()

        assertEquals(1, fixture.emitter.startCalls)
        assertEquals(0, fixture.emitter.stopCalls)
        assertFalse(fixture.viewModel.isVpnProcessing.value)
        assertNull(fixture.viewModel.vpnErrors.firstOrTimeout())
    }

    @Test
    fun queuedStartAndStopRunInOrderWithoutProcessingGap() = runTest(dispatcher) {
        val fixture = createFixture()

        fixture.viewModel.toggleVpn(true)
        fixture.viewModel.toggleVpn(false)
        runCurrent()
        fixture.vpnState.setRunning(true)
        runCurrent()

        assertEquals(1, fixture.emitter.startCalls)
        assertEquals(1, fixture.emitter.stopCalls)
        assertTrue("Queued stop must keep processing set", fixture.viewModel.isVpnProcessing.value)

        fixture.vpnState.setRunning(false)
        advanceUntilIdle()

        assertFalse(fixture.viewModel.isVpnProcessing.value)
        assertNull(fixture.viewModel.vpnErrors.firstOrTimeout())
    }

    @Test
    fun immediateServiceStartFailureFinishesOnceWithoutWaitingForTimeout() = runTest(dispatcher) {
        lateinit var state: VpnStateHolder
        val fixture = createFixture(
            onStart = { state.reportStartFailed() },
            vpnState = VpnStateHolder().also { state = it }
        )
        val errors = mutableListOf<VpnError>()
        val collector = launch { fixture.viewModel.vpnErrors.collect { errors += it } }

        fixture.viewModel.toggleVpn(true)
        runCurrent()

        assertEquals(listOf(VpnError.StartFailed), errors)
        assertFalse(fixture.viewModel.isVpnProcessing.value)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("Failure must not also produce a timeout error", 1, errors.size)
        collector.cancel()
    }

    @Test
    fun startTimeoutEmitsOnlyOneErrorAndResetsProcessing() = runTest(dispatcher) {
        val fixture = createFixture()
        val errors = mutableListOf<VpnError>()
        val collector = launch { fixture.viewModel.vpnErrors.collect { errors += it } }

        fixture.viewModel.toggleVpn(true)
        advanceUntilIdle()

        assertEquals(listOf(VpnError.StartFailed), errors)
        assertFalse(fixture.viewModel.isVpnProcessing.value)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, errors.size)
        collector.cancel()
    }

    @Test
    fun stopTimeoutEmitsStopFailedAndResetsProcessing() = runTest(dispatcher) {
        val fixture = createFixture()
        fixture.vpnState.setRunning(true)

        fixture.viewModel.toggleVpn(false)
        advanceUntilIdle()

        assertEquals(VpnError.StopFailed, fixture.viewModel.vpnErrors.firstOrTimeout())
        assertEquals(1, fixture.emitter.stopCalls)
        assertFalse(fixture.viewModel.isVpnProcessing.value)
    }

    @Test
    fun cancellingQueuedAndActiveTogglesResetsProcessing() = runTest(dispatcher) {
        val fixture = createFixture()

        fixture.viewModel.toggleVpn(true)
        fixture.viewModel.toggleVpn(false)
        runCurrent()
        assertTrue(fixture.viewModel.isVpnProcessing.value)

        fixture.viewModel.viewModelScope.cancel()
        runCurrent()

        assertFalse(fixture.viewModel.isVpnProcessing.value)
        assertEquals(1, fixture.emitter.startCalls)
        assertEquals(0, fixture.emitter.stopCalls)
    }

    @Test
    fun partialRefreshFailureStillStartsWhenUsableDataExists() = runTest(dispatcher) {
        val fixture = createFixture(
            filterResult = FilterRefreshResult(
                hasUsableData = true,
                allListsRefreshed = false,
                failedListIds = setOf("unavailable")
            )
        )

        fixture.viewModel.toggleVpn(true)
        runCurrent()

        assertEquals(1, fixture.emitter.startCalls)
        assertTrue(fixture.viewModel.isVpnProcessing.value)
        fixture.vpnState.setRunning(true)
        advanceUntilIdle()
        assertNull(fixture.viewModel.vpnErrors.firstOrTimeout())
    }

    private fun createFixture(
        enabledDnsServers: Int = 1,
        filterResult: FilterRefreshResult = filterResult(hasUsableData = true),
        vpnState: VpnStateHolder = VpnStateHolder(),
        onStart: () -> Unit = {},
        onStop: () -> Unit = {}
    ): Fixture {
        val emitter = FakeServiceIntentEmitter(onStart = onStart, onStop = onStop)
        val viewModel = DashboardViewModel(
            application = Application(),
            dnsServerRepository = FakeDnsServerRepository(enabledDnsServers),
            filterListRepository = FakeFilterListRepository(filterResult),
            statisticsBuffer = StatisticsBuffer(
                CoroutineScope(SupervisorJob() + dispatcher)
            ),
            vpnState = vpnState,
            serviceIntentEmitter = emitter,
            vpnStateTimeoutMs = VPN_TIMEOUT_MS
        )
        return Fixture(viewModel, emitter, vpnState)
    }

    private data class Fixture(
        val viewModel: DashboardViewModel,
        val emitter: FakeServiceIntentEmitter,
        val vpnState: VpnStateHolder
    )

    private companion object {
        const val VPN_TIMEOUT_MS = 100L

        fun filterResult(hasUsableData: Boolean) = FilterRefreshResult(
            hasUsableData = hasUsableData,
            allListsRefreshed = hasUsableData,
            failedListIds = emptySet()
        )

        suspend fun Flow<VpnError>.firstOrTimeout(): VpnError? =
            withTimeoutOrNull(1_000) { first() }
    }
}
