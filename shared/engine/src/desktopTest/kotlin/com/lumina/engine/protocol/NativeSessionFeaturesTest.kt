package com.lumina.engine.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NativeSessionFeaturesTest {
    private class Backend : NativeSessionFeatureBackend {
        val calls = mutableListOf<String>()
        override fun sendChat(text: String) {
            calls += "chat:$text"
        }
        override fun captureScreenshot(): VideoFrame {
            calls += "screenshot"
            return VideoFrame(1, 1, 0, ByteArray(4), 4)
        }
        override fun requestSwitchSides() {
            calls += "switch"
        }
        override fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) {
            calls +=
                "transfer:$toDevice"
        }
        override fun openTcpTunnel(localPort: Int): String {
            calls += "tunnel:$localPort"
            return "tunnel-1"
        }
        override fun closeTcpTunnel(tunnelId: String) {
            calls += "close:$tunnelId"
        }
        override fun listTcpTunnels(): List<String> {
            calls += "list"
            return listOf("tunnel-1")
        }
    }

    @Test fun featuresUseOnlyTheirOwnedBackendAndKeepResults() = runTest {
        val owner = Backend()
        val unrelated = Backend()
        val features = NativeSessionFeatures(owner, { 1L }, { true }, {}, StandardTestDispatcher(testScheduler))
        features.execute("Chat") { sendChat("hello") }.getOrThrow()
        assertEquals(1, features.execute("Screenshot") { captureScreenshot() }.getOrThrow().width)
        features.execute("Switch") { requestSwitchSides() }.getOrThrow()
        features.execute("Transfer") { sendSessionTransfer("id", "a", "b", null) }.getOrThrow()
        assertEquals("tunnel-1", features.execute("Tunnel") { openTcpTunnel(8080) }.getOrThrow())
        features.execute("Tunnel") { closeTcpTunnel("tunnel-1") }.getOrThrow()
        assertEquals(listOf("tunnel-1"), features.execute("Tunnel") { listTcpTunnels() }.getOrThrow())
        assertEquals(
            listOf(
                "chat:hello",
                "screenshot",
                "switch",
                "transfer:b",
                "tunnel:8080",
                "close:tunnel-1",
                "list",
            ),
            owner.calls,
        )
        assertTrue(unrelated.calls.isEmpty())
    }

    @Test fun retiringGenerationWhilePermissionIsPendingCannotSendToReplacementSession() = runTest {
        val owner = Backend()
        var generation = 1L
        val entered = CompletableDeferred<Unit>()
        val permission = CompletableDeferred<Unit>()
        val features = NativeSessionFeatures(owner, { generation }, { true }, {
            entered.complete(Unit)
            permission.await()
        }, StandardTestDispatcher(testScheduler))
        val pending = async { features.execute("Chat") { sendChat("private") } }
        entered.await()
        generation++
        permission.complete(Unit)
        assertIs<UnavailableProtocolOperation>(pending.await().exceptionOrNull())
        assertTrue(owner.calls.isEmpty())
    }

    @Test fun queuedIoRechecksOwnerAndDisconnectedCommandsFailExplicitly() = runTest {
        val owner = Backend()
        var generation = 1L
        var connected = true
        val features = NativeSessionFeatures(owner, { generation }, { connected }, {}, StandardTestDispatcher(testScheduler))
        connected = false
        assertIs<UnavailableProtocolOperation>(features.execute("Tunnels") { listTcpTunnels() }.exceptionOrNull())
        connected = true
        val pending = async(start = CoroutineStart.UNDISPATCHED) { features.execute("Chat") { sendChat("private") } }
        generation++
        runCurrent()
        assertIs<UnavailableProtocolOperation>(pending.await().exceptionOrNull())
        assertTrue(owner.calls.isEmpty())
    }
}
