package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionActionOutcomeTest {
    private class Host(scope: CoroutineScope, initialState: SessionUiState) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container: Container<SessionUiState, SessionSideEffect> = scope.container(initialState)
    }

    @Test
    fun failedChatSendKeepsTheConversationUnchanged() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        val controller = SessionChatController(host, backgroundScope, RustEngineBridge()) {
            throw IllegalStateException("transport failed")
        }

        assertFalse(controller.sendChatMessage("  hello  "))
        assertTrue(host.container.stateFlow.value.chatMessages.isEmpty())
        assertEquals(
            SessionSideEffect.ShowToast("Message could not be sent. Try again."),
            host.container.sideEffectFlow.first(),
        )
    }

    @Test
    fun successfulChatSendAddsOnlyTheAcceptedMessage() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        val accepted = mutableListOf<String>()
        val controller = SessionChatController(host, backgroundScope, RustEngineBridge(), accepted::add)

        assertTrue(controller.sendChatMessage("  hello  "))
        assertEquals(listOf("hello"), accepted)
        assertEquals(listOf("hello"), host.container.stateFlow.value.chatMessages.map { it.text })
    }

    @Test
    fun failedTunnelActionsKeepTheLastKnownList() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(connectionStatus = ConnectionStatus.CONNECTED, tunnels = listOf("existing")),
        )
        val controller = SessionTunnelController(
            host = host,
            scope = backgroundScope,
            rustBridge = RustEngineBridge(),
            listTunnels = { throw IllegalStateException("list failed") },
            openTunnelOnHost = { throw IllegalStateException("open failed") },
            closeTunnelOnHost = { throw IllegalStateException("close failed") },
        )

        controller.refreshTunnels().join()
        controller.openTunnel(8080).join()
        controller.closeTunnel("existing").join()
        runCurrent()

        assertEquals(listOf("existing"), host.container.stateFlow.value.tunnels)
        assertEquals(
            listOf(
                "Couldn’t load tunnels. Try again.",
                "Couldn’t open tunnel. Check the port and try again.",
                "Couldn’t close tunnel. Try again.",
            ),
            List(3) { (host.container.sideEffectFlow.first() as SessionSideEffect.ShowToast).message },
        )
    }

    @Test
    fun successfulTunnelOpenRefreshesTheVisibleList() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        var openedPort: Int? = null
        val controller = SessionTunnelController(
            host = host,
            scope = backgroundScope,
            rustBridge = RustEngineBridge(),
            listTunnels = { listOf("new-tunnel") },
            openTunnelOnHost = {
                openedPort = it
                "new-tunnel"
            },
        )

        controller.openTunnel(8080).join()
        runCurrent()

        assertEquals(8080, openedPort)
        assertEquals(listOf("new-tunnel"), host.container.stateFlow.value.tunnels)
    }
}
