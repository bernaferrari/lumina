package com.lumina.connectivity.resolver

import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.HostRouteState
import com.lumina.connectivity.registry.PresenceSource
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.relay.KtorRelayDeviceRegistry
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.HostRouteKind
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

/**
 * A tailnet peer listing is network presence, never a verified Lumina endpoint:
 * the resolver must not turn "device is in the tailnet" into an address at the
 * default port. Only a connector probe (live verification) or an authenticated
 * reachability result may use the tailnet address.
 */
class TailnetCandidateResolutionTest {
    private suspend fun candidateRegistry(): HostRegistry = HostRegistry().apply {
        upsert(
            RegisteredHost(
                id = "tail-peer",
                displayName = "tail-peer",
                address = "100.64.0.2",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.TAILSCALE,
                routeState = HostRouteState.observed(PresenceSource.TAILNET_CANDIDATE, present = true),
            ),
        )
    }

    private fun config(tailscaleEnabled: Boolean, preferTailscaleOverLan: Boolean = true) = CandidateConfig(
        LuminaConfig().connectivity.copy(
            tailscaleEnabled = tailscaleEnabled,
            preferTailscaleOverLan = preferTailscaleOverLan,
            directP2P = true,
        ),
    )

    @Test
    fun explicitTailnetAddressesKeepTheirPortsWithoutPeerDiscovery() = runBlocking {
        val repository = config(tailscaleEnabled = true)
        val resolver = DefaultHostEndpointResolver(
            repository,
            HostRegistry(),
            KtorRelayDeviceRegistry(repository),
            TailscaleProbe(),
            WireGuardProbe(),
            SessionEndpointCandidateConnector(),
        )

        // Android has no Tailscale peer listing. The OS resolves MagicDNS at dial time.
        for ((address, expected) in listOf(
            "100.64.0.2:5443" to "100.64.0.2:5443",
            "[fd7a:115c:a1e0::1]:5444" to "[fd7a:115c:a1e0::1]:5444",
            "studio.example.ts.net" to "studio.example.ts.net:4433",
            "studio.example.ts.net:5445" to "studio.example.ts.net:5445",
            "vnc://studio.example.ts.net:15900" to "studio.example.ts.net:15900",
            "rdp://100.64.0.2:13389" to "100.64.0.2:13389",
        )) {
            val profile = ConnectionProfile(id = "t", name = "T", hostId = address)
            val endpoint = resolver.resolve(address, profile).getOrThrow()
            assertEquals(expected, endpoint.hostAddress)
            assertEquals(listOf(expected), endpoint.hostAddressCandidates)
            assertEquals(ConnectivityPath.TAILSCALE, endpoint.path)
        }
    }

    @Test
    fun manualTailnetProfileKeepsTheConfiguredAddressAndPin() = runBlocking {
        val repository = config(tailscaleEnabled = false)
        val address = "studio.example.ts.net:5443"
        repository.updateConfig {
            it.copy(
                viewer = it.viewer.copy(hostAddress = address),
                security = it.security.copy(pairingCertificates = mapOf("manual" to "pinned-der")),
            )
        }
        val profile = ConnectionProfile(id = "t", name = "T", hostId = "manual", tailscaleEnabled = true)
        for (connector in listOf(null, SessionEndpointCandidateConnector())) {
            val resolver = DefaultHostEndpointResolver(
                repository,
                HostRegistry(),
                KtorRelayDeviceRegistry(repository),
                TailscaleProbe(),
                WireGuardProbe(),
                connector,
            )
            val endpoint = resolver.resolve("manual", profile).getOrThrow()
            assertEquals(address, endpoint.hostAddress)
            assertEquals("pinned-der", endpoint.hostCertB64)
            assertEquals(ConnectivityPath.TAILSCALE, endpoint.path)
        }
    }

    @Test
    fun unverifiedCandidateIsNeverReturnedAsAnEndpoint() = runBlocking {
        // Tailscale merely enabled (not preferred): the candidate is skipped as an
        // endpoint and only the generic hostname attempt survives.
        val repository = config(tailscaleEnabled = true, preferTailscaleOverLan = false)
        val resolver =
            DefaultHostEndpointResolver(
                repository,
                candidateRegistry(),
                KtorRelayDeviceRegistry(repository),
                TailscaleProbe(),
                WireGuardProbe(),
            )

        val endpoint = resolver.resolve("tail-peer", ConnectionProfile(id = "t", name = "T", hostId = "tail-peer")).getOrThrow()

        // The generic hostname attempt survives; the candidate's tailnet IP at a
        // guessed port must never become the endpoint.
        assertEquals("tail-peer:4433", endpoint.hostAddress)
        assertTrue(endpoint.hostAddress?.startsWith("100.64.") != true, "no fabricated tailnet endpoint")
    }

    @Test
    fun requiredTailnetRouteWithoutVerificationFailsHonestly() = runBlocking {
        val repository = config(tailscaleEnabled = true)
        val resolver =
            DefaultHostEndpointResolver(
                repository,
                candidateRegistry(),
                KtorRelayDeviceRegistry(repository),
                TailscaleProbe(),
                WireGuardProbe(),
            )

        val outcome = resolver.resolve(
            "tail-peer",
            ConnectionProfile(id = "t", name = "T", hostId = "tail-peer", tailscaleEnabled = true),
        )

        val failure = assertIs<RouteResolutionException>(outcome.exceptionOrNull())
        assertEquals(RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE, failure.failure)
        assertEquals(HostRouteKind.TAILNET_UNKNOWN, failure.state.routeKind)
        return@runBlocking
    }

    @Test
    fun connectorProbeVerifiesTheCandidateBeforeUsingIt() = runBlocking {
        val repository = config(tailscaleEnabled = true)
        val attempts = mutableListOf<String>()
        val connector = EndpointCandidateConnector { candidate, _ ->
            attempts += candidate.hostAddress
            EndpointAttemptResult.Connected(identityVerified = true)
        }
        val resolver =
            DefaultHostEndpointResolver(
                repository,
                candidateRegistry(),
                KtorRelayDeviceRegistry(repository),
                TailscaleProbe(),
                WireGuardProbe(),
                connector,
            )

        val endpoint = resolver.resolve(
            "tail-peer",
            ConnectionProfile(id = "t", name = "T", hostId = "tail-peer", tailscaleEnabled = true),
        ).getOrThrow()

        assertEquals(listOf("100.64.0.2:4433"), attempts, "only the tailnet candidate is dialed for a required tailnet route")
        assertEquals("100.64.0.2:4433", endpoint.hostAddress)
        assertEquals(ConnectivityPath.TAILSCALE, endpoint.path)
    }

    @Test
    fun authenticatedReachabilityUpgradesTheCandidateIntoACachedEndpoint() = runBlocking {
        val repository = config(tailscaleEnabled = true)
        val registry = candidateRegistry()
        registry.markReachable("tail-peer", verifiedAtEpochMs = 1_700_000_000_000L, routeKind = HostRouteKind.TAILNET_DIRECT)
        val resolver =
            DefaultHostEndpointResolver(repository, registry, KtorRelayDeviceRegistry(repository), TailscaleProbe(), WireGuardProbe())

        val endpoint = resolver.resolve(
            "tail-peer",
            ConnectionProfile(id = "t", name = "T", hostId = "tail-peer", tailscaleEnabled = true),
        ).getOrThrow()

        assertEquals("100.64.0.2:4433", endpoint.hostAddress)
        assertEquals(ConnectivityPath.TAILSCALE, endpoint.path)
    }

    @Test
    fun tailnetDiagnosisAppliesOnlyToTailnetRoutedAttempts() = runBlocking {
        val tailnetCandidate = EndpointCandidate.parse(
            "100.64.0.2:4433",
            4433,
            EndpointCandidateRoute.TAILNET,
            ConnectivityPath.TAILSCALE,
        )!!
        val lanCandidate = EndpointCandidate.parse("192.168.1.4:4433", 4433, EndpointCandidateRoute.LAN, ConnectivityPath.DIRECT_P2P)!!
        val lanTailnetAddress = EndpointCandidate.parse(
            "100.107.85.3:4433",
            4433,
            EndpointCandidateRoute.LAN,
            ConnectivityPath.PRECONNECT,
        )!!

        fun attempts(vararg candidates: EndpointCandidate) = candidates.map {
            EndpointAttempt(it, EndpointAttemptResult.Failed(EndpointAttemptFailure(EndpointAttemptFailureKind.CONNECTION_TIMEOUT)))
        }

        assertTrue(tailnetRouteAttempted("omarchy", attempts(tailnetCandidate)), "a TAILNET-route candidate is a tailnet attempt")
        assertTrue(
            tailnetRouteAttempted("omarchy", attempts(lanTailnetAddress)),
            "a CGNAT address cached under another route is still a tailnet attempt",
        )
        assertTrue(tailnetRouteAttempted("omarchy.taila4f1b9.ts.net", attempts(lanCandidate)), "a *.ts.net host is a tailnet attempt")
        val tsNetHost = EndpointCandidate.parse(
            "omarchy.taila4f1b9.ts.net:4433",
            4433,
            EndpointCandidateRoute.DNS,
            ConnectivityPath.DIRECT_P2P,
        )!!
        assertTrue(
            tailnetRouteAttempted("vnc://omarchy.taila4f1b9.ts.net:5900", attempts(lanCandidate)),
            "a *.ts.net hostId with scheme/port is a tailnet attempt",
        )
        assertTrue(
            tailnetRouteAttempted("example.com", attempts(tsNetHost)),
            "a *.ts.net candidate host earns the diagnosis regardless of route",
        )
        assertTrue(!tailnetRouteAttempted("omarchy", attempts(lanCandidate)), "a plain LAN attempt earns no tailscale diagnosis")
    }
}

private class CandidateConfig(connectivity: com.lumina.domain.model.ConnectivitySettings) : ConfigRepository {
    private val config = MutableStateFlow(LuminaConfig().copy(connectivity = connectivity))

    override fun observeConfig(): Flow<LuminaConfig> = config
    override suspend fun getConfig() = config.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }

    override suspend fun loadFromYaml(yaml: String) = config.value
    override suspend fun exportToYaml() = ""
}
