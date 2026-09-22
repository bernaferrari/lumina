package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.VncAuthMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionLaunchCredentialTest {
    private fun profile(host: String) = ConnectionProfile(id = host, hostId = host, name = "Office")

    @Test fun missingCredentialsGateBothProtocolsButSavedSecretsAndNoAuthSkip() {
        val vnc = profile("vnc://office:5900")
        val rdp = profile("rdp://office:3389")
        assertEquals(SessionCredentialKind.VNC, requiredSessionCredential(vnc, vnc.hostId, null, null))
        assertEquals(SessionCredentialKind.RDP, requiredSessionCredential(rdp, rdp.hostId, null, null))
        assertNull(requiredSessionCredential(vnc, vnc.hostId, "saved", null))
        assertNull(requiredSessionCredential(rdp, rdp.hostId, null, "saved"))
        assertNull(requiredSessionCredential(vnc.copy(vncAuthMode = VncAuthMode.NONE), vnc.hostId, null, null))
        assertNull(requiredSessionCredential(profile("native-host"), "native-host", null, null))
    }

    @Test fun handoffPreservesSubmittedAccountAndCanOnlyBeConsumedOnce() {
        val profile = profile("rdp://office:3389").copy(rdpUsername = "person", rdpDomain = "OFFICE")
        val handoff = SessionLaunchCredential(profile, "session-only", profile.hostId)
        val consumed = handoff.consume(profile.hostId)!!
        assertEquals("person", consumed.profile.rdpUsername)
        assertEquals("OFFICE", consumed.profile.rdpDomain)
        assertEquals("session-only", consumed.password)
        assertNull(handoff.consume(profile.hostId))
    }

    @Test fun wrongHostCannotReceiveAnotherHostsSecretOrReuseTheHandoff() {
        val profile = profile("vnc://office:5900")
        val handoff = SessionLaunchCredential(profile, "session-only", profile.hostId)
        assertNull(handoff.consume("other-host"))
        assertNull(handoff.consume(profile.hostId))
    }
}
