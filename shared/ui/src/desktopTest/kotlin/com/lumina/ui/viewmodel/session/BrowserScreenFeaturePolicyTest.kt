package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.SessionPermissions
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionMediaState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserScreenFeaturePolicyTest {
    private class Host(scope: CoroutineScope, initial: SessionUiState) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container: Container<SessionUiState, SessionSideEffect> = scope.container(initial)
    }

    @Test
    fun confirmedBrowserRoleCannotElevateControlOrSendUnsupportedFeatureMessages() = runTest {
        val permissions = SessionPermissions.WatchOnly.copy(canChat = false)
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    browserScreenViewOnly = true,
                ),
                input = SessionInputState(
                    watchOnlyMode = true,
                    permissions = permissions,
                ),
                media = SessionMediaState(
                    // Stale advertised capabilities must not elevate this explicit owner role.
                    audioSupported = true,
                    collaborationSupported = true,
                    recordingSupported = true,
                ),
            ),
        )
        var sent = 0
        val engine = SessionFeatureTestEngine().apply {
            whiteboard = { sent++ }
            switchSides = { sent++ }
            reverseScroll = { sent++ }
        }
        val path = Files.createTempFile("browser-screen-policy", ".jsonl")
        val writer = JsonlEventLogWriter(path.toString())
        try {
            val controller = SessionFeatureController(
                host,
                SessionMediaServices(),
                InteractionLogger(writer, FakeConfigRepository(LuminaConfig()), DefaultPluginEventBus(), backgroundScope),
                { engine },
            )
            controller.toggleWatchOnlyMode().join()
            controller.toggleAudio().join()
            controller.toggleCollaboration().join()
            controller.toggleRecording().join()
            controller.switchSides().join()
            controller.toggleReverseScroll().join()
            controller.sendWhiteboard("fixture strokes").join()
            val state = host.container.stateFlow.value
            assertTrue(state.input.watchOnlyMode)
            assertEquals(permissions, state.input.permissions)
            assertFalse(state.media.audioEnabled)
            assertFalse(state.media.collaborationEnabled)
            assertFalse(state.media.recordingEnabled)
            assertFalse(state.input.reverseScroll)
            assertEquals(0, sent)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun browserChatCannotSendOrOpenDespiteAConnectedTransport() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    browserScreenViewOnly = true,
                ),
            ),
        )
        val sent = mutableListOf<String>()
        val engine = SessionFeatureTestEngine().apply {
            chat = {
                sent.add(it)
                Unit
            }
        }
        val controller = SessionChatController(host) { engine }
        controller.toggleChat().join()
        assertFalse(controller.sendChatMessage("must stay local"))
        assertFalse(host.container.stateFlow.value.tools.chatVisible)
        assertTrue(sent.isEmpty())
        assertTrue(host.container.stateFlow.value.tools.chatMessages.isEmpty())
    }

    @Test
    fun browserRoleCannotOpenOrMutateNativeTunnels() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    browserScreenViewOnly = true,
                ),
            ),
        )
        var requests = 0
        val engine = SessionFeatureTestEngine().apply {
            listTunnels = {
                requests++
                emptyList()
            }
            openTunnel = {
                requests++
                "unavailable"
            }
            closeTunnel = { requests++ }
        }
        val controller = SessionTunnelController(host) { engine }
        controller.toggleTunnelSheet().join()
        controller.refreshTunnels().join()
        controller.openTunnel(8080).join()
        controller.closeTunnel("fixture").join()
        assertEquals(0, requests)
        assertFalse(host.container.stateFlow.value.tools.tunnelSheetVisible)
    }
}
