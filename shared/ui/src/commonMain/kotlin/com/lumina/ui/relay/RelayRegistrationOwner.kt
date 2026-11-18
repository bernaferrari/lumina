package com.lumina.ui.relay

import com.lumina.connectivity.relay.relayCredentialOrigin
import com.lumina.domain.model.ConnectivitySettings

/** Captured while starting a relay credential operation and checked again before publishing it. */
internal class RelayRegistrationOwner(private val starting: ConnectivitySettings) {
    private val origin = relayCredentialOrigin(starting.relayUrl)
    val revision: Long get() = starting.relayAuthorityRevision

    fun sameAuthority(current: ConnectivitySettings): Boolean =
        origin != null && origin == relayCredentialOrigin(current.relayUrl) &&
            revision == current.relayAuthorityRevision

    fun ownsHeartbeat(current: ConnectivitySettings): Boolean =
        sameAuthority(current) && starting.relayDeviceId == current.relayDeviceId &&
            starting.relayDeviceToken == current.relayDeviceToken

    fun ownsRegistration(current: ConnectivitySettings): Boolean =
        ownsHeartbeat(current) && starting.relayDevicePassword == current.relayDevicePassword &&
            starting.relayEnrollmentToken == current.relayEnrollmentToken
}
