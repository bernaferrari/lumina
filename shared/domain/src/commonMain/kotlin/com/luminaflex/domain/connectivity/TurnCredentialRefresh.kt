package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.IceServerConfig

/**
 * Policy for refreshing time-limited coturn TURN REST credentials before they
 * expire mid-session.
 */
object TurnCredentialRefresh {
    /** Refresh this many seconds before the credential expiry. */
    const val REFRESH_LEAD_SECS: Long = 300L

    /** Never schedule a refresh sooner than this (avoids thrash on short TTLs). */
    const val MIN_DELAY_SECS: Long = 30L

    /** Ignore absurd expiries farther than this. */
    const val MAX_DELAY_SECS: Long = 86_400L

    /**
     * Parse the earliest REST expiry from ICE server usernames shaped as
     * `{unix_expiry}:{id}`. Returns null when no REST username is present.
     */
    fun earliestExpiryEpochSec(iceServers: List<IceServerConfig>): Long? {
        var best: Long? = null
        for (server in iceServers) {
            val user = server.username?.trim().orEmpty()
            if (user.isEmpty() || ':' !in user) continue
            val exp = user.substringBefore(':').toLongOrNull() ?: continue
            if (exp <= 0L) continue
            best = best?.let { minOf(it, exp) } ?: exp
        }
        return best
    }

    /**
     * Delay in milliseconds until the next refresh should fire, or null when no
     * refresh should be scheduled.
     *
     * @param expiryEpochSec credential expiry (unix seconds)
     * @param nowEpochSec current time (unix seconds)
     */
    fun delayMsUntilRefresh(expiryEpochSec: Long, nowEpochSec: Long): Long? {
        if (expiryEpochSec <= 0L) return null
        val refreshAt = expiryEpochSec - REFRESH_LEAD_SECS
        val delaySec = (refreshAt - nowEpochSec).coerceAtLeast(MIN_DELAY_SECS)
        if (delaySec > MAX_DELAY_SECS) return null
        return delaySec * 1_000L
    }
}
