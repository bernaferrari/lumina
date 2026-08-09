package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.engine.protocol.ChatMessage
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.ui.viewmodel.SessionSideEffect
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.ContainerHost
import kotlin.time.Clock

/**
 * In-session chat (sheet visibility + message send), extracted from
 * [com.luminaflex.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [ContainerHost] and exposes its slice as [state].
 */
class SessionChatController(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val rustBridge: RustEngineBridge,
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
        reduce { state.copy(chatVisible = !state.chatVisible) }
    }

    fun sendChatMessage(text: String) = host.intent {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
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
        runCatching { rustBridge.sendChat(trimmed) }
    }
}
