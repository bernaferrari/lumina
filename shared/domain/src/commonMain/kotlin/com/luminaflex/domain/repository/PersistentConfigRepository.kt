package com.luminaflex.domain.repository

import com.luminaflex.domain.config.LuminaBundledConfig
import com.luminaflex.domain.config.LuminaConfigDefaults
import com.luminaflex.domain.config.LuminaYamlDefaults
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.security.sealedForStorage
import com.luminaflex.domain.security.unsealedForRuntime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton(binds = [ConfigRepository::class])
class PersistentConfigRepository(private val storage: ConfigStorage) : ConfigRepository {
    private val config = MutableStateFlow(LuminaConfig())
    private val loadMutex = Mutex()
    private var loaded = false

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

    override fun observeConfig(): Flow<LuminaConfig> = config.asStateFlow()

    override suspend fun getConfig(): LuminaConfig {
        ensureLoaded()
        return config.value
    }

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        ensureLoaded()
        val updated = transform(config.value)
        config.value = updated
        storage.write(json.encodeToString(updated.sealedForStorage()))
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig {
        ensureLoaded()
        val merged = LuminaConfigDefaults.apply(LuminaYamlDefaults.mergeFromYamlText(config.value, yaml))
        config.value = merged
        storage.write(json.encodeToString(merged.sealedForStorage()))
        return merged
    }

    override suspend fun exportToYaml(): String {
        ensureLoaded()
        return LuminaYamlDefaults.exportMinimalYaml(config.value)
    }

    private suspend fun ensureLoaded() {
        loadMutex.withLock {
            if (loaded) return
            val hadPersisted = storage.read()?.isNotBlank() == true
            storage
                .read()
                ?.let { raw ->
                    runCatching { json.decodeFromString<LuminaConfig>(raw) }
                        .onSuccess { decoded ->
                            config.value = LuminaConfigDefaults.apply(decoded.unsealedForRuntime())
                        }.onFailure { error ->
                            println(
                                "WARN [PersistentConfigRepository] Failed to decode persisted " +
                                    "config (length=${raw.length}); keeping defaults. ${error::class.simpleName}: ${error.message}",
                            )
                        }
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
