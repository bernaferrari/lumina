package com.lumina.connectivity.resolver

import com.lumina.connectivity.tailscale.isTailscaleAddress
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.CancellationException
import org.koin.core.annotation.Singleton

/**
 * Production [EndpointCandidateConnector]: a conservative, bounded TCP liveness probe.
 *
 * Each attempt opens an HTTP request to the candidate purely for its connection phase —
 * [HttpTimeout] caps the TCP connect and the whole exchange — LAN/DNS candidates at
 * [CONNECT_TIMEOUT_MS]/[PROBE_TIMEOUT_MS], tailnet candidates at a more patient
 * budget — so a dead address can never stall candidate selection.
 *
 * The probe is deliberately conservative about what counts as a failure:
 *
 * - A connect timeout or an unresolvable host demotes the candidate. These are the two
 *   signals that reliably identify a stale address (a machine that left the network, a
 *   cached LAN IP from another subnet, a bogus hostname).
 * - Everything else — a completed HTTP exchange, a connection reset after establish, a
 *   non-HTTP listener that accepts the socket and drops the request — counts as live.
 *   Lumina's native endpoints speak QUIC over UDP, so an RST on the TCP port is expected
 *   for reachable hosts and must not demote them; connection-refused still proves the
 *   host's IP is up and answering.
 *
 * Pinned identity: like the pairing path, the pinned certificate is verified at the
 * session layer (the QUIC handshake feeds [com.lumina.ui.viewmodel.SessionViewModel]'s
 * `certTrustDecision`, which hard-fails on mismatch). A TCP probe cannot read a QUIC
 * certificate, so [EndpointAttemptResult.Connected.identityVerified] here asserts only
 * reachability; the identity itself stays enforced where the TLS transcript exists.
 */
@Singleton(binds = [EndpointCandidateConnector::class])
class ProbingEndpointCandidateConnector : EndpointCandidateConnector {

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

    private fun connected(): EndpointAttemptResult = EndpointAttemptResult.Connected(identityVerified = true)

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
