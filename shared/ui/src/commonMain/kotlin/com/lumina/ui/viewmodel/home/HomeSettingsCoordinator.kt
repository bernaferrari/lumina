package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.repository.ConfigRepository
import org.koin.core.annotation.Factory

/**
 * Config write helpers for home/settings. HomeViewModel still owns Orbit reduce for HomeSettingsState
 * because those updates are tightly coupled to UI state; this coordinator centralizes the config copies.
 */
@Factory
class HomeSettingsCoordinator(private val configRepository: ConfigRepository) {
    suspend fun update(block: (LuminaConfig) -> LuminaConfig) = configRepository.updateConfig(block)

    suspend fun setAutoFindDevices(enabled: Boolean) = update { it.copy(connectivity = it.connectivity.copy(mdnsDiscovery = enabled)) }

    suspend fun setAutoConnectEnabled(enabled: Boolean) = update { it.copy(app = it.app.copy(autoConnectEnabled = enabled)) }

    suspend fun setTailscaleEnabled(enabled: Boolean) = update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = enabled)) }

    suspend fun setPhoneViewportDefault(enabled: Boolean) {
        val presetId = if (enabled) ViewportPreset.IPhone15Pro.id else ViewportPreset.Full.id
        update { it.copy(viewer = it.viewer.copy(lastViewportPresetId = presetId)) }
    }

    suspend fun setHostLiveNotification(enabled: Boolean) = update { it.copy(app = it.app.copy(hostLiveNotification = enabled)) }

    suspend fun setTheme(theme: String) = update { it.copy(app = it.app.copy(theme = theme)) }

    suspend fun setAccent(accent: String) = update { it.copy(app = it.app.copy(accent = accent)) }

    suspend fun setMatchHostTheme(enabled: Boolean) = update { it.copy(app = it.app.copy(matchHostTheme = enabled)) }

    suspend fun setFrameRateLock(enabled: Boolean) = update { it.copy(streaming = it.streaming.copy(frameRateLock = enabled)) }

    suspend fun setBiometricUnlock(enabled: Boolean) = update { it.copy(security = it.security.copy(biometricUnlock = enabled)) }

    suspend fun setAuditLogging(enabled: Boolean) = update { it.copy(security = it.security.copy(auditLogging = enabled)) }

    suspend fun setDeveloperMode(enabled: Boolean) = update { it.copy(features = it.features.copy(developerMode = enabled)) }

    suspend fun setMenuBarIconEnabled(enabled: Boolean) = update { it.copy(app = it.app.copy(menuBarIconEnabled = enabled)) }

    suspend fun setHideDockWhenBackgrounded(enabled: Boolean) = update { it.copy(app = it.app.copy(hideDockWhenBackgrounded = enabled)) }

    suspend fun setOnboardingCompleted(completed: Boolean) = update { it.copy(app = it.app.copy(onboardingCompleted = completed)) }
}
