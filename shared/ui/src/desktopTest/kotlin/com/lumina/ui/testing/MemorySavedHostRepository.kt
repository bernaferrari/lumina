package com.lumina.ui.testing

import com.lumina.domain.model.SavedHost
import com.lumina.domain.repository.SavedHostRepository
import kotlinx.coroutines.flow.MutableStateFlow

class MemorySavedHostRepository : SavedHostRepository {
    private val hosts = MutableStateFlow<List<SavedHost>>(emptyList())
    override fun observeSavedHosts() = hosts
    override suspend fun getAll() = hosts.value
    override suspend fun getById(id: String) = hosts.value.find { it.id == id }
    override suspend fun getByHostId(hostId: String) = hosts.value.find { it.hostId == hostId }
    override suspend fun upsert(host: SavedHost) {
        hosts.value = hosts.value.filterNot { it.id == host.id } + host
    }
    override suspend fun delete(id: String) {
        hosts.value = hosts.value.filterNot { it.id == id }
    }
    override suspend fun deleteByHostId(hostId: String) {
        hosts.value = hosts.value.filterNot { it.hostId == hostId }
    }
}
