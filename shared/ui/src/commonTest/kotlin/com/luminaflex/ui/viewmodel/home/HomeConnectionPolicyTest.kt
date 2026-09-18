package com.luminaflex.ui.viewmodel.home

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeConnectionPolicyTest {
    @Test
    fun pairedCertificateHostsUseCompanionRoute() {
        assertTrue(HomeConnectionPolicy.sessionRouteForHost("cert_omarchy") == HomeConnectionPolicy.SessionRoute.COMPANION)
    }

    @Test
    fun regularHostsKeepTheStreamingSessionDefault() {
        assertTrue(HomeConnectionPolicy.sessionRouteForHost("lan-host") == HomeConnectionPolicy.SessionRoute.STREAM)
    }

    @Test
    fun reconnectAndSavedEntryDefaultsAgreeForTheSameHost() {
        val pairedHost = "cert_omarchy"
        assertTrue(HomeConnectionPolicy.companionModeForHost(pairedHost))
        assertFalse(HomeConnectionPolicy.companionModeForHost("vnc-host"))
        assertFalse(HomeConnectionPolicy.companionModeForHost("rdp-host"))
    }
}
