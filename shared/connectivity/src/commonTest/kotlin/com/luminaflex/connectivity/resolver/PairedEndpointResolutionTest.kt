package com.luminaflex.connectivity.resolver

import com.luminaflex.connectivity.registry.EndpointAvailability
import com.luminaflex.connectivity.registry.HostRegistry
import com.luminaflex.connectivity.registry.RegisteredHost
import com.luminaflex.connectivity.relay.KtorRelayDeviceRegistry
import com.luminaflex.connectivity.tailscale.TailscaleProbe
import com.luminaflex.connectivity.wireguard.WireGuardProbe
import com.luminaflex.domain.model.*
import com.luminaflex.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PairedEndpointResolutionTest {
    @Test
    fun reimportedPairingUsesNewEndpointBeforeDiscoveryCacheCatchesUp() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(initial.copy(
            security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
            connectivity = initial.connectivity.copy(
                tailscaleEnabled = false,
                preconnectHosts = listOf("cert_test@100.107.85.3:4455"),
            ),
        ))
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("cert_test", "Omarchy", "192.168.0.169", 4433, Platform.LINUX, ConnectivityPath.PRECONNECT))
        val resolver = DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())
        val endpoint = resolver.resolve("cert_test", ConnectionProfile(id = "test", name = "Test", hostId = "cert_test")).getOrThrow()
        assertEquals("100.107.85.3:4455", endpoint.hostAddress)
        assertEquals("pinned-der", endpoint.hostCertB64)
        assertEquals(ConnectivityPath.PRECONNECT, endpoint.path)
    }

    @Test
    fun disabledDirectRouteDoesNotSilentlyResolveAHostAddress() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                connectivity = initial.connectivity.copy(
                    directP2P = false,
                    relayFallback = false,
                ),
            ),
        )
        val resolver = DefaultHostEndpointResolver(
            repository,
            HostRegistry(),
            KtorRelayDeviceRegistry(repository),
            TailscaleProbe(),
            WireGuardProbe(),
        )

        val result = resolver.resolve(
            "host.example",
            ConnectionProfile(id = "test", name = "Test", hostId = "host.example"),
        )

        val error = result.exceptionOrNull()
        assertIs<RouteResolutionException>(error)
        assertEquals(RouteResolutionFailure.DIRECT_ROUTE_DISABLED, error.failure)
        assertEquals(EndpointAvailability.NONE, error.state.endpointAvailability)
        assertTrue(result.isFailure)
    }
}

private class PairingConfig(initial: LuminaConfig) : ConfigRepository {
    private val config = MutableStateFlow(initial)
    override fun observeConfig(): Flow<LuminaConfig> = config
    override suspend fun getConfig() = config.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) { config.value = transform(config.value) }
    override suspend fun loadFromYaml(yaml: String) = config.value
    override suspend fun exportToYaml() = ""
}
