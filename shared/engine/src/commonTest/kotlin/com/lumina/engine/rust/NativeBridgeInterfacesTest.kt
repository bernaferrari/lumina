package com.lumina.engine.rust

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativeBridgeInterfacesTest {
    @Test
    fun rustEngineBridgeConformsToAllFocusedCapabilityInterfaces() {
        val check: (RustEngineBridge) -> Unit = { bridge ->
            val viewer: NativeViewerTransport = bridge
            val webrtc: NativeWebRtcBridge = bridge
            val host: NativeHostBridge = bridge
            val files: NativeFileBridge = bridge
            val tunnels: NativeTunnelBridge = bridge
            val cipher: NativeSecretCipher = bridge
            assertTrue(viewer === bridge)
            assertTrue(webrtc === bridge)
            assertTrue(host === bridge)
            assertTrue(files === bridge)
            assertTrue(tunnels === bridge)
            assertTrue(cipher === bridge)
        }
        assertTrue(check.hashCode() != 0)
    }

    @Test
    fun narrowInterfaceConsumersDoNotDependOnFullBridge() {
        val cipher = object : NativeSecretCipher {
            override fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = plaintext.reversedArray()

            override fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
        }
        val tunnels = object : NativeTunnelBridge {
            private val open = mutableListOf<String>()

            override fun tcpTunnelOpen(localPort: Int): String = "socks_$localPort".also(open::add)

            override fun tcpTunnelClose(tunnelId: String) {
                open.remove(tunnelId)
            }

            override fun tcpTunnelList(): List<String> = open.toList()
        }

        val key = ByteArray(32) { it.toByte() }
        val plaintext = byteArrayOf(1, 2, 3, 4)
        assertContentEquals(plaintext, cipher.secretOpen(key, cipher.secretSeal(key, plaintext)))

        val id = tunnels.tcpTunnelOpen(1080)
        assertEquals(listOf("socks_1080"), tunnels.tcpTunnelList())
        tunnels.tcpTunnelClose(id)
        assertEquals(emptyList(), tunnels.tcpTunnelList())
    }
}
