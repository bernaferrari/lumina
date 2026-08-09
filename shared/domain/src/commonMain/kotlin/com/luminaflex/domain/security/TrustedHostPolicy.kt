package com.luminaflex.domain.security

class UntrustedHostException(val hostId: String) :
    Exception("This device isn't on your trusted list. Add \"$hostId\" in Settings → Security.")

/**
 * Soft, host-list gate for the explicit first-run UX.
 *
 * `isAllowed` is intentionally permissive when [trustedHosts] is empty: that models the very
 * first launch where the user has not added any host yet, so the first connection is allowed.
 * This is NOT a cryptographic gate — certificate pinning ([CertTrustPolicy]) is what actually
 * protects host identity. Once at least one host is on the list, only listed hosts are allowed.
 */
object TrustedHostPolicy {
    fun isAllowed(hostId: String, trustedHosts: List<String>): Boolean {
        if (trustedHosts.isEmpty()) return true
        val normalizedHost = hostId.trim().lowercase()
        return trustedHosts.any { it.trim().lowercase() == normalizedHost }
    }

    fun verifyOrThrow(hostId: String, trustedHosts: List<String>) {
        if (!isAllowed(hostId, trustedHosts)) {
            throw UntrustedHostException(hostId)
        }
    }
}
