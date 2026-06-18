package com.luminaflex.domain.repository

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.StreamMetrics
import kotlinx.coroutines.flow.Flow

interface ConfigRepository {
    fun observeConfig(): Flow<LuminaConfig>
    suspend fun getConfig(): LuminaConfig
    suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig)
    suspend fun loadFromYaml(yaml: String): LuminaConfig
    suspend fun exportToYaml(): String
}

interface HostRepository {
    fun observeHosts(): Flow<List<RemoteHost>>
    suspend fun getHost(id: String): RemoteHost?
    suspend fun upsertHost(host: RemoteHost)
    suspend fun removeHost(id: String)
    suspend fun discoverLocalHosts(): List<RemoteHost>
    suspend fun publishDiscovered(hosts: List<RemoteHost>)
}

interface SessionRepository {
    fun observeActiveSession(): Flow<NegotiatedSession?>
    fun observeMetrics(): Flow<StreamMetrics>
    suspend fun getProfiles(): List<ConnectionProfile>
    suspend fun saveProfile(profile: ConnectionProfile)
    suspend fun deleteProfile(id: String)
}

interface PluginRepository {
    fun observeInstalledPlugins(): Flow<List<String>>
    suspend fun installPlugin(id: String, source: ByteArray)
    suspend fun uninstallPlugin(id: String)
    suspend fun isEnabled(id: String): Boolean
    suspend fun setEnabled(id: String, enabled: Boolean)
}