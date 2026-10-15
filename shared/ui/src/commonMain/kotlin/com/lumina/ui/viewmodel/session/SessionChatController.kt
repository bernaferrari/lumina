package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.ChatMessage
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.OrbitContainerHost
import kotlin.time.Clock

/**
 * In-session chat (sheet visibility + message send), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost] and exposes its slice as [state].
 */
class SessionChatController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val engineProvider: () -> ProtocolEngine?,
) {
    /** The chat slice of [SessionUiState]. */
    data class Slice(val chatVisible: Boolean, val chatMessages: List<ChatMessage>)

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        chatVisible = chatVisible,
        chatMessages = chatMessages,
    )

    fun toggleChat() = host.intent {
        if (state.browserScreenViewOnly) return@intent
        val permission = SessionPermissionPolicy.checkChat(state.permissions)
        if (!state.chatVisible && permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        reduce { state.copy(chatVisible = !state.chatVisible) }
    }

    suspend fun sendChatMessage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        var sent = false
        host.intent {
            if (state.browserScreenViewOnly) return@intent
            val permission = SessionPermissionPolicy.checkChat(state.permissions)
            if (permission is PermissionDecision.Deny) {
                postSideEffect(SessionSideEffect.ShowToast(permission.reason))
                return@intent
            }
            if (state.connectionStatus != ConnectionStatus.CONNECTED) {
                postSideEffect(SessionSideEffect.ShowToast("Reconnect before sending this message."))
                return@intent
            }
            val engine = engineProvider()?.takeIf { it.isConnected }
            if (engine == null) {
                postSideEffect(SessionSideEffect.ShowToast("Reconnect before sending this message."))
                return@intent
            }
            val owner = SessionEngineOwner(engine, state.hostId)
            try {
                engine.sendChat(trimmed).getOrThrow()
                if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
                reduce {
                    state.copy(
                        chatMessages =
                        state.chatMessages +
                            ChatMessage(
                                text = trimmed,
                                fromHost = false,
                                timestampMs = Clock.System.now().toEpochMilliseconds(),
                            ),
                    )
                }
                sent = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
                postSideEffect(SessionSideEffect.ShowToast("Message could not be sent. Try again."))
            }
        }.join()
        return sent
    }
}
