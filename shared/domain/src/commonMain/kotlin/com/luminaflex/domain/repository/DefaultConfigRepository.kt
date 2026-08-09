package com.luminaflex.domain.repository

import com.luminaflex.domain.model.LuminaConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class DefaultConfigRepository : ConfigRepository {
    private val config = MutableStateFlow(LuminaConfig())

    override fun observeConfig(): Flow<LuminaConfig> = config.asStateFlow()

    override suspend fun getConfig(): LuminaConfig = config.value

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig {
        val loaded = LuminaConfig()
        config.value = loaded
        return loaded
    }

    override suspend fun exportToYaml(): String = ""
}
