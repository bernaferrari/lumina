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
    fun emptyStoredFingerprintAllowsAnyObserved() {
        assertTrue(CertTrustPolicy.fingerprintMatches("host", "deadbeef", emptyMap()))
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
}