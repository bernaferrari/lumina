package com.luminaflex.connectivity.usecase

import com.luminaflex.domain.connectivity.HostEndpointResolver
import com.luminaflex.domain.model.AuthenticatedReachability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.HostPresenceOutcome
import com.luminaflex.domain.model.HostRouteKind
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.ResolvedEndpoint
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.usecase.NegotiateCapabilitiesUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectToHostUseCaseRelayTest {
    @Test
    fun protocolSessionsPreserveIpv6AndCustomPortsAfterResolution() = runBlocking {
        for ((scheme, transport, port) in listOf(
            Triple("vnc", TransportType.VNC, 15900),
            Triple("rdp", TransportType.RDP, 13389),
        )) {
            val config = FakeConfigRepository(LuminaConfig())
            val useCase = ConnectToHostUseCase(
                configRepository = config,
                negotiateCapabilities = NegotiateCapabilitiesUseCase(config),
                endpointResolver = FakeHostEndpointResolver(
                    ResolvedEndpoint(hostAddress = "fd7a:115c:a1e0::1", path = ConnectivityPath.DIRECT_P2P),
                ),
            )
            val session = useCase(
                profile = ConnectionProfile(
                    id = scheme,
                    name = "Computer",
                    hostId = "$scheme://[fd7a:115c:a1e0::1]:$port",
                    preferredTransport = transport,
                    vncPort = port,
                    rdpPort = port,
                ),
                hostCaps = StreamQualityProfiles.hostCapability(),
                clientCaps = StreamQualityProfiles.clientCapability(LuminaConfig().streaming),
            )
            assertEquals("$scheme://[fd7a:115c:a1e0::1]:$port", session.hostAddress)
            assertEquals(transport, session.agreed.transport)
        }
    }

    @Test
    fun relayOnlyEndpointForcesWebRtcTransport() = runBlocking {
        val config =
            LuminaConfig(
                connectivity =
                LuminaConfig().connectivity.copy(
                    relayUrl = "https://relay.example",
                ),
                viewer =
                LuminaConfig().viewer.copy(
                    relayConnectPassword = "secret",
                ),
            )
        val resolver =
            FakeHostEndpointResolver(
                ResolvedEndpoint(
                    hostAddress = null,
                    relayEndpoint = "https://relay.example/v1/signal/sess_1",
                    relaySessionId = "sess_1",
                    relayToken = "tok_abc",
                    path = ConnectivityPath.RELAY,
                ),
            )
        val useCase =
            ConnectToHostUseCase(
                configRepository = FakeConfigRepository(config),
                negotiateCapabilities = NegotiateCapabilitiesUseCase(FakeConfigRepository(config)),
                endpointResolver = resolver,
            )

        val hostCaps = StreamQualityProfiles.hostCapability().copy(transport = TransportType.QUIC)
        val clientCaps =
            StreamQualityProfiles
                .clientCapability(config.streaming)
                .copy(transport = TransportType.QUIC)

        val session =
            useCase(
                profile =
                ConnectionProfile(
                    id = "relay",
                    name = "Relay",
                    hostId = "123456789",
                ),
                hostCaps = hostCaps,
                clientCaps = clientCaps,
            )

        assertEquals(TransportType.WEBRTC, session.agreed.transport)
        assertEquals("sess_1", session.sessionId)
        assertEquals("tok_abc", session.relayToken)
        assertNull(session.hostAddress)
        assertEquals(ConnectivityPath.RELAY, session.connectionPath)
        assertEquals(HostRouteKind.PRODUCT_RELAY, session.hostPresence.routeKind)
        assertEquals(AuthenticatedReachability.UNKNOWN, session.hostPresence.authenticatedReachability)
        assertEquals(HostPresenceOutcome.UNKNOWN, session.hostPresence.outcome)
    }

    @Test
    fun directEndpointKeepsQuicTransport() = runBlocking {
        val config = LuminaConfig()
        val resolver =
            FakeHostEndpointResolver(
                ResolvedEndpoint(
                    hostAddress = "192.168.1.10:4433",
                    path = ConnectivityPath.DIRECT_P2P,
                ),
            )
        val useCase =
            ConnectToHostUseCase(
                configRepository = FakeConfigRepository(config),
                negotiateCapabilities = NegotiateCapabilitiesUseCase(FakeConfigRepository(config)),
                endpointResolver = resolver,
            )

        val hostCaps = StreamQualityProfiles.hostCapability()
        val clientCaps = StreamQualityProfiles.clientCapability(config.streaming)

        val session =
            useCase(
                profile =
                ConnectionProfile(
                    id = "lan",
                    name = "LAN",
                    hostId = "office-mac",
                ),
                hostCaps = hostCaps,
                clientCaps = clientCaps,
            )

        assertEquals(TransportType.QUIC, session.agreed.transport)
        assertEquals("192.168.1.10:4433", session.hostAddress)
        assertEquals(HostRouteKind.LAN, session.hostPresence.routeKind)
        assertEquals(HostPresenceOutcome.UNKNOWN, session.hostPresence.outcome)
    }
}

private class FakeConfigRepository(private val config: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(config)

    override fun observeConfig(): Flow<LuminaConfig> = flow

    override suspend fun getConfig(): LuminaConfig = config

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig = config

    override suspend fun exportToYaml(): String = ""
}

private class FakeHostEndpointResolver(private val endpoint: ResolvedEndpoint) : HostEndpointResolver {
    override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> = Result.success(endpoint)
}
