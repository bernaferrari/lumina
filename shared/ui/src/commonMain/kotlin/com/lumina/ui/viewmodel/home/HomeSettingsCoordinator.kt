package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import org.koin.core.annotation.Factory

/**
 * Config write helper for home/settings: persists a transform through
 * [ConfigRepository.updateConfig] and returns the resulting [LuminaConfig] so
 * callers re-derive their UI state from it instead of hand-mirroring fields.
 */
@Factory
class HomeSettingsCoordinator(private val configRepository: ConfigRepository) {
    suspend fun update(block: (LuminaConfig) -> LuminaConfig): LuminaConfig {
        configRepository.updateConfig(block)
        return configRepository.getConfig()
    }
}
