package com.lumina.ui.viewmodel

import com.lumina.ui.viewmodel.session.sunshineAddressOf
import com.lumina.ui.viewmodel.session.sunshineHostId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SunshineRouteTest {
    @Test fun typedAddressesAreAskedAboutSunshine() {
        assertEquals("100.107.85.3", plainSunshineCandidate("100.107.85.3"))
        assertEquals("omarchy.taila4f1b9.ts.net", plainSunshineCandidate(" omarchy.taila4f1b9.ts.net "))
        assertEquals("omarchy", plainSunshineCandidate("omarchy:47989"))
        assertEquals("100.107.85.3", plainSunshineCandidate("100.107.85.3:47990"), "Sunshine's web page address works too")
        assertNull(plainSunshineCandidate("192.168.1.2:5900"), "Another port means another service")
        assertNull(plainSunshineCandidate("vnc://192.168.1.2:5900"))
        assertNull(plainSunshineCandidate("cert_abc"), "Paired Lumina computers keep their own route")
        assertNull(plainSunshineCandidate(""))
    }

    @Test fun sunshineComputersKeepAStableId() {
        assertEquals("sunshine://omarchy", sunshineHostId(" omarchy "))
        assertEquals("omarchy", sunshineAddressOf("sunshine://omarchy"))
        assertNull(sunshineAddressOf("cert_abc"))
    }
}
