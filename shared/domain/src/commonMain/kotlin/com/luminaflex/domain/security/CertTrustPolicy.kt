package com.luminaflex.domain.security

object CertTrustPolicy {
    fun fingerprintMatches(
        hostId: String,
        observedFingerprint: String,
        trustedFingerprints: Map<String, String>,
    ): Boolean {
        val expected = trustedFingerprints[hostId]?.trim()?.lowercase().orEmpty()
        if (expected.isEmpty()) return true
        return expected == observedFingerprint.trim().lowercase()
    }

    fun needsTrustPrompt(hostId: String, trustedFingerprints: Map<String, String>): Boolean =
        trustedFingerprints[hostId].isNullOrBlank()

    fun verifyOrThrow(
        hostId: String,
        observedFingerprint: String,
        trustedFingerprints: Map<String, String>,
    ) {
        if (!fingerprintMatches(hostId, observedFingerprint, trustedFingerprints)) {
            throw CertTrustException("Certificate fingerprint mismatch for $hostId")
        }
    }
}