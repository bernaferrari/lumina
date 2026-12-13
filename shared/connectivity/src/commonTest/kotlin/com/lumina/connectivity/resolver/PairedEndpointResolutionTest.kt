package com.lumina.connectivity.resolver

import com.lumina.connectivity.registry.EndpointAvailability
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PairedEndpointResolutionTest {
    @Test
    fun reimportedPairingUsesNewEndpointBeforeDiscoveryCacheCatchesUp() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
                connectivity = initial.connectivity.copy(
                    tailscaleEnabled = false,
                    preconnectHosts = listOf("cert_test@100.107.85.3:4455"),
                ),
            ),
        )
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("cert_test", "Omarchy", "192.168.0.169", 4433, Platform.LINUX, ConnectivityPath.PRECONNECT))
        val resolver =
            DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())
        val endpoint = resolver.resolve("cert_test", ConnectionProfile(id = "test", name = "Test", hostId = "cert_test")).getOrThrow()
        assertEquals("100.107.85.3:4455", endpoint.hostAddress)
        assertEquals("pinned-der", endpoint.hostCertB64)
        assertEquals(ConnectivityPath.PRECONNECT, endpoint.path)
    }

    @Test
    fun pairedNativeHostKeepsNearbyLanAndSavedRouteForCertificateVerifiedFallback() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
                connectivity = initial.connectivity.copy(
                    tailscaleEnabled = true,
                    preferTailscaleOverLan = false,
                    preconnectHosts = listOf("cert_test@100.107.85.3:4434"),
                ),
            ),
        )
        val registry = HostRegistry()
        registry.replaceNearbyRoutes(
            listOf(RegisteredHost("cert_test", "Omarchy", "192.168.0.169", 4434, Platform.LINUX, ConnectivityPath.MDNS)),
        )
        val resolver = DefaultHostEndpointResolver(
            repository,
            registry,
            KtorRelayDeviceRegistry(repository),
            TailscaleProbe(),
            WireGuardProbe(),
            EndpointCandidateConnector { _, _ -> error("TCP probing must not decide native QUIC routing") },
        )
        val endpoint = resolver.resolve("cert_test", ConnectionProfile(id = "test", name = "Test", hostId = "cert_test")).getOrThrow()
        assertEquals(listOf("192.168.0.169:4434", "100.107.85.3:4434"), endpoint.hostAddressCandidates)
        assertEquals("pinned-der", endpoint.hostCertB64)
        assertEquals("100.107.85.3:4434", endpoint.hostAddress)
    }

    @Test
    fun nativeRoutingHintsRespectTailnetPreferenceAndNeverMatchAnotherHostsName() = runBlocking {
        for ((preferTailnet, nearbyId) in listOf(true to "cert_test", false to "other-host")) {
            val initial = LuminaConfig()
            val repository = PairingConfig(
                initial.copy(
                    security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
                    connectivity = initial.connectivity.copy(
                        tailscaleEnabled = true,
                        preferTailscaleOverLan = preferTailnet,
                        preconnectHosts = listOf("cert_test@100.107.85.3:4434"),
                    ),
                ),
            )
            val registry = HostRegistry()
            registry.replaceNearbyRoutes(
                listOf(RegisteredHost(nearbyId, "cert_test", "192.168.0.169", 4434, Platform.LINUX, ConnectivityPath.MDNS)),
            )
            val resolver = DefaultHostEndpointResolver(
                repository,
                registry,
                KtorRelayDeviceRegistry(repository),
                TailscaleProbe(),
                WireGuardProbe(),
            )
            val endpoint = resolver.resolve("cert_test", ConnectionProfile(id = "test", name = "Test", hostId = "cert_test")).getOrThrow()
            assertEquals(emptyList(), endpoint.hostAddressCandidates)
            assertEquals("pinned-der", endpoint.hostCertB64)
        }
    }

    @Test
    fun savedTailnetRouteSurvivesLanReimportAndRespectsTailnetOnly() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
                connectivity = initial.connectivity.copy(
                    preconnectHosts = listOf("Mac@10.0.0.9:4433", "cert_test@192.168.1.3:4433", "cert_test@100.66.0.5:4455"),
                ),
            ),
        )
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("cert_test", "Mac", "192.168.1.3", 4433, Platform.MACOS, ConnectivityPath.PRECONNECT))
        val resolver = DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())
        val profile = ConnectionProfile(id = "test", name = "Mac", hostId = "cert_test")
        val automatic = resolver.resolve("cert_test", profile).getOrThrow()
        assertEquals("192.168.1.3:4433", automatic.hostAddress)
        assertEquals(listOf("100.66.0.5:4455", "192.168.1.3:4433"), automatic.hostAddressCandidates)
        val remote = resolver.resolve("cert_test", profile.copy(tailscaleEnabled = true)).getOrThrow()
        assertEquals("100.66.0.5:4455", remote.hostAddress)
        assertTrue(remote.hostAddressCandidates.isEmpty())
        assertEquals("pinned-der", remote.hostCertB64)
    }

    @Test
    fun explicitTailnetChoiceDoesNotReturnSavedLanPairing() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                security = initial.security.copy(pairingCertificates = mapOf("cert_test" to "pinned-der")),
                connectivity = initial.connectivity.copy(
                    tailscaleEnabled = false,
                    relayFallback = false,
                    preconnectHosts = listOf("cert_test@192.168.1.20:4433"),
                ),
            ),
        )
        val attemptedHosts = mutableListOf<String>()
        val resolver = DefaultHostEndpointResolver(
            repository,
            HostRegistry(),
            KtorRelayDeviceRegistry(repository),
            TailscaleProbe(),
            WireGuardProbe(),
            EndpointCandidateConnector { candidate, _ ->
                attemptedHosts += candidate.host
                EndpointAttemptResult.Connected(identityVerified = true)
            },
        )
        val result = resolver.resolve(
            "cert_test",
            ConnectionProfile(
                id = "test",
                name = "Test",
                hostId = "cert_test",
                tailscaleEnabled = true,
            ),
        )
        assertTrue(result.isFailure)
        assertEquals(emptyList(), attemptedHosts)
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

    @Test
    fun injectedCandidateConnectorFallsBackInOrderAndKeepsPinnedIdentity() = runBlocking {
        val initial = LuminaConfig()
        val repository = PairingConfig(
            initial.copy(
                security = initial.security.copy(pairingCertificates = mapOf("host.example" to "pinned-der")),
                connectivity = initial.connectivity.copy(preferTailscaleOverLan = false),
            ),
        )
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "host.example",
                displayName = "Host",
                address = "192.168.1.20",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.DIRECT_P2P,
            ),
        )
        val attempts = mutableListOf<String>()
        val connector = EndpointCandidateConnector { candidate, identity ->
            attempts += candidate.hostAddress
            assertEquals(PinnedEndpointIdentity("host.example", "pinned-der"), identity)
            if (candidate.host == "192.168.1.20") {
                EndpointAttemptResult.Failed(
                    EndpointAttemptFailure(EndpointAttemptFailureKind.CONNECTION_REFUSED),
                )
            } else {
                EndpointAttemptResult.Connected(identityVerified = true)
            }
        }
        val resolver = DefaultHostEndpointResolver(
            repository,
            registry,
            KtorRelayDeviceRegistry(repository),
            TailscaleProbe(),
            WireGuardProbe(),
            connector,
        )

        val endpoint = resolver.resolve(
            "host.example",
            ConnectionProfile(id = "test", name = "Test", hostId = "host.example"),
        ).getOrThrow()

        assertEquals(listOf("192.168.1.20:4433", "host.example:4433"), attempts)
        assertEquals("host.example:4433", endpoint.hostAddress)
        assertEquals("pinned-der", endpoint.hostCertB64)
        assertEquals(ConnectivityPath.DIRECT_P2P, endpoint.path)
    }
}

private class PairingConfig(initial: LuminaConfig) : ConfigRepository {
    private val config = MutableStateFlow(initial)
    override fun observeConfig(): Flow<LuminaConfig> = config
    override suspend fun getConfig() = config.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }
    override suspend fun loadFromYaml(yaml: String) = config.value
    override suspend fun exportToYaml() = ""
}
