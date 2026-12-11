package com.deatrg.dnsfilter.ui.screens.dnsserver

import com.deatrg.dnsfilter.domain.model.DnsServer
import com.deatrg.dnsfilter.domain.repository.DnsServerRepository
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
class DnsServersViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private class FakeDnsServerRepository(
        initial: List<DnsServer> = emptyList()
    ) : DnsServerRepository {
        private val backing = MutableStateFlow(initial)
        override val dnsServers: StateFlow<List<DnsServer>> = backing.asStateFlow()

        var addedServer: DnsServer? = null
        var updatedServer: DnsServer? = null
        var deletedServerId: String? = null
        var resetToDefaultsCalls = 0
        var failWith: Exception? = null

        override suspend fun addDnsServer(server: DnsServer) {
            failWith?.let { throw it }
            addedServer = server
            backing.value = backing.value + server
        }

        override suspend fun updateDnsServer(server: DnsServer) {
            failWith?.let { throw it }
            updatedServer = server
            backing.value = backing.value.map { if (it.id == server.id) server else it }
        }

        override suspend fun deleteDnsServer(serverId: String) {
            failWith?.let { throw it }
            deletedServerId = serverId
            backing.value = backing.value.filterNot { it.id == serverId }
        }

        override suspend fun resetToDefaults() {
            failWith?.let { throw it }
            resetToDefaultsCalls++
        }
    }

    private lateinit var repository: FakeDnsServerRepository
    private lateinit var viewModel: DnsServersViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = FakeDnsServerRepository(
            listOf(
                DnsServer(id = "1", name = "Tencent", address = "119.29.29.29", isEnabled = true, isBuiltIn = true)
            )
        )
        viewModel = DnsServersViewModel(repository)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun addServerCreatesEnabledServerWithGeneratedId() = runTest(dispatcher) {
        viewModel.addServer("Custom", "223.5.5.5:53")
        advanceUntilIdle()

        val added = repository.addedServer
        assertEquals("Custom", added?.name)
        assertEquals("223.5.5.5:53", added?.address)
        assertTrue(added?.isEnabled == true)
        assertTrue(added?.id?.isNotBlank() == true)
        assertEquals(2, repository.dnsServers.value.size)
    }

    @Test
    fun toggleServerFlipsEnabledStateOfTargetOnly() = runTest(dispatcher) {
        val target = DnsServer(id = "u1", name = "Mine", address = "1.1.1.1", isEnabled = false)
        repository.addDnsServer(target)
        viewModel.toggleServer(target)
        advanceUntilIdle()

        assertEquals(target.id, repository.updatedServer?.id)
        assertTrue(repository.updatedServer?.isEnabled == true)
        // 内置服务器的启用状态不受牵连。
        assertTrue(repository.dnsServers.value.first { it.id == "1" }.isEnabled)
    }

    @Test
    fun deleteServerPassesIdThroughAndRemovesEntry() = runTest(dispatcher) {
        viewModel.deleteServer("1")
        advanceUntilIdle()

        assertEquals("1", repository.deletedServerId)
        assertTrue(repository.dnsServers.value.none { it.id == "1" })
    }

    @Test
    fun resetToDefaultsDelegatesToRepository() = runTest(dispatcher) {
        viewModel.resetToDefaults()
        advanceUntilIdle()

        assertEquals(1, repository.resetToDefaultsCalls)
    }

    @Test
    fun operationFailureEmitsErrorEventInsteadOfCrashing() = runTest(dispatcher) {
        repository.failWith = IllegalStateException("storage boom")

        viewModel.addServer("Custom", "223.5.5.5")
        advanceUntilIdle()

        // 错误经缓冲 Channel 发出，界面不在收集也能事后消费到。
        assertEquals(DnsServerError.AddFailed, viewModel.errors.first())
        assertEquals(null, repository.addedServer)
    }

    @Test
    fun updateDeleteAndResetFailuresEmitTheirTypedErrors() = runTest(dispatcher) {
        repository.failWith = IllegalStateException("storage boom")
        val server = repository.dnsServers.value.first()

        viewModel.toggleServer(server)
        advanceUntilIdle()
        assertEquals(DnsServerError.UpdateFailed, viewModel.errors.first())

        viewModel.deleteServer(server.id)
        advanceUntilIdle()
        assertEquals(DnsServerError.DeleteFailed, viewModel.errors.first())

        viewModel.resetToDefaults()
        advanceUntilIdle()
        assertEquals(DnsServerError.ResetFailed, viewModel.errors.first())
    }

    @Test
    fun dnsServersStateFlowReflectsRepositoryFlow() = runTest(dispatcher) {
        // WhileSubscribed 在有收集者时启动上游订阅。
        val collected = async {
            viewModel.dnsServers.first { servers -> servers.any { it.id == "new" } }
        }
        repository.addDnsServer(
            DnsServer(id = "new", name = "New", address = "8.8.8.8", isEnabled = true)
        )
        advanceUntilIdle()

        val servers = collected.await()
        assertTrue(servers.any { it.id == "new" && it.address == "8.8.8.8" })
        assertFalse(servers.isEmpty())
    }
}
