package com.lumina.connectivity.resolver

import com.lumina.connectivity.tailscale.isTailscaleAddress
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.CancellationException

/** Legacy bounded liveness hints for TCP-only VNC/RDP routes. Never used for native QUIC. */
internal class TcpEndpointCandidateConnector : EndpointCandidateConnector {

    /**
     * LAN/DNS addresses keep the fail-fast budget (a dead local address must
     * not stall candidate selection). Tailnet destinations pay real setup
     * cost — WireGuard handshake, sometimes a DERP relay round trip — so a
     * LAN-tuned 1.5s connect budget would falsely demote WORKING tailnet
     * peers; they get their own, more patient budget.
     */
    private val lanClient by lazy { probeClient(CONNECT_TIMEOUT_MS, PROBE_TIMEOUT_MS) }
    private val tailnetClient by lazy { probeClient(TAILNET_CONNECT_TIMEOUT_MS, TAILNET_PROBE_TIMEOUT_MS) }

    private fun probeClient(connectMs: Long, probeMs: Long): HttpClient = HttpClient {
        install(HttpTimeout) {
            connectTimeoutMillis = connectMs
            requestTimeoutMillis = probeMs
            socketTimeoutMillis = probeMs
        }
    }

    /** A tailnet destination by route OR by raw address (tailnet IPs can be cached under other routes). */
    private fun clientFor(candidate: EndpointCandidate): HttpClient =
        if (candidate.route == EndpointCandidateRoute.TAILNET || isTailscaleAddress(candidate.host)) {
            tailnetClient
        } else {
            lanClient
        }

    override suspend fun attempt(candidate: EndpointCandidate, pinnedIdentity: PinnedEndpointIdentity?): EndpointAttemptResult = try {
        probe(candidate)
        connected()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        classify(error)
    }

    /** Opens the connection; the response body is irrelevant and never read. */
    private suspend fun probe(candidate: EndpointCandidate): HttpResponse = clientFor(candidate).get("http://${candidate.hostAddress}/")

    // Liveness is not identity. Only the protocol session may authenticate the peer.
    private fun connected(): EndpointAttemptResult = EndpointAttemptResult.Connected(identityVerified = false)

    private fun classify(error: Throwable): EndpointAttemptResult = when {
        error.hasConnectTimeout() -> unreachableCandidate(EndpointAttemptFailureKind.CONNECTION_TIMEOUT, error)
        error.looksUnresolved() -> unreachableCandidate(EndpointAttemptFailureKind.DNS_UNRESOLVED, error)
        else -> connected()
    }

    private fun unreachableCandidate(kind: EndpointAttemptFailureKind, error: Throwable): EndpointAttemptResult =
        EndpointAttemptResult.Failed(
            EndpointAttemptFailure(
                kind = kind,
                detail = error.message ?: error::class.simpleName,
            ),
        )

    private fun Throwable.hasConnectTimeout(): Boolean = generateSequence(this) { it.cause }
        .any { it is ConnectTimeoutException || it.message?.contains("connect timed out", ignoreCase = true) == true }

    /** Hostname resolution failures surface differently per engine (JVM, OkHttp, Darwin). */
    private fun Throwable.looksUnresolved(): Boolean = generateSequence(this) { it.cause }.any { throwable ->
        val name = throwable::class.simpleName.orEmpty()
        val message = throwable.message.orEmpty()
        name.contains("UnknownHost", ignoreCase = true) ||
            name.contains("UnresolvedAddress", ignoreCase = true) ||
            message.contains("unknown host", ignoreCase = true) ||
            message.contains("nodename nor servname", ignoreCase = true) ||
            message.contains("failed to resolve", ignoreCase = true) ||
            message.contains("cannot find host", ignoreCase = true)
    }

    private companion object {
        /** TCP connect budget per LAN/DNS candidate; dead addresses must fail fast. */
        const val CONNECT_TIMEOUT_MS: Long = 1_500

        /** Bound for the whole probe exchange once the socket is established. */
        const val PROBE_TIMEOUT_MS: Long = 3_000

        /** Tailnet budgets: DERP-relayed paths legitimately take seconds to connect. */
        const val TAILNET_CONNECT_TIMEOUT_MS: Long = 4_000
        const val TAILNET_PROBE_TIMEOUT_MS: Long = 6_000
    }
}
