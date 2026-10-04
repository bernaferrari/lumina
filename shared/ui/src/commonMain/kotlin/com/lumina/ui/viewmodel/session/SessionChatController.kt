package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.protocol.ChatMessage
import com.lumina.engine.rust.RustEngineBridge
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
    rustBridge: RustEngineBridge,
    private val sendChat: (String) -> Unit = rustBridge::sendChat,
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
        reduce { state.copy(chatVisible = !state.chatVisible) }
    }

    suspend fun sendChatMessage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        var sent = false
        host.intent {
            if (state.browserScreenViewOnly) return@intent
            if (state.connectionStatus != ConnectionStatus.CONNECTED) {
                postSideEffect(SessionSideEffect.ShowToast("Reconnect before sending this message."))
                return@intent
            }
            try {
                sendChat(trimmed)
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
                postSideEffect(SessionSideEffect.ShowToast("Message could not be sent. Try again."))
            }
        }.join()
        return sent
    }
}
