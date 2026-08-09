package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.toTransportType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransportNegotiationTest {
    private val luminaTransports =
        listOf(
            TransportType.MOQ,
            TransportType.QUIC,
            TransportType.RELAY,
            TransportType.WEBRTC,
            TransportType.WEBTRANSPORT,
        )
    private val preferences = TransportPreference.values().toList()

    @Test
    fun sameSingleTransportReturnsIt() {
        assertEquals(
            TransportType.QUIC,
            TransportNegotiation.pickTransport(TransportType.QUIC, TransportType.QUIC, TransportPreference.AUTO),
        )
    }

    @Test
    fun disjointSingleTransportsReturnNull() {
        // Regression: the old UNION logic returned QUIC here even though host only speaks WEBRTC.
        assertNull(
            TransportNegotiation.pickTransport(TransportType.WEBRTC, TransportType.QUIC, TransportPreference.AUTO),
        )
    }

    @Test
    fun autoPrefersHigherPriorityWithinIntersection() {
        // Both peers support MOQ + QUIC; MOQ has the higher priority.
        assertEquals(
            TransportType.MOQ,
            TransportNegotiation.pickTransport(
                setOf(TransportType.QUIC, TransportType.MOQ),
                setOf(TransportType.QUIC, TransportType.MOQ),
                TransportPreference.AUTO,
            ),
        )
    }

    @Test
    fun explicitPreferenceWinsWhenMutuallySupported() {
        // Both support MOQ (higher priority) and QUIC; an explicit QUIC preference selects QUIC.
        assertEquals(
            TransportType.QUIC,
            TransportNegotiation.pickTransport(
                setOf(TransportType.MOQ, TransportType.QUIC),
                setOf(TransportType.MOQ, TransportType.QUIC),
                TransportPreference.QUIC,
            ),
        )
    }

    @Test
    fun preferenceCannotInjectUnsupportedTransport() {
        // Host + client only share QUIC; an explicit MOQ preference must NOT inject MOQ.
        assertEquals(
            TransportType.QUIC,
            TransportNegotiation.pickTransport(
                setOf(TransportType.QUIC, TransportType.WEBRTC),
                setOf(TransportType.QUIC),
                TransportPreference.MOQ,
            ),
        )
    }

    @Test
    fun preferenceOutsideIntersectionFallsBackToPriorityMember() {
        // WEBRTC preference isn't in the {QUIC, RELAY} intersection; still returns a member of it.
        assertEquals(
            TransportType.QUIC,
            TransportNegotiation.pickTransport(
                setOf(TransportType.QUIC, TransportType.RELAY),
                setOf(TransportType.QUIC, TransportType.RELAY),
                TransportPreference.WEBRTC,
            ),
        )
    }

    @Test
    fun resultIsAlwaysInIntersectionOrEmpty() {
        // Property test over every subset × subset × preference combination.
        val subsets = allSubsets(luminaTransports)
        var checked = 0
        for (host in subsets) {
            for (client in subsets) {
                for (pref in preferences) {
                    val hostSet = host.toSet()
                    val clientSet = client.toSet()
                    val intersection = hostSet intersect clientSet
                    val result = TransportNegotiation.pickTransport(hostSet, clientSet, pref)
                    if (intersection.isEmpty()) {
                        assertNull(
                            result,
                            "expected null for empty intersection (host=$hostSet client=$clientSet pref=$pref)",
                        )
                    } else {
                        val resolved =
                            assertNotNull(
                                result,
                                "expected non-null for host=$hostSet client=$clientSet pref=$pref",
                            )
                        assertTrue(
                            resolved in intersection,
                            "result $resolved not in intersection $intersection (host=$hostSet client=$clientSet pref=$pref)",
                        )
                    }
                    checked++
                }
            }
        }
        assertTrue(checked > 1_000, "property test must exercise many combos (checked=$checked)")
    }

    @Test
    fun explicitPreferenceAlwaysHonoredWhenInsideIntersection() {
        for (pref in preferences.filter { it != TransportPreference.AUTO }) {
            val wanted = pref.toTransportType()
            val host = setOf(wanted, TransportType.QUIC)
            val client = setOf(wanted, TransportType.RELAY)
            assertEquals(
                wanted,
                TransportNegotiation.pickTransport(host, client, pref),
                "preference $pref should select $wanted when both support it",
            )
        }
    }

    private fun <T> allSubsets(elements: List<T>): List<List<T>> {
        val result: MutableList<List<T>> = mutableListOf(emptyList())
        for (e in elements) {
            result += result.map { it + e }
        }
        return result
    }
}
