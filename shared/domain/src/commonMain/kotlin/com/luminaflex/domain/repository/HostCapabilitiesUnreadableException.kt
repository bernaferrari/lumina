package com.luminaflex.domain.repository

/**
 * Raised when a host's stored `capabilities_json` cannot be decoded.
 *
 * Unreadable capabilities are treated as a connection error rather than silently reset to defaults:
 * a tampered or corrupt capability blob (which could hide an `e2ee=false` downgrade) must surface
 * explicitly instead of being masked by a fresh [com.luminaflex.domain.model.Capability].
 */
class HostCapabilitiesUnreadableException(val hostId: String, cause: Throwable) :
    Exception(
        "Stored capabilities for host \"$hostId\" are unreadable/corrupt and cannot be trusted.",
        cause,
    )
