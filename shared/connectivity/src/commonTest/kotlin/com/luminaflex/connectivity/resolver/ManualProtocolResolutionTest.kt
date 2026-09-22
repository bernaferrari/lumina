package com.luminaflex.connectivity.resolver

import com.luminaflex.connectivity.registry.HostRegistry
import com.luminaflex.connectivity.relay.KtorRelayDeviceRegistry
import com.luminaflex.connectivity.tailscale.TailscaleProbe
import com.luminaflex.connectivity.vnc.connectionProfileForHost
import com.luminaflex.connectivity.wireguard.WireGuardProbe
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ManualProtocolResolutionTest {
    @Test
    fun directProtocolAddressesResolveWithoutPreviouslySavedHost() = runBlocking {
        val initial = LuminaConfig()
        val config = ProtocolConfig(initial.copy(connectivity = initial.connectivity.copy(tailscaleEnabled = false)))
        val resolver = DefaultHostEndpointResolver(config, HostRegistry(), KtorRelayDeviceRegistry(config), TailscaleProbe(), WireGuardProbe())
        for ((address, expected) in listOf(
            "vnc://studio:15900" to "studio:15900",
            "rdp://work:13389" to "work:13389",
            "rdp://[fd7a:115c:a1e0::1]:13389" to "[fd7a:115c:a1e0::1]:13389",
            "rdp://work" to "work:3389",
        )) {
            val endpoint = resolver.resolve(address, connectionProfileForHost(address)).getOrThrow()
            assertEquals(expected, endpoint.hostAddress)
        }
    }

    @Test
    fun vncUsesConfiguredDefaultButKeepsExplicitMachinePort() = runBlocking {
        val initial = LuminaConfig()
        val config = ProtocolConfig(
            initial.copy(connectivity = initial.connectivity.copy(tailscaleEnabled = false, defaultVncPort = 15900)),
        )
        val resolver = DefaultHostEndpointResolver(config, HostRegistry(), KtorRelayDeviceRegistry(config), TailscaleProbe(), WireGuardProbe())
        val profile = ConnectionProfile(id = "vnc", name = "Studio", hostId = "studio", preferredTransport = TransportType.VNC)
        assertEquals("studio:15900", resolver.resolve("studio", profile).getOrThrow().hostAddress)
        assertEquals("studio:15901", resolver.resolve("studio", profile.copy(vncPort = 15901)).getOrThrow().hostAddress)
        assertEquals("studio:5900", resolver.resolve("vnc://studio:5900", profile).getOrThrow().hostAddress)
    }

    @Test
    fun rdpProfileUsesConfiguredPortWhenHostHasNoPort() = runBlocking {
        val initial = LuminaConfig()
        val config = ProtocolConfig(initial.copy(connectivity = initial.connectivity.copy(tailscaleEnabled = false)))
        val resolver = DefaultHostEndpointResolver(config, HostRegistry(), KtorRelayDeviceRegistry(config), TailscaleProbe(), WireGuardProbe())
        val endpoint = resolver.resolve(
            "work",
            ConnectionProfile(id = "rdp", name = "Work", hostId = "work", preferredTransport = TransportType.RDP, rdpPort = 13389),
        ).getOrThrow()
        assertEquals("work:13389", endpoint.hostAddress)
    }
}

private class ProtocolConfig(initial: LuminaConfig) : ConfigRepository {
    private val config = MutableStateFlow(initial)

    override fun observeConfig() = config

    override suspend fun getConfig() = config.value

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }

    override suspend fun loadFromYaml(yaml: String) = config.value

    override suspend fun exportToYaml() = ""
}
