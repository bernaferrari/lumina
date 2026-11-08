package com.lumina.connectivity.resolver

import com.lumina.connectivity.util.formatHostPort
import com.lumina.connectivity.util.isIpv6Literal
import com.lumina.connectivity.util.parseHostPort
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.TransportType

/** The route a candidate is eligible to use. */
enum class EndpointCandidateRoute {
    LAN,
    TAILNET,
    DNS,
}

/** The address form passed to the injectable connector. */
enum class EndpointAddressFamily {
    IPV4,
    IPV6,
    HOSTNAME,
}

/** The host identity remains independent from whichever address wins selection. */
data class PinnedEndpointIdentity(val hostId: String, val certificateB64: String?) {
    init {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(certificateB64 == null || certificateB64.isNotBlank()) {
            "certificateB64 must be null or non-blank"
        }
    }
}

/** A normalized, deterministic candidate. Network resolution and connection stay outside this type. */
data class EndpointCandidate(
    val host: String,
    val port: Int,
    val route: EndpointCandidateRoute,
    val family: EndpointAddressFamily,
    val path: ConnectivityPath,
    val transport: TransportType = TransportType.QUIC,
) {
    init {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port must be in 1..65535" }
    }

    val hostAddress: String
        get() = formatHostPort(host, port)

    companion object {
        /**
         * Parse one configured/discovered address without doing DNS. Hostnames are retained as
         * HOSTNAME candidates so the connector can resolve A/AAAA records through its own
         * injectable policy.
         */
        fun parse(
            rawAddress: String,
            defaultPort: Int,
            route: EndpointCandidateRoute,
            path: ConnectivityPath = route.defaultPath(),
        ): EndpointCandidate? {
            val parsed = parseHostPort(rawAddress, defaultPort) ?: return null
            return EndpointCandidate(
                host = parsed.host,
                port = parsed.port,
                route = route,
                family = parsed.host.toAddressFamily(),
                path = path,
            )
        }
    }
}

/**
 * Parse and de-duplicate candidates while retaining their input order. The order is the only
 * tie-breaker used by [EndpointCandidateSelector], which keeps local tests and retry behavior
 * deterministic even when candidates came from multiple discovery sources.
 */
fun endpointCandidates(
    rawAddresses: List<String>,
    defaultPort: Int,
    route: EndpointCandidateRoute,
    path: ConnectivityPath = route.defaultPath(),
): List<EndpointCandidate> = rawAddresses
    .mapNotNull { EndpointCandidate.parse(it, defaultPort, route, path) }
    .distinctBy { candidate ->
        candidate.host.lowercase() to candidate.port
    }

/** A bounded attempt budget. The connector owns each individual socket/DNS timeout. */
data class EndpointConnectionBudget(val maxAttempts: Int) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be greater than zero" }
    }
}

enum class EndpointAttemptFailureKind {
    DNS_UNRESOLVED,
    CONNECTION_TIMEOUT,
    CONNECTION_REFUSED,
    ROUTE_UNAVAILABLE,
    ACL_DENIED,
    PROTOCOL_REJECTED,
    IDENTITY_MISMATCH,
}

data class EndpointAttemptFailure(val kind: EndpointAttemptFailureKind, val detail: String? = null)

/** The network boundary is deliberately injectable; this helper never opens a socket itself. */
fun interface EndpointCandidateConnector {
    suspend fun attempt(candidate: EndpointCandidate, pinnedIdentity: PinnedEndpointIdentity?): EndpointAttemptResult
}

sealed interface EndpointAttemptResult {
    /** No reachability or identity claim. The actual session must authenticate this route. */
    data object Deferred : EndpointAttemptResult

    /** [identityVerified] must be true when a pinned identity was supplied. */
    data class Connected(val identityVerified: Boolean = true) : EndpointAttemptResult

    data class Failed(val failure: EndpointAttemptFailure) : EndpointAttemptResult
}

data class EndpointAttempt(val candidate: EndpointCandidate, val result: EndpointAttemptResult)

enum class EndpointSelectionFailureKind {
    NO_ELIGIBLE_CANDIDATES,
    BUDGET_EXHAUSTED,
    ALL_CANDIDATES_FAILED,
    ROUTE_UNAVAILABLE,
    ACL_DENIED,
    IDENTITY_MISMATCH,
    IDENTITY_NOT_VERIFIED,
}

enum class EndpointSelectionAction {
    CONFIGURE_ENDPOINT,
    RETRY_ROUTE,
    CHECK_ACL_OR_FIREWALL,
    VERIFY_PAIRING,
}

data class EndpointSelectionFailure(
    val kind: EndpointSelectionFailureKind,
    val action: EndpointSelectionAction,
    val lastAttemptFailure: EndpointAttemptFailure? = null,
)

sealed interface EndpointSelectionOutcome {
    /** Ordered route hints, never an authenticated or online claim. */
    data class Deferred(val candidates: List<EndpointCandidate>, val pinnedIdentity: PinnedEndpointIdentity?) : EndpointSelectionOutcome {
        init {
            require(candidates.isNotEmpty()) { "At least one session route is required" }
        }

        fun asResolvedEndpoint(): ResolvedEndpoint = ResolvedEndpoint(
            hostAddress = candidates.first().hostAddress,
            hostCertB64 = pinnedIdentity?.certificateB64,
            path = candidates.first().path,
            hostAddressCandidates = candidates.map { it.hostAddress },
        )
    }

    data class Selected(
        val candidate: EndpointCandidate,
        val pinnedIdentity: PinnedEndpointIdentity?,
        val attempts: List<EndpointAttempt>,
    ) : EndpointSelectionOutcome {
        /** Convert only after selection; the paired identity is not replaced by the address. */
        fun asResolvedEndpoint(): ResolvedEndpoint = ResolvedEndpoint(
            hostAddress = candidate.hostAddress,
            hostCertB64 = pinnedIdentity?.certificateB64,
            path = candidate.path,
        )
    }

    data class Rejected(val failure: EndpointSelectionFailure, val attempts: List<EndpointAttempt>) : EndpointSelectionOutcome
}

/**
 * Deterministic, bounded candidate admission. Production defers all eligible routes
 * to the authenticated session connector. A connector that verifies identity can
 * select immediately; a pinned-identity failure is always terminal.
 */
class EndpointCandidateSelector(private val connector: EndpointCandidateConnector) {
    suspend fun select(
        candidates: List<EndpointCandidate>,
        pinnedIdentity: PinnedEndpointIdentity?,
        budget: EndpointConnectionBudget,
        eligibleRoutes: Set<EndpointCandidateRoute> = EndpointCandidateRoute.entries.toSet(),
    ): EndpointSelectionOutcome {
        val eligible = candidates
            .distinctBy { it.host.lowercase() to it.port }
            .filter { it.route in eligibleRoutes }
        if (eligible.isEmpty()) {
            return EndpointSelectionOutcome.Rejected(
                failure = EndpointSelectionFailure(
                    kind = EndpointSelectionFailureKind.NO_ELIGIBLE_CANDIDATES,
                    action = EndpointSelectionAction.CONFIGURE_ENDPOINT,
                ),
                attempts = emptyList(),
            )
        }

        val attempts = buildList {
            for (candidate in eligible.take(budget.maxAttempts)) {
                val result = connector.attempt(candidate, pinnedIdentity)
                add(EndpointAttempt(candidate, result))

                when (result) {
                    EndpointAttemptResult.Deferred -> Unit
                    is EndpointAttemptResult.Connected -> {
                        if (pinnedIdentity != null && !result.identityVerified) {
                            return EndpointSelectionOutcome.Rejected(
                                failure = EndpointSelectionFailure(
                                    kind = EndpointSelectionFailureKind.IDENTITY_NOT_VERIFIED,
                                    action = EndpointSelectionAction.VERIFY_PAIRING,
                                ),
                                attempts = this,
                            )
                        }
                        return EndpointSelectionOutcome.Selected(candidate, pinnedIdentity, this)
                    }

                    is EndpointAttemptResult.Failed -> {
                        if (result.failure.kind == EndpointAttemptFailureKind.IDENTITY_MISMATCH) {
                            return EndpointSelectionOutcome.Rejected(
                                failure = EndpointSelectionFailure(
                                    kind = EndpointSelectionFailureKind.IDENTITY_MISMATCH,
                                    action = EndpointSelectionAction.VERIFY_PAIRING,
                                    lastAttemptFailure = result.failure,
                                ),
                                attempts = this,
                            )
                        }
                    }
                }
            }
        }

        val deferred = attempts.filter { it.result == EndpointAttemptResult.Deferred }.map { it.candidate }
        if (deferred.isNotEmpty()) return EndpointSelectionOutcome.Deferred(deferred, pinnedIdentity)

        val budgetExhausted = eligible.size > attempts.size
        return EndpointSelectionOutcome.Rejected(
            failure = if (budgetExhausted) {
                EndpointSelectionFailure(
                    kind = EndpointSelectionFailureKind.BUDGET_EXHAUSTED,
                    action = EndpointSelectionAction.RETRY_ROUTE,
                    lastAttemptFailure = attempts.lastFailure(),
                )
            } else {
                attempts.toFailure()
            },
            attempts = attempts,
        )
    }
}

private fun List<EndpointAttempt>.lastFailure(): EndpointAttemptFailure? = lastOrNull()?.result.let { result ->
    (result as? EndpointAttemptResult.Failed)?.failure
}

private fun List<EndpointAttempt>.toFailure(): EndpointSelectionFailure {
    val failures = mapNotNull { attempt ->
        (attempt.result as? EndpointAttemptResult.Failed)?.failure
    }
    val last = failures.lastOrNull()
    val kind = when {
        failures.isNotEmpty() && failures.all { it.kind == EndpointAttemptFailureKind.ACL_DENIED } ->
            EndpointSelectionFailureKind.ACL_DENIED
        failures.isNotEmpty() && failures.all { it.kind == EndpointAttemptFailureKind.ROUTE_UNAVAILABLE } ->
            EndpointSelectionFailureKind.ROUTE_UNAVAILABLE
        else -> EndpointSelectionFailureKind.ALL_CANDIDATES_FAILED
    }
    val action = when (kind) {
        EndpointSelectionFailureKind.ACL_DENIED -> EndpointSelectionAction.CHECK_ACL_OR_FIREWALL
        EndpointSelectionFailureKind.ROUTE_UNAVAILABLE -> EndpointSelectionAction.RETRY_ROUTE
        else -> EndpointSelectionAction.RETRY_ROUTE
    }
    return EndpointSelectionFailure(kind = kind, action = action, lastAttemptFailure = last)
}

private fun EndpointCandidateRoute.defaultPath(): ConnectivityPath = when (this) {
    EndpointCandidateRoute.LAN -> ConnectivityPath.DIRECT_P2P
    EndpointCandidateRoute.TAILNET -> ConnectivityPath.TAILSCALE
    EndpointCandidateRoute.DNS -> ConnectivityPath.DIRECT_P2P
}

private fun String.toAddressFamily(): EndpointAddressFamily = when {
    isIpv6Literal(this) -> EndpointAddressFamily.IPV6
    isIpv4Literal(this) -> EndpointAddressFamily.IPV4
    else -> EndpointAddressFamily.HOSTNAME
}

private fun isIpv4Literal(value: String): Boolean {
    val octets = value.split('.')
    return octets.size == 4 &&
        octets.all { octet ->
            octet.isNotEmpty() && octet.all { it in '0'..'9' } && octet.toIntOrNull() in 0..255
        }
}
