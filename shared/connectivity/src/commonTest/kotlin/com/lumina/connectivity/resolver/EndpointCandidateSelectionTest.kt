package com.lumina.connectivity.resolver

import com.lumina.domain.model.ConnectivityPath
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EndpointCandidateSelectionTest {
    @Test
    fun productionKeepsAllEligibleRoutesForAuthenticatedQuicAttempts() = runBlocking {
        val candidates = listOf(
            EndpointCandidate.parse("192.0.2.10:4433", 4433, EndpointCandidateRoute.LAN)!!,
            EndpointCandidate.parse("100.64.0.2:4433", 4433, EndpointCandidateRoute.TAILNET)!!,
        )
        val identity = PinnedEndpointIdentity("computer", "pinned-der")
        val selector = EndpointCandidateSelector(SessionEndpointCandidateConnector())
        val outcome = assertIs<EndpointSelectionOutcome.Deferred>(selector.select(candidates, identity, EndpointConnectionBudget(3)))
        assertEquals(candidates.map { it.hostAddress }, outcome.asResolvedEndpoint().hostAddressCandidates)
        assertEquals("pinned-der", outcome.asResolvedEndpoint().hostCertB64)
        val tailnet = assertIs<EndpointSelectionOutcome.Deferred>(
            selector.select(candidates, identity, EndpointConnectionBudget(3), setOf(EndpointCandidateRoute.TAILNET)),
        )
        assertEquals(listOf("100.64.0.2:4433"), tailnet.asResolvedEndpoint().hostAddressCandidates)
    }

    @Test
    fun firstAddressFailureFallsBackToNextEligibleRoute() = runBlocking {
        val candidates = listOf(
            EndpointCandidate.parse("192.168.1.20:4433", 4433, EndpointCandidateRoute.LAN)!!,
            EndpointCandidate.parse("100.64.0.2:4433", 4433, EndpointCandidateRoute.TAILNET)!!,
        )
        val identity = PinnedEndpointIdentity("cert_host", "paired-der")
        val attempted = mutableListOf<String>()
        val selector = EndpointCandidateSelector { candidate, receivedIdentity ->
            attempted += candidate.hostAddress
            assertEquals(identity, receivedIdentity)
            if (candidate.route == EndpointCandidateRoute.LAN) {
                EndpointAttemptResult.Failed(
                    EndpointAttemptFailure(EndpointAttemptFailureKind.CONNECTION_REFUSED, "LAN host down"),
                )
            } else {
                EndpointAttemptResult.Connected(identityVerified = true)
            }
        }

        val outcome = selector.select(candidates, identity, EndpointConnectionBudget(maxAttempts = 2))

        val selected = assertIs<EndpointSelectionOutcome.Selected>(outcome)
        assertEquals("100.64.0.2:4433", selected.candidate.hostAddress)
        assertEquals(ConnectivityPath.TAILSCALE, selected.candidate.path)
        assertEquals(listOf("192.168.1.20:4433", "100.64.0.2:4433"), attempted)
    }

    @Test
    fun supportsIpv6DnsFamilyAndCustomPorts() {
        val candidates = endpointCandidates(
            rawAddresses = listOf("[fd7a:115c:a1e0::1]:5522", "desktop.example.test:5523"),
            defaultPort = 4433,
            route = EndpointCandidateRoute.TAILNET,
        )

        assertEquals(2, candidates.size)
        assertEquals(EndpointAddressFamily.IPV6, candidates[0].family)
        assertEquals("fd7a:115c:a1e0::1", candidates[0].host)
        assertEquals(5522, candidates[0].port)
        assertEquals("[fd7a:115c:a1e0::1]:5522", candidates[0].hostAddress)
        assertEquals(EndpointAddressFamily.HOSTNAME, candidates[1].family)
        assertEquals(5523, candidates[1].port)
        assertEquals(ConnectivityPath.TAILSCALE, candidates[1].path)
    }

    @Test
    fun stopsAtBudgetAndReportsRetryableRouteOutcome() = runBlocking {
        val candidates = endpointCandidates(
            rawAddresses = listOf("192.168.1.20", "100.64.0.2", "100.64.0.3"),
            defaultPort = 4433,
            route = EndpointCandidateRoute.LAN,
        )
        val attempted = mutableListOf<String>()
        val selector = EndpointCandidateSelector { candidate, _ ->
            attempted += candidate.hostAddress
            EndpointAttemptResult.Failed(
                EndpointAttemptFailure(EndpointAttemptFailureKind.CONNECTION_TIMEOUT),
            )
        }

        val outcome = selector.select(
            candidates = candidates,
            pinnedIdentity = null,
            budget = EndpointConnectionBudget(maxAttempts = 2),
        )

        val rejected = assertIs<EndpointSelectionOutcome.Rejected>(outcome)
        assertEquals(EndpointSelectionFailureKind.BUDGET_EXHAUSTED, rejected.failure.kind)
        assertEquals(EndpointSelectionAction.RETRY_ROUTE, rejected.failure.action)
        assertEquals(2, rejected.attempts.size)
        assertEquals(listOf("192.168.1.20:4433", "100.64.0.2:4433"), attempted)
    }

    @Test
    fun selectedAddressDoesNotReplacePinnedIdentity() = runBlocking {
        val candidate = EndpointCandidate.parse(
            rawAddress = "[fd7a:115c:a1e0::1]:5522",
            defaultPort = 4433,
            route = EndpointCandidateRoute.TAILNET,
        )!!
        val identity = PinnedEndpointIdentity("cert_host", "paired-der")
        val selector = EndpointCandidateSelector { _, receivedIdentity ->
            assertEquals(identity, receivedIdentity)
            EndpointAttemptResult.Connected(identityVerified = true)
        }

        val outcome = selector.select(listOf(candidate), identity, EndpointConnectionBudget(1))

        val selected = assertIs<EndpointSelectionOutcome.Selected>(outcome)
        val resolved = selected.asResolvedEndpoint()
        assertEquals("[fd7a:115c:a1e0::1]:5522", resolved.hostAddress)
        assertEquals("paired-der", resolved.hostCertB64)
        assertEquals(ConnectivityPath.TAILSCALE, resolved.path)
    }

    @Test
    fun classifiesAclAndRouteDenialWithoutTryingAnUneligibleRoute() = runBlocking {
        val candidates = listOf(
            EndpointCandidate.parse("192.168.1.20", 4433, EndpointCandidateRoute.LAN)!!,
            EndpointCandidate.parse("100.64.0.2", 4433, EndpointCandidateRoute.TAILNET)!!,
        )
        val attempted = mutableListOf<EndpointCandidateRoute>()
        val selector = EndpointCandidateSelector { candidate, _ ->
            attempted += candidate.route
            EndpointAttemptResult.Failed(
                EndpointAttemptFailure(
                    if (candidate.route == EndpointCandidateRoute.LAN) {
                        EndpointAttemptFailureKind.ACL_DENIED
                    } else {
                        EndpointAttemptFailureKind.ROUTE_UNAVAILABLE
                    },
                ),
            )
        }

        val outcome = selector.select(
            candidates = candidates,
            pinnedIdentity = null,
            budget = EndpointConnectionBudget(2),
            eligibleRoutes = setOf(EndpointCandidateRoute.LAN),
        )

        val rejected = assertIs<EndpointSelectionOutcome.Rejected>(outcome)
        assertEquals(EndpointSelectionFailureKind.ACL_DENIED, rejected.failure.kind)
        assertEquals(EndpointSelectionAction.CHECK_ACL_OR_FIREWALL, rejected.failure.action)
        assertEquals(listOf(EndpointCandidateRoute.LAN), attempted)
        assertTrue(rejected.attempts.all { it.candidate.route == EndpointCandidateRoute.LAN })
    }

    @Test
    fun identityMismatchIsTerminalAndCannotDowngradeToAnotherAddress() = runBlocking {
        val candidates = endpointCandidates(
            rawAddresses = listOf("192.168.1.20", "100.64.0.2"),
            defaultPort = 4433,
            route = EndpointCandidateRoute.LAN,
        )
        val attempted = mutableListOf<String>()
        val selector = EndpointCandidateSelector { candidate, _ ->
            attempted += candidate.hostAddress
            EndpointAttemptResult.Failed(
                EndpointAttemptFailure(EndpointAttemptFailureKind.IDENTITY_MISMATCH),
            )
        }

        val outcome = selector.select(
            candidates,
            PinnedEndpointIdentity("cert_host", "paired-der"),
            EndpointConnectionBudget(2),
        )

        val rejected = assertIs<EndpointSelectionOutcome.Rejected>(outcome)
        assertEquals(EndpointSelectionFailureKind.IDENTITY_MISMATCH, rejected.failure.kind)
        assertEquals(EndpointSelectionAction.VERIFY_PAIRING, rejected.failure.action)
        assertEquals(listOf("192.168.1.20:4433"), attempted)
    }
}
