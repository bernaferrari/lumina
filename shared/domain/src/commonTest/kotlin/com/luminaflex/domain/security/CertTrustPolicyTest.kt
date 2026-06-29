package com.luminaflex.domain.security

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CertTrustPolicyTest {
    @Test
    fun needsTrustPromptWhenHostNotInMap() {
        assertTrue(CertTrustPolicy.needsTrustPrompt("office-mac", emptyMap()))
    }

    @Test
    fun noTrustPromptWhenFingerprintStored() {
        assertFalse(
            CertTrustPolicy.needsTrustPrompt(
                "office-mac",
                mapOf("office-mac" to "abc123"),
            ),
        )
    }

    @Test
    fun fingerprintMatchesIsCaseInsensitive() {
        val trusted = mapOf("host" to "AA:BB:CC")
        assertTrue(CertTrustPolicy.fingerprintMatches("host", "aa:bb:cc", trusted))
    }

    @Test
    fun unpinnedFingerprintDoesNotMatch() {
        // Fail-closed: an unpinned host never "matches" — there is nothing to match against.
        assertFalse(CertTrustPolicy.fingerprintMatches("host", "deadbeef", emptyMap()))
    }

    @Test
    fun verifyOrThrowNeedsTrustPromptWhenUnpinned() {
        // Self-contained gate: no pinned fingerprint ⇒ NeedsTrustPromptException, never silently
        // accepted. Enforcement must not depend on a separate UI check.
        assertFailsWith<NeedsTrustPromptException> {
            CertTrustPolicy.verifyOrThrow(
                hostId = "host",
                observedFingerprint = "deadbeef",
                trustedFingerprints = emptyMap(),
            )
        }
    }

    @Test
    fun verifyOrThrowAcceptsExactPinnedMatch() {
        // No exception for an exact (case-insensitive) pinned match.
        CertTrustPolicy.verifyOrThrow(
            hostId = "host",
            observedFingerprint = "aa:bb:cc",
            trustedFingerprints = mapOf("host" to "AA:BB:CC"),
        )
    }

    @Test
    fun verifyOrThrowRejectsMismatch() {
        assertFailsWith<CertTrustException> {
            CertTrustPolicy.verifyOrThrow(
                hostId = "host",
                observedFingerprint = "aaa",
                trustedFingerprints = mapOf("host" to "bbb"),
            )
        }
    }

    @Test
    fun needsTrustPromptExceptionIsACertTrustException() {
        // Existing handlers that catch CertTrustException stay fail-closed (no silent downgrade)
        // even before a dedicated prompt UI is wired up.
        assertFailsWith<CertTrustException> {
            throw NeedsTrustPromptException("host", "fp")
        }
    }
}
