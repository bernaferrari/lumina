package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.engine.sunshine.DEFAULT_SUNSHINE_PORT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Port preservation through the session's resolved endpoint: the old
 * port-stripping helper dropped every explicit port before Sunshine's probe,
 * pairing and stream request ever saw it.
 */
class SunshineEndpointTest {
    @Test fun sunshineBasePortRoundTripsIntoTheStreamRequest() {
        val endpoint = sunshineEndpoint("host:47989", sunshineAddress = false)
        assertEquals("host:47989", endpoint?.address())
        val request = buildSunshineStreamRequest(
            profile = StreamQualityProfiles.Sharp4K,
            host = endpoint!!.address(),
            identityJson = "identity",
            codec = "av1",
        )
        assertEquals("host:47989", request.host)
        assertEquals(
            com.lumina.engine.sunshine.SunshineEndpoint("host", DEFAULT_SUNSHINE_PORT).httpUrl(),
            endpoint.probeEndpoint().httpUrl(),
        )
    }

    @Test fun plainHostPassesThroughUnchanged() {
        assertEquals("omarchy.tailnet.net", sunshineEndpoint("omarchy.tailnet.net", sunshineAddress = false)?.address())
        assertEquals("host", sunshineEndpoint("host", sunshineAddress = false)?.address())
        assertNull(sunshineEndpoint("  ", sunshineAddress = false))
        assertNull(sunshineEndpoint(null, sunshineAddress = false))
    }

    @Test fun aCompanionSessionsControlPortIsNotSunshines() {
        // The Lumina control connection's port must keep being stripped: Sunshine
        // lives on its standard port there, exactly the old behavior.
        assertEquals("192.168.1.10", sunshineEndpoint("192.168.1.10:4433", sunshineAddress = false)?.address())
        assertEquals("fd7a:115c:a1e0::1", sunshineEndpoint("[fd7a:115c:a1e0::1]:5522", sunshineAddress = false)?.address())
    }

    @Test fun aSunshineAddressKeepsItsExplicitPortAsTheBasePort() {
        val custom = sunshineEndpoint("nas.lan:48000", sunshineAddress = true)
        assertEquals("nas.lan:48000", custom?.address())
        assertEquals(48000, custom?.probeEndpoint()?.port)
        val forwarded = sunshineEndpoint("192.168.1.5:47990", sunshineAddress = true)
        assertEquals("192.168.1.5:47990", forwarded?.address())
    }

    @Test fun ipv6FormsKeepWorking() {
        // Bracketed literal without a port: the host inside the brackets, like before.
        assertEquals("fd7a:115c:a1e0::1", sunshineEndpoint("[fd7a:115c:a1e0::1]", sunshineAddress = false)?.address())
        // Bare literal: passed through whole; no unambiguous port separator exists.
        assertEquals("fd7a:115c:a1e0::1", sunshineEndpoint("fd7a:115c:a1e0::1", sunshineAddress = false)?.address())
        // Bracketed literal with the base port: bracketed host:port form for call sites.
        val withPort = sunshineEndpoint("[fd7a:115c:a1e0::1]:47989", sunshineAddress = false)
        assertEquals("[fd7a:115c:a1e0::1]:47989", withPort?.address())
        assertEquals(47989, withPort?.probeEndpoint()?.port)
    }

    @Test fun derivedSunshinePortsAndSchemePrefixesBehaveAsBefore() {
        // People copy Sunshine's web/HTTPS/RTSP ports from URLs; the base port is
        // what addresses the host, so those keep collapsing to the standard default.
        assertEquals("100.107.85.3", sunshineEndpoint("100.107.85.3:47990", sunshineAddress = false)?.address())
        assertEquals("100.107.85.3", sunshineEndpoint("100.107.85.3:47984", sunshineAddress = false)?.address())
        assertEquals("host", sunshineEndpoint("https://host:48010/", sunshineAddress = false)?.address())
        assertEquals("host", sunshineEndpoint("host:", sunshineAddress = false)?.address())
    }
}
