package com.luminaflex.domain.security

object CertTrustPolicy {
    /**
     * `true` only when a fingerprint is pinned for [hostId] AND it matches [observedFingerprint]
     * (case-insensitive). When nothing is pinned there is nothing to match against, so this
     * returns `false` — use [needsTrustPrompt] to detect that condition and [verifyOrThrow] as the
     * enforcing gate.
     */
    fun fingerprintMatches(
        hostId: String,
        observedFingerprint: String,
        trustedFingerprints: Map<String, String>,
    ): Boolean {
        val expected = trustedFingerprints[hostId]?.trim()?.lowercase() ?: return false
        return expected == observedFingerprint.trim().lowercase()
    }

    fun needsTrustPrompt(hostId: String, trustedFingerprints: Map<String, String>): Boolean =
        trustedFingerprints[hostId].isNullOrBlank()

    /**
     * Self-contained, fail-closed gate. Enforcement does NOT depend on a separate UI check.
     *
     * - No fingerprint pinned for [hostId] → throws [NeedsTrustPromptException] (the caller must
     *   prompt the user; an unpinned cert is never silently accepted).
     * - Pinned but mismatched → throws [CertTrustException].
     * - Exact (case-insensitive) match → returns normally.
     *
     * This prevents a tampered/downgraded host identity (e.g. an `e2ee=false` downgrade) from
     * slipping through as a silent acceptance when the policy is used as a connection gate.
     */
    fun verifyOrThrow(
        hostId: String,
        observedFingerprint: String,
        trustedFingerprints: Map<String, String>,
    ) {
        val expected = trustedFingerprints[hostId]?.trim()?.lowercase()
        if (expected.isNullOrEmpty()) {
            throw NeedsTrustPromptException(hostId, observedFingerprint)
        }
        if (expected != observedFingerprint.trim().lowercase()) {
            throw CertTrustException("Certificate fingerprint mismatch for $hostId")
        }
    }
}
