package com.lumina.domain.repository

import com.lumina.domain.config.LuminaBundledConfig
import com.lumina.domain.config.LuminaConfigDefaults
import com.lumina.domain.config.LuminaYamlDefaults
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.sealedForStorage
import com.lumina.domain.security.unsealedForRuntime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton(binds = [ConfigRepository::class])
class PersistentConfigRepository(private val storage: ConfigStorage) : ConfigRepository {
    private val config = MutableStateFlow(LuminaConfig())

    /** One read-only view for every observer: Compose call sites key on its identity. */
    private val observed: StateFlow<LuminaConfig> = config.asStateFlow()
    private val loadMutex = Mutex()
    private val updateMutex = Mutex()
    private var loaded = false

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

    override fun observeConfig(): Flow<LuminaConfig> = observed

    override suspend fun getConfig(): LuminaConfig {
        ensureLoaded()
        return config.value
    }

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        ensureLoaded()
        updateMutex.withLock {
            val updated = transform(config.value)
            storage.write(json.encodeToString(updated.sealedForStorage()))
            config.value = updated
        }
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig {
        ensureLoaded()
        return updateMutex.withLock {
            val merged = LuminaConfigDefaults.apply(LuminaYamlDefaults.mergeFromYamlText(config.value, yaml))
            storage.write(json.encodeToString(merged.sealedForStorage()))
            config.value = merged
            merged
        }
    }

    override suspend fun exportToYaml(): String {
        ensureLoaded()
        return LuminaYamlDefaults.exportMinimalYaml(config.value)
    }

    private suspend fun ensureLoaded() {
        loadMutex.withLock {
            if (loaded) return
            val stored = storage.read()
            val hadPersisted = !stored.isNullOrBlank()
            stored?.let { raw ->
                val decoded = suspendRunCatching { json.decodeFromString<LuminaConfig>(raw) }
                    .onFailure { error ->
                        LuminaLog.warn(
                            "PersistentConfigRepository",
                            "Failed to decode persisted config (length=${raw.length}); keeping defaults.",
                            error,
                        )
                        (storage as? CorruptConfigQuarantine)?.quarantineCorrupt()
                    }.getOrNull()
                // Unavailable crypto is retryable; it must not quarantine a valid config.
                decoded?.let { config.value = LuminaConfigDefaults.apply(it.unsealedForRuntime()) }
            }
            if (!hadPersisted) {
                LuminaBundledConfig.loadDefaultYaml()?.let { yaml ->
                    config.value = LuminaYamlDefaults.mergeFromYamlText(config.value, yaml)
                }
            }
            config.value = LuminaConfigDefaults.apply(config.value)
            loaded = true
        }
    }
}
