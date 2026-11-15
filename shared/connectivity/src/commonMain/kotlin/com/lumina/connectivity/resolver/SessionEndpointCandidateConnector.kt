package com.lumina.connectivity.resolver

import org.koin.core.annotation.Singleton

/**
 * Production route admission defers reachability and identity to the session handshake.
 * TCP refusals or timeouts say nothing about a QUIC endpoint. Keep every eligible
 * candidate so the native connector can try it with the same pinned certificate.
 */
@Singleton(binds = [EndpointCandidateConnector::class])
class SessionEndpointCandidateConnector : EndpointCandidateConnector {
    override suspend fun attempt(candidate: EndpointCandidate, pinnedIdentity: PinnedEndpointIdentity?): EndpointAttemptResult =
        EndpointAttemptResult.Deferred
}
