package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.relay.RelayConnectivityException
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.res.Res
import com.lumina.ui.res.aui_relay_url_required
import com.lumina.ui.res.msg_add_a_connection_server_in_settings
import com.lumina.ui.res.msg_connection_server_removed
import com.lumina.ui.res.msg_connection_server_removed_computers_on_your
import com.lumina.ui.res.msg_couldn_t_reach_the_connection_server_2
import com.lumina.ui.res.msg_enter_a_9_digit_lumina_id
import com.lumina.ui.res.msg_enter_the_6_digit_support_code
import com.lumina.ui.res.msg_enter_the_device_password
import com.lumina.ui.res.msg_that_code_didn_t_work_try
import com.lumina.ui.res.msg_the_connection_server_didn_t_accept
import com.lumina.ui.text.resolve
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import com.lumina.ui.viewmodel.toHomeSettingsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/** Relay URL configuration, support-code connection, and relay-device session launch actions. */
internal class HomeRelayActions(
    private val container: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val relay: HomeRelayDeps,
    private val settings: HomeSettingsDeps,
    private val homeConnect: HomeConnectCoordinator,
    private val discoverHosts: (showErrors: Boolean) -> Unit,
    private val scope: CoroutineScope,
    private val isClosed: () -> Boolean,
    private val launchSession: suspend Syntax<HomeState, HomeSideEffect>.(String) -> Unit,
) {
    private val supportCodeConnectGate = Mutex()

    fun configureRelayUrl(url: String) = container.intent {
        val normalized = homeConnect.normalizeRelayUrl(url) ?: return@intent
        homeConnect.applyRelayUrl(normalized)
        val current = settings.configRepository.getConfig()
        reduce {
            state.copy(
                relayUrl = current.connectivity.relayUrl,
                settings = current.toHomeSettingsState(),
            )
        }
        discoverHosts(false)
    }

    fun clearRelayUrl() = container.intent {
        homeConnect.clearRelay()
        val current = settings.configRepository.getConfig()
        if (current.connectivity.relayUrl != null) return@intent
        relay.relayPresence.clearPresence()
        reduce {
            state.copy(
                relayUrl = null,
                settings = current.toHomeSettingsState(),
                statusMessage = uiText(Res.string.msg_connection_server_removed_computers_on_your),
            )
        }
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_connection_server_removed)))
    }

    /** Saves a relay URL and completes host registration before onboarding advances. */
    suspend fun configureRelayForHost(url: String): Result<Unit> {
        val normalized = homeConnect.normalizeRelayUrl(url)
            ?: return Result.failure(IllegalArgumentException(uiText(Res.string.aui_relay_url_required).resolve()))
        return suspendRunCatching {
            homeConnect.applyRelayUrl(normalized)
            val current = settings.configRepository.getConfig()
            container.intent {
                reduce {
                    state.copy(
                        relayUrl = current.connectivity.relayUrl,
                        settings = current.toHomeSettingsState(),
                    )
                }
            }
            relay.relayPresence.ensureRegistered().getOrThrow()
            // The onboarding sheet shows the failure's message, so it carries resolved copy.
            val registered = settings.configRepository.getConfig().connectivity
            if (registered.relayUrl != normalized || registered.relayDeviceId.isNullOrBlank()) {
                throw IllegalStateException(uiText(Res.string.msg_the_connection_server_didn_t_accept).resolve())
            }
        }
    }

    fun connectToRelayWithSupportCode(code: String, inlineFeedback: Boolean = true): Job {
        // A one-time code must not be consumed twice by a rapid Enter/click pair.
        if (isClosed() || !supportCodeConnectGate.tryLock()) return scope.launch { }
        val request = container.intent {
            val trimmed = homeConnect.validateSupportCode(code)
            if (trimmed == null) {
                val message = uiText(Res.string.msg_enter_the_6_digit_support_code)
                reduce { state.copy(supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            }
            val relayUrl = state.relayUrl ?: settings.configRepository.getConfig().connectivity.relayUrl
            if (relayUrl.isNullOrBlank()) {
                val message = uiText(Res.string.msg_add_a_connection_server_in_settings)
                reduce { state.copy(supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            }
            reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTING, supportCodeBusy = true, supportCodeError = null) }
            try {
                val conn = homeConnect.connectWithSupportCode(relayUrl, trimmed)
                postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
                reduce {
                    state.copy(
                        supportCodeBusy = false,
                        supportCodeLaunchRevision = state.supportCodeLaunchRevision + 1,
                    )
                }
            } catch (cancelled: CancellationException) {
                reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED, supportCodeBusy = false) }
                throw cancelled
            } catch (error: Exception) {
                val message = if (error is RelayConnectivityException) {
                    uiText(Res.string.msg_couldn_t_reach_the_connection_server_2)
                } else {
                    uiText(Res.string.msg_that_code_didn_t_work_try)
                }
                reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED, supportCodeBusy = false, supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
            }
        }
        request.invokeOnCompletion { supportCodeConnectGate.unlock() }
        return request
    }

    fun clearSupportCodeFeedback() = container.intent {
        if (!state.supportCodeBusy) reduce { state.copy(supportCodeError = null) }
    }

    fun connectToRelayDevice(deviceId: String, password: String) = container.intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        if (trimmedId == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_a_9_digit_lumina_id)))
            return@intent
        }
        val trimmedPassword = password.trim()
        if (trimmedPassword.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_the_device_password)))
            return@intent
        }
        settings.interactionLogger.action(
            "screen.home",
            "host.connect_relay",
            mapOf("device_id" to trimmedId),
        )
        val displayName =
            state.hosts.find { it.id == trimmedId }?.displayName
                ?: state.savedHosts.find { it.id == trimmedId }?.displayName
                ?: trimmedId
        val hostId = saveRelayRoute(trimmedId, trimmedPassword, displayName) ?: return@intent
        launchSession(hostId)
    }

    internal suspend fun Syntax<HomeState, HomeSideEffect>.saveRelayRoute(deviceId: String, password: String, name: String): String? = try {
        homeConnect.saveRelayComputer(deviceId, password, name)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val message = error.message?.let(::verbatim) ?: uiText(Res.string.msg_add_a_connection_server_in_settings)
        postSideEffect(HomeSideEffect.ShowMessage(message))
        null
    }
}
