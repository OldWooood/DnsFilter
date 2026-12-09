package com.deatrg.dnsfilter.ui.screens.dnsserver

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.deatrg.dnsfilter.AppLog
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.domain.model.DnsServer
import com.deatrg.dnsfilter.domain.repository.DnsServerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class DnsServersViewModel(
    private val repository: DnsServerRepository
) : ViewModel() {

    val dnsServers: StateFlow<List<DnsServer>> = repository.dnsServers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 操作失败事件（缓冲 Channel：无收集者时不丢，界面恢复后仍能消费并提示）。
    private val _errors = Channel<String>(Channel.BUFFERED)
    val errors: Flow<String> = _errors.receiveAsFlow()

    fun addServer(name: String, address: String) {
        launchOperation {
            val server = DnsServer(
                id = UUID.randomUUID().toString(),
                name = name,
                address = address,
                isEnabled = true
            )
            repository.addDnsServer(server)
        }
    }

    fun toggleServer(server: DnsServer) {
        launchOperation {
            repository.updateDnsServer(server.copy(isEnabled = !server.isEnabled))
        }
    }

    fun deleteServer(serverId: String) {
        launchOperation {
            repository.deleteDnsServer(serverId)
        }
    }

    fun resetToDefaults() {
        launchOperation {
            repository.resetToDefaults()
        }
    }

    private fun launchOperation(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "DNS server operation failed" }
                _errors.trySend(e.message ?: "Operation failed")
            }
        }
    }

    companion object {
        private const val TAG = "DnsServersViewModel"

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                DnsServersViewModel(ServiceLocator.provideDnsServerRepository())
            }
        }
    }
}
