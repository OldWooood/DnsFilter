package com.deatrg.dnsfilter.data.repository

import com.deatrg.dnsfilter.data.local.PreferencesManager
import com.deatrg.dnsfilter.domain.model.DnsServer
import com.deatrg.dnsfilter.domain.repository.DnsServerRepository
import kotlinx.coroutines.flow.Flow

class DnsServerRepositoryImpl(
    private val preferencesManager: PreferencesManager
) : DnsServerRepository {

    override val dnsServers: Flow<List<DnsServer>> = preferencesManager.dnsServers

    override suspend fun addDnsServer(server: DnsServer) {
        // 端点去重（同一 ip/host + 端口只保留一条；1.1.1.1 与 1.1.1.1:53 视为同一端点）。
        val key = DnsServer.normalizedKey(server.address)
        preferencesManager.editDnsServers { current ->
            if (current.any { DnsServer.normalizedKey(it.address) == key }) current else current + server
        }
    }

    override suspend fun updateDnsServer(server: DnsServer) {
        preferencesManager.editDnsServers { current ->
            current.map { existing ->
                if (existing.id == server.id) server.copy(isBuiltIn = existing.isBuiltIn) else existing
            }
        }
    }

    override suspend fun deleteDnsServer(serverId: String) {
        preferencesManager.editDnsServers { current ->
            current.filterNot { it.id == serverId && !it.isBuiltIn }
        }
    }

    override suspend fun resetToDefaults() {
        preferencesManager.resetDnsServersToDefaults()
    }
}
