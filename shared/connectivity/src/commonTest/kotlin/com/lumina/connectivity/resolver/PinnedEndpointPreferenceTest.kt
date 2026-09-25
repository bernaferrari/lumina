package com.lumina.connectivity.resolver

import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.relay.KtorRelayDeviceRegistry
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The legacy (connector-less) order must prefer a pinned or manually addressed
 * endpoint over the discovery registry cache, while unpinned hosts keep the
 * historical registry-first order.
 */
class PinnedEndpointPreferenceTest {
    @Test
    fun pinnedHostPrefersCachedPreconnectOverRegistryAddress() = runBlocking {
        val repository = PinnedPrefConfig(
            LuminaConfig().copy(
                security = LuminaConfig().security.copy(
                    pairingCertificates = mapOf("host.example" to "pinned-der"),
                ),
                connectivity = LuminaConfig().connectivity.copy(
                    preconnectHosts = listOf("Host Example@10.0.0.5:4433"),
                ),
            ),
        )
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "host.example",
                displayName = "Host Example",
                address = "192.168.1.20",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.DIRECT_P2P,
            ),
        )
        val resolver =
            DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())

        val endpoint = resolver.resolve("host.example", ConnectionProfile(id = "test", name = "Test", hostId = "host.example")).getOrThrow()

        assertEquals("10.0.0.5:4433", endpoint.hostAddress)
        assertEquals("pinned-der", endpoint.hostCertB64)
        assertEquals(ConnectivityPath.PRECONNECT, endpoint.path)
    }

    @Test
    fun unpinnedHostKeepsRegistryAddressFirst() = runBlocking {
        val repository = PinnedPrefConfig(
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(
                    tailscaleEnabled = false,
                    preconnectHosts = listOf("Host Example@10.0.0.5:4433"),
                ),
            ),
        )
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "host.example",
                displayName = "Host Example",
                address = "192.168.1.20",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.DIRECT_P2P,
            ),
        )
        val resolver =
            DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())

        val endpoint = resolver.resolve("host.example", ConnectionProfile(id = "test", name = "Test", hostId = "host.example")).getOrThrow()

        assertEquals("192.168.1.20:4433", endpoint.hostAddress)
        assertEquals(ConnectivityPath.DIRECT_P2P, endpoint.path)
    }
}

private class PinnedPrefConfig(initial: LuminaConfig) : ConfigRepository {
    private val config = MutableStateFlow(initial)
    override fun observeConfig(): Flow<LuminaConfig> = config
    override suspend fun getConfig() = config.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }
    override suspend fun loadFromYaml(yaml: String) = config.value
    override suspend fun exportToYaml() = ""
}
