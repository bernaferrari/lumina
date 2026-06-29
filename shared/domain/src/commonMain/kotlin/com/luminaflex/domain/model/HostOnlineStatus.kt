package com.luminaflex.domain.model

/**
 * Relay-derived online status for a single host.
 *
 * The relay's `GET /v1/devices` reports every device the caller may see that has
 * a recent heartbeat (`lastSeen`); a host absent from that list is offline.
 * [lastSeenEpochMs] is null when the relay has no record for the host (not pinned
 * / first run), and the host is reported [online] = false.
 */
data class HostOnlineStatus(
    val hostId: String,
    val online: Boolean,
    val lastSeenEpochMs: Long?,
)
