package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.ChatMessage
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_message_could_not_be_sent_try
import com.lumina.ui.res.msg_reconnect_before_sending_this_message
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import org.orbitmvi.orbit.OrbitContainerHost
import kotlin.time.Clock

/**
 * In-session chat (sheet visibility + message send), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost]; the view model exposes the slice as its own flow.
 */
class SessionChatController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val engineProvider: () -> ProtocolEngine?,
) {

    /** A chat message arrived from the host. */
    fun onChatMessage(message: ChatMessage) = host.intent {
        reduce {
            state.copy(
                tools = state.tools.copy(
                    chatMessages = state.tools.chatMessages + message,
                ),
            )
        }
    }

    fun toggleChat() = host.intent {
        if (!state.connection.supportsLuminaTools && !state.tools.chatVisible) return@intent
        val permission = SessionPermissionPolicy.checkChat(state.input.permissions)
        if (!state.tools.chatVisible && permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permissionDenialText(permission.reason)))
            return@intent
        }
        reduce {
            state.copy(
                tools = state.tools.copy(
                    chatVisible = !state.tools.chatVisible,
                ),
            )
        }
    }

    suspend fun sendChatMessage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        var sent = false
        host.intent {
            if (!state.connection.supportsLuminaTools) return@intent
            val permission = SessionPermissionPolicy.checkChat(state.input.permissions)
            if (permission is PermissionDecision.Deny) {
                postSideEffect(SessionSideEffect.ShowToast(permissionDenialText(permission.reason)))
                return@intent
            }
            if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) {
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_reconnect_before_sending_this_message)))
                return@intent
            }
            val engine = engineProvider()?.takeIf { it.isConnected }
            if (engine == null) {
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_reconnect_before_sending_this_message)))
                return@intent
            }
            val owner = SessionEngineOwner(engine, state.connection.hostId)
            try {
                engine.sendChat(trimmed).getOrThrow()
                if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
                reduce {
                    state.copy(
                        tools = state.tools.copy(
                            chatMessages = state.tools.chatMessages +
                                ChatMessage(
                                    text = trimmed,
                                    fromHost = false,
                                    timestampMs = Clock.System.now().toEpochMilliseconds(),
                                ),
                        ),
                    )
                }
                sent = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_message_could_not_be_sent_try)))
            }
        }.join()
        return sent
    }
}
