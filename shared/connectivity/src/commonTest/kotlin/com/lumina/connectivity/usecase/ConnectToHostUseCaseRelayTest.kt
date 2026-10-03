package com.lumina.connectivity.usecase

import com.lumina.domain.connectivity.HostEndpointResolver
import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.HostPresenceOutcome
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectToHostUseCaseRelayTest {
    @Test
    fun directComputerNeverInheritsTheBundledDevelopmentCertificate() = runBlocking {
        val defaults = LuminaConfig()
        for ((configuredPath, pairedCertificate, expectedPath) in listOf(
            Triple(defaults.viewer.hostCertPath, null, null),
            Triple(defaults.viewer.hostCertPath, "paired-host-certificate", null),
            Triple("/private/office-host.der", null, "/private/office-host.der"),
        )) {
            val config = FakeConfigRepository(defaults.copy(viewer = defaults.viewer.copy(hostCertPath = configuredPath)))
            val useCase = ConnectToHostUseCase(
                configRepository = config,
                negotiateCapabilities = NegotiateCapabilitiesUseCase(config),
                endpointResolver = FakeHostEndpointResolver(
                    ResolvedEndpoint(
                        hostAddress = "100.107.85.3:4433",
                        hostCertB64 = pairedCertificate,
                        path = ConnectivityPath.DIRECT_P2P,
                    ),
                ),
            )
            val session = useCase(
                profile = ConnectionProfile(id = "office", name = "Office", hostId = "100.107.85.3:4433"),
                hostCaps = StreamQualityProfiles.hostCapability(),
                clientCaps = StreamQualityProfiles.clientCapability(defaults.streaming),
            )
            assertEquals(expectedPath, session.certPath)
            assertEquals(pairedCertificate, session.hostCertB64)
        }
    }

    @Test
    fun nativeRouteHintsReachOnlyDirectPinnedQuicSessions() = runBlocking {
        val defaults = LuminaConfig()
        val routes = listOf("192.168.0.169:4434", "100.107.85.3:4434")
        for (pin in listOf(null, "paired-certificate")) {
            val config = FakeConfigRepository(defaults)
            val useCase = ConnectToHostUseCase(
                config,
                NegotiateCapabilitiesUseCase(config),
                FakeHostEndpointResolver(
                    ResolvedEndpoint(
                        hostAddress = routes.last(),
                        hostCertB64 = pin,
                        hostAddressCandidates = routes,
                    ),
                ),
            )
            val session = useCase(
                ConnectionProfile(id = "test", name = "Test", hostId = "computer"),
                StreamQualityProfiles.hostCapability(),
                StreamQualityProfiles.clientCapability(defaults.streaming),
            )
            assertEquals(if (pin == null) emptyList() else routes, session.hostAddressCandidates)
            assertEquals(pin, session.hostCertB64)
        }
    }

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
