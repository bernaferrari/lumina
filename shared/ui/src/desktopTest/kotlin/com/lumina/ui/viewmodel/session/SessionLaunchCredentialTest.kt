package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.VncAuthMode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionLaunchCredentialTest {
    private fun profile(host: String) = ConnectionProfile(id = host, hostId = host, name = "Office")

    @Test fun missingCredentialsGateBothProtocolsButSavedSecretsAndNoAuthSkip() = runTest {
        val vnc = profile("vnc://office:5900")
        val rdp = profile("rdp://office:3389")
        assertEquals(SessionCredentialKind.VNC, requiredSessionCredential(vnc, vnc.hostId) { null })
        assertEquals(SessionCredentialKind.RDP, requiredSessionCredential(rdp, rdp.hostId) { null })
        assertNull(requiredSessionCredential(vnc, vnc.hostId) { "saved" })
        assertNull(requiredSessionCredential(rdp, rdp.hostId) { "saved" })
        assertNull(requiredSessionCredential(vnc.copy(vncAuthMode = VncAuthMode.NONE), vnc.hostId) { null })
        assertNull(requiredSessionCredential(profile("native-host"), "native-host") { null })
    }

    @Test fun nativeAndNoAuthSessionsNeverReadUnrelatedPasswords() = runTest {
        val native = profile("cert_fixture")
        val noAuth = profile("vnc://office:5900").copy(vncAuthMode = VncAuthMode.NONE)
        for (profile in listOf(native, noAuth)) {
            assertNull(
                requiredSessionCredential(profile, profile.hostId) {
                    error("Native cipher is not available during preflight")
                },
            )
        }
    }

    @Test fun credentialPreflightReadsOnlyTheSelectedProtocol() = runTest {
        for ((host, expected) in listOf(
            "vnc://office:5900" to SessionCredentialKind.VNC,
            "rdp://office:3389" to SessionCredentialKind.RDP,
        )) {
            val profile = profile(host)
            val reads = mutableListOf<SessionCredentialKind>()
            assertNull(
                requiredSessionCredential(profile, host) { kind ->
                    reads.add(kind)
                    check(kind == expected) { "Unrelated credential reader is unavailable" }
                    "saved"
                },
            )
            assertEquals(listOf(expected), reads)
        }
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
