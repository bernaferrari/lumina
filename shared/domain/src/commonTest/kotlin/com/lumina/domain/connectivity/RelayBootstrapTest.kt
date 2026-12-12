package com.lumina.domain.connectivity

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.IceServerConfig
import com.lumina.domain.model.iceServersFromConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelayBootstrapTest {
    @Test
    fun applyTo_persistsFullIceServersList() {
        val bootstrap =
            RelayBootstrapResponse(
                relayUrl = "https://relay.example.com",
                stunUrls = listOf("stun:relay.example.com:3478"),
                turnUrl = "turn:relay.example.com:3478?transport=udp",
                turnUrls =
                listOf(
                    "turn:relay.example.com:3478?transport=udp",
                    "turn:relay.example.com:3478?transport=tcp",
                    "turns:relay.example.com:5349?transport=tcp",
                ),
                turnUsername = "1700000000:device-1",
                turnCredential = "rest-hmac-cred",
                turnCredentialMode = "rest",
                iceServers =
                listOf(
                    IceServerConfig(urls = listOf("stun:relay.example.com:3478")),
                    IceServerConfig(
                        urls =
                        listOf(
                            "turn:relay.example.com:3478?transport=udp",
                            "turn:relay.example.com:3478?transport=tcp",
                            "turns:relay.example.com:5349?transport=tcp",
                        ),
                        username = "1700000000:device-1",
                        credential = "rest-hmac-cred",
                    ),
                ),
            )
        val base =
            ConnectivitySettings(
                stunUrls = listOf("stun:stun.l.google.com:19302"),
                turnUrl = "turn:old.example:3478",
            )
        val next = bootstrap.applyTo(base)
        assertEquals("https://relay.example.com", next.relayUrl)
        assertEquals(listOf("stun:relay.example.com:3478"), next.stunUrls)
        assertEquals("turn:relay.example.com:3478?transport=udp", next.turnUrl)
        assertEquals("1700000000:device-1", next.turnUsername)
        assertEquals("rest-hmac-cred", next.turnCredential)
        assertEquals(2, next.iceServers.size)
        val fromConfig = next.iceServersFromConfig()
        assertEquals(2, fromConfig.size)
        val turn = fromConfig.first { it.urls.any { u -> u.startsWith("turn") } }
        assertTrue(turn.urls.any { it.contains("transport=tcp") })
        assertTrue(turn.urls.any { it.startsWith("turns:") })
        assertEquals("rest-hmac-cred", turn.credential)
    }

    @Test
    fun emptyAndPrivateIceAdvertisementsReplaceStaleBootstrapServers() {
        val old = ConnectivitySettings(
            stunUrls = listOf("stun:old.example"),
            turnUrl = "turn:old.example",
            iceServers = listOf(IceServerConfig(urls = listOf("stun:old.example"))),
        )
        assertTrue(ConnectivitySettings().iceServersFromConfig().isEmpty())
        assertEquals(old, RelayBootstrapResponse().applyTo(old))
        assertTrue(RelayBootstrapResponse(iceServers = emptyList()).applyTo(old).iceServersFromConfig().isEmpty())
        assertTrue(RelayBootstrapResponse(stunUrls = emptyList()).applyTo(old).iceServersFromConfig().isEmpty())
        val privateServer = IceServerConfig(urls = listOf("stun:192.168.1.2:3478"))
        val privateOnly = RelayBootstrapResponse(iceServers = listOf(privateServer)).applyTo(old)
        assertEquals(listOf(privateServer), privateOnly.iceServersFromConfig())
        assertTrue(privateOnly.stunUrls.isEmpty())
    }

    @Test
    fun iceServersFromConfig_fallsBackToSingleTurnUrl() {
        val cfg =
            ConnectivitySettings(
                stunUrls = listOf("stun:a"),
                turnUrl = "turn:b",
                turnUsername = "u",
                turnCredential = "c",
            )
        val servers = cfg.iceServersFromConfig()
        assertEquals(2, servers.size)
        assertEquals(listOf("turn:b"), servers[1].urls)
        assertEquals("u", servers[1].username)
        assertEquals("c", servers[1].credential)
    }
}
