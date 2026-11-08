package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.isImplemented
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.PinHasher
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_pin_saved_lumina_will_lock_on
import com.lumina.ui.res.msg_this_transport_is_not_available_yet
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.HomeSettingsState
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import com.lumina.ui.viewmodel.toHomeSettingsState
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/** The Settings pages' actions: each persists through [HomeSettingsCoordinator] and re-derives the settings projection. */
internal class HomeSettingsActions(
    private val host: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val homeSettings: HomeSettingsCoordinator,
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val discoverHosts: (showErrors: Boolean) -> Unit,
    private val enableTailscale: () -> Unit,
) {
    fun openSettings() = host.intent {
        interactionLogger.action("screen.home", "settings.open")
        reduce { state.copy(settingsVisible = true) }
    }

    fun closeSettings() = host.intent {
        interactionLogger.action("sheet.settings", "settings.close")
        reduce { state.copy(settingsVisible = false) }
    }

    /**
     * Dismisses the first-run onboarding wizard permanently by persisting
     * [com.lumina.domain.model.AppSettings.onboardingCompleted]. Called both
     * when the user finishes the wizard and when they tap Skip on any step.
     */
    fun completeOnboarding() = host.intent {
        interactionLogger.action("screen.home", "onboarding.complete")
        persistSetting { it.copy(app = it.app.copy(onboardingCompleted = true)) }
    }

    fun exportSettingsYaml() = host.intent {
        interactionLogger.action("sheet.settings", "config.export_yaml")
        val yaml = configRepository.exportToYaml()
        postSideEffect(HomeSideEffect.CopyConfigYaml(yaml))
    }

    fun setAutoFindDevices(enabled: Boolean) = host.intent {
        persistSetting { it.copy(connectivity = it.connectivity.copy(mdnsDiscovery = enabled)) }
        if (enabled) discoverHosts(false)
    }

    fun setTailscaleEnabled(enabled: Boolean) = host.intent {
        if (enabled) {
            enableTailscale()
        } else {
            val config = homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = false)) }
            reduce {
                state.copy(
                    tailscaleActive = false,
                    settings = config.toHomeSettingsState(),
                )
            }
        }
    }

    fun setStreamQualityPreset(preset: StreamQualityPreset) = host.intent {
        val enableColor = state.settings.highQualityColor
        persistSetting { config ->
            config.copy(
                streaming = config.streaming.copy(
                    qualityPreset = preset,
                    wideColorEnabled = enableColor,
                ),
            )
        }
    }

    fun setRequirePin(enabled: Boolean) = host.intent {
        persistSetting { config ->
            config.copy(
                security = config.security.copy(
                    requirePin = enabled,
                    pinHash = if (enabled) config.security.pinHash else null,
                ),
            )
        }
    }

    fun setTransportPreference(preference: TransportPreference) = host.intent {
        if (!preference.isImplemented()) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_this_transport_is_not_available_yet)))
            return@intent
        }
        persistSetting { it.copy(app = it.app.copy(transportPreference = preference)) }
    }

    fun removeTrustedHost(hostId: String) = host.intent {
        persistSetting { config ->
            config.copy(
                security =
                config.security.copy(
                    trustedHosts =
                    config.security.trustedHosts.filterNot {
                        it.equals(hostId, ignoreCase = true)
                    },
                ),
            )
        }
    }

    fun trustHost(candidateId: String) = host.intent {
        val hostId = candidateId.trim()
        // The picker admits saved computers, never an arbitrary discovery result.
        if (state.addressBook.none { it.hostId == hostId } && state.savedHosts.none { it.id == hostId }) return@intent
        if (hostId.isBlank()) return@intent
        persistSetting { config ->
            val hosts = config.security.trustedHosts
            if (hosts.any { it.equals(hostId, ignoreCase = true) }) {
                config
            } else {
                config.copy(security = config.security.copy(trustedHosts = hosts + hostId))
            }
        }
    }

    fun showCopiedMessage(message: UiText) = host.intent {
        postSideEffect(HomeSideEffect.ShowMessage(message))
    }

    fun setAppPin(pin: String) = host.intent {
        val hash = PinHasher.hash(pin)
        persistSetting { it.copy(security = it.security.copy(requirePin = true, pinHash = hash)) }
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_pin_saved_lumina_will_lock_on)))
    }

    fun setAllowCidrList(value: String) = host.intent {
        val ranges = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        persistSetting { it.copy(security = it.security.copy(allowCidrList = ranges)) }
    }

    fun setHighQualityColor(enabled: Boolean) = host.intent {
        interactionLogger.state("sheet.settings", "high_quality_color", mapOf("enabled" to enabled.toString()))
        persistSetting { current -> current.copy(streaming = current.streaming.copy(wideColorEnabled = enabled)) }
    }

    fun setSmoothScaling(enabled: Boolean) = host.intent {
        interactionLogger.state("sheet.settings", "smooth_scaling", mapOf("enabled" to enabled.toString()))
        persistSetting { config -> config.copy(viewer = config.viewer.copy(smoothScaling = enabled)) }
    }

    /**
     * Single persist-and-reduce step for settings setters that need more than a plain
     * config write: applies [persist] to the durable config (via
     * [HomeSettingsCoordinator.update]) and re-derives [HomeSettingsState] from the
     * updated [LuminaConfig] in the same intent.
     */
    private suspend fun Syntax<HomeState, HomeSideEffect>.persistSetting(persist: (LuminaConfig) -> LuminaConfig) {
        val config = homeSettings.update(persist)
        reduce { state.copy(settings = config.toHomeSettingsState()) }
    }

    /**
     * Settings entry point for the settings pages: persists [persist] to the durable
     * config and re-derives [HomeSettingsState] from the result, so the projection is
     * always the one derived from [LuminaConfig] instead of a hand-mirrored copy.
     */
    fun updateSetting(persist: (LuminaConfig) -> LuminaConfig) = host.intent { persistSetting(persist) }
}
