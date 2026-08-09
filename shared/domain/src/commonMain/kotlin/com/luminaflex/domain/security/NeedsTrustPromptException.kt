package com.luminaflex.domain.security

/**
 * Raised by [CertTrustPolicy.verifyOrThrow] when no certificate fingerprint is pinned for a host.
 *
 * The cert gate is self-contained and fail-closed: an unpinned certificate is never silently
 * accepted. Callers (e.g. the connection flow) MUST catch this and prompt the user to confirm
 * the host identity (trust-on-first-use) before proceeding — this type exists precisely so a
 * "needs prompt" condition is distinguishable from a hard [CertTrustException] mismatch.
 *
 * Extends [CertTrustException] so existing handlers that already catch cert failures fail closed
 * (no silent downgrade) even before the prompt UI is wired up.
 */
class NeedsTrustPromptException(val hostId: String, val observedFingerprint: String) :
    CertTrustException(
        "No trusted certificate fingerprint is pinned for \"$hostId\". " +
            "Confirm the host identity (observed fingerprint: $observedFingerprint) before connecting.",
    )
