package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import kotlin.test.Test
import kotlin.test.assertEquals

class TransportNegotiationTest {
    @Test
    fun autoPrefersQuicWhenHostClientDiffer() {
        val t = TransportNegotiation.pickTransport(
            TransportType.WEBRTC,
            TransportType.QUIC,
            TransportPreference.AUTO,
        )
        assertEquals(TransportType.QUIC, t)
    }

    @Test
    fun moqWinsOverQuic() {
        val t = TransportNegotiation.pickTransport(
            TransportType.QUIC,
            TransportType.MOQ,
            TransportPreference.AUTO,
        )
        assertEquals(TransportType.MOQ, t)
    }

    @Test
    fun explicitWebRtcPreference() {
        val t = TransportNegotiation.pickTransport(
            TransportType.QUIC,
            TransportType.WEBRTC,
            TransportPreference.WEBRTC,
        )
        assertEquals(TransportType.WEBRTC, t)
    }
}