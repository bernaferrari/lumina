package com.luminaflex.domain.security

class UntrustedHostException(val hostId: String) :
    Exception("This device isn't on your trusted list. Add \"$hostId\" in Settings → Security.")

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