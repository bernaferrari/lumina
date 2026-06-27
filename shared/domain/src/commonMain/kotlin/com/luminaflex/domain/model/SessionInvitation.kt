package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/**
 * Everything another Lumina install needs to connect to *this* device.
 *
 * Carried by a shareable link so a viewer can auto-fill its connect form
 * instead of typing a 9-digit device id and password by hand. Built from the
 * relay device registration ([ConnectivitySettings.relayDeviceId] /
 * [ConnectivitySettings.relayDevicePassword]) plus an optional one-time support
 * code minted by the relay's `create_support_code` endpoint.
 *
 * @param deviceId   Relay device id (9 digits).
 * @param password   Relay device password, when the host registered one.
 * @param relayUrl   Relay base URL the viewer should talk to.
 * @param supportCode Optional short-lived relay support code (one-tap connect).
 */
@Serializable
data class SessionInvitation(
    val deviceId: String,
    val password: String? = null,
    val relayUrl: String? = null,
    val supportCode: String? = null,
)
