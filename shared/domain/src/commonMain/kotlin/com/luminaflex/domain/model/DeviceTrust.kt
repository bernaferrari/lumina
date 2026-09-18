package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/** Lifecycle of one locally remembered authorization for a host. */
@Serializable
enum class DeviceTrustStatus {
    ACTIVE,
    REVOKED,
}

/** Capabilities granted to one device, independent of the host identity. */
@Serializable
enum class DeviceTrustPermission {
    VIEW,
    INPUT,
    CLIPBOARD,
    FILE_TRANSFER,
    APP_LAUNCH,
    SYSTEM_ACTIONS,
    ADMINISTRATION,
}

/**
 * Non-secret metadata for one device authorized to use a host.
 *
 * Credentials are kept behind [com.luminaflex.domain.repository.DeviceTrustRepository]
 * and encrypted before persistence; they are deliberately absent from this model.
 */
@Serializable
data class DeviceTrustRecord(
    val hostId: String,
    val deviceId: String,
    val displayName: String,
    val publicKey: String? = null,
    val permissions: Set<DeviceTrustPermission> = setOf(DeviceTrustPermission.VIEW),
    val credentialVersion: Long = 1,
    val status: DeviceTrustStatus = DeviceTrustStatus.ACTIVE,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val revokedAtEpochMs: Long? = null,
)
