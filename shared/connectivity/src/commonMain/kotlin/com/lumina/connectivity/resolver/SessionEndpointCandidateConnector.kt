package com.lumina.connectivity.resolver

import com.lumina.domain.model.TransportType
import org.koin.core.annotation.Singleton

/**
 * Production route admission defers reachability and identity to the session handshake.
 * TCP refusals or timeouts say nothing about a QUIC endpoint. Keep every eligible
 * candidate so the native connector can try it with the same pinned certificate.
 */
@Singleton(binds = [EndpointCandidateConnector::class])
class SessionEndpointCandidateConnector : EndpointCandidateConnector {
    private val tcp by lazy { TcpEndpointCandidateConnector() }

    override suspend fun attempt(candidate: EndpointCandidate, pinnedIdentity: PinnedEndpointIdentity?): EndpointAttemptResult =
        when (candidate.transport) {
            TransportType.VNC, TransportType.RDP -> tcp.attempt(candidate, pinnedIdentity)
            else -> EndpointAttemptResult.Deferred
        }
}
