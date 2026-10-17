package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.sunshine.SunshineInputDelivery
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionOwnedFeatureRoutingTest {
    private class Host(scope: CoroutineScope) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container = scope.container<SessionUiState, SessionSideEffect>(
            SessionUiState(
                connection = SessionConnectionState(
                    hostId = "box",
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                input = SessionInputState(
                    permissions = SessionPermissions(canTunnel = true),
                ),
            ),
        )
    }

    @Test fun chatAndTunnelsResolveTheActiveEngineAndRejectLateReplies() = runTest {
        for (reconnectSameEngine in listOf(false, true)) {
            val host = Host(backgroundScope)
            val original = SessionFeatureTestEngine()
            val replacement = SessionFeatureTestEngine()
            var current: ProtocolEngine = original
            val entered = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            original.chat = {
                entered.complete(Unit)
                reply.await()
            }
            val controller = SessionChatController(host) { current }
            val pending = async { controller.sendChatMessage("belongs to original") }
            entered.await()
            if (reconnectSameEngine) original.sessionGeneration++ else current = replacement
            reply.complete(Unit)
            assertFalse(pending.await())
            assertTrue(host.container.stateFlow.value.tools.chatMessages.isEmpty())

            var listEntered = CompletableDeferred<Unit>()
            var listReply = CompletableDeferred<Unit>()
            val owner = current as SessionFeatureTestEngine
            owner.listTunnels = {
                listEntered.complete(Unit)
                listReply.await()
                listOf("retired")
            }
            val tunnels = SessionTunnelController(host) { current }
            val listing = tunnels.refreshTunnels()
            listEntered.await()
            owner.sessionGeneration++
            listReply.complete(Unit)
            listing.join()
            assertTrue(host.container.stateFlow.value.tools.tunnels.isEmpty())
        }
    }

    @Test fun featureActionsRouteThroughTheSessionEngine() = runTest {
        val host = Host(backgroundScope)
        val owned = SessionFeatureTestEngine()
        val calls = mutableListOf<String>()
        owned.whiteboard = { calls += "drawing:$it" }
        owned.switchSides = { calls += "switch" }
        owned.screenshot = {
            calls += "screenshot"
            error("capture unavailable")
        }
        owned.transfer = { _, from, to, _ -> calls += "transfer:$from:$to" }
        owned.vpnStart = { calls += "vpn-start" }
        owned.vpnStop = { calls += "vpn-stop" }
        val log = Files.createTempFile("owned-feature-routing", ".jsonl")
        val media = SessionMediaServices()
        try {
            val controller = SessionFeatureController(
                host,
                media,
                InteractionLogger(
                    JsonlEventLogWriter(log.toString()),
                    FakeConfigRepository(LuminaConfig()),
                    DefaultPluginEventBus(),
                    backgroundScope,
                ),
                { owned },
            )
            controller.sendWhiteboard("[]").join()
            controller.switchSides().join()
            controller.takeScreenshot().join()
            controller.transferSession("tablet", null).join()
            controller.toggleVpn().join()
            controller.toggleVpn().join()
            assertEquals(listOf("drawing:[]", "switch", "screenshot", "transfer:box:tablet", "vpn-start", "vpn-stop"), calls)
            assertFalse(host.container.stateFlow.value.tools.vpnTunnelActive)
            assertFalse(host.container.stateFlow.value.media.screenshotBusy)
        } finally {
            media.close()
            Files.deleteIfExists(log)
        }
    }

    @Test fun nativeAndSunshineScrollDirectionIsAppliedExactlyOnce() = runTest {
        for (sunshine in listOf(false, true)) {
            val host = Host(backgroundScope)
            var hostReverse = false
            val wire = mutableListOf<InputEvent.MouseScroll>()
            val applied = mutableListOf<Int>()
            val engine = object : SessionFeatureTestEngine() {
                override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
                    if (event is InputEvent.MouseScroll) {
                        wire += event
                        applied += if (hostReverse) -event.deltaY else event.deltaY
                    }
                    return Result.success(Unit)
                }
            }.apply { reverseScroll = { hostReverse = it } }
            val log = Files.createTempFile("scroll-direction", ".jsonl")
            val media = SessionMediaServices()
            try {
                val features = SessionFeatureController(
                    host,
                    media,
                    InteractionLogger(
                        JsonlEventLogWriter(log.toString()),
                        FakeConfigRepository(LuminaConfig()),
                        DefaultPluginEventBus(),
                        backgroundScope,
                    ),
                    { engine },
                )
                val sender = Any()
                val dispatcher = SessionLiteralInputDispatcher(
                    sunshineRoute = { if (sunshine) SunshineLiteralRoute(1, sender) else null },
                    deliverOverSunshineStream = { events, generation ->
                        events.filterIsInstance<SunshineInputEvent.Scroll>().forEach { applied += it.dy.toInt() }
                        SunshineInputDelivery.Delivered(generation)
                    },
                    activeEngine = { engine },
                    reverseScroll = { host.container.stateFlow.value.input.reverseScroll },
                )
                dispatcher.dispatch(listOf(SunshineInputEvent.Scroll(0f, 1f)))
                features.toggleReverseScroll().join()
                dispatcher.dispatch(listOf(SunshineInputEvent.Scroll(0f, 1f)))
                features.toggleReverseScroll().join()
                dispatcher.dispatch(listOf(SunshineInputEvent.Scroll(0f, 1f)))
                assertEquals(listOf(1, -1, 1), applied)
                if (!sunshine) assertEquals(listOf(1, 1, 1), wire.map { it.deltaY }, "Native direction is host-owned")
            } finally {
                media.close()
                Files.deleteIfExists(log)
            }
        }
    }
}
