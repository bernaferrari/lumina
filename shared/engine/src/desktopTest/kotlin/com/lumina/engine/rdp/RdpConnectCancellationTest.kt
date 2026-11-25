package com.lumina.engine.rdp

import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.RdpConnectOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals

class RdpConnectCancellationTest {
    @Test
    fun cancellingTheCoroutineClosesTheNativeHandshakeSocket(): Unit = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            listener.soTimeout = 3_000
            val connecting = launch(Dispatchers.IO) {
                PlatformRust.rdpConnectConfig(
                    RdpConnectOptions(
                        host = listener.inetAddress.hostAddress,
                        port = listener.localPort,
                        username = "fixture",
                        password = "",
                    ),
                )
            }
            listener.accept().use { peer ->
                peer.soTimeout = 2_000
                val input = peer.getInputStream()
                assertEquals(4, input.readNBytes(4).size)
                withTimeout(1_000) { connecting.cancelAndJoin() }
                // Consume any remaining negotiation bytes. EOF must come from cancelling the native socket.
                input.readBytes()
                assertEquals(-1, input.read())
            }
        }
    }
}
