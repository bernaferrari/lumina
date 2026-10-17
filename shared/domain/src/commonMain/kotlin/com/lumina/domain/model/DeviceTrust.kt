package com.lumina.domain.model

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
    THEME,
    TUNNELS,
    ;

    companion object {
        /**
         * The permission for one pairing scope. Accepts the host agent's export
         * names (`view`, `input`, `clipboard`, `file_transfer`, `app_launch`,
         * `theme`, `system`, `tunnels`, `admin`) and older Kotlin enum spellings;
         * null for anything else, so an unknown scope is never silently granted.
         */
        fun fromScope(scope: String): DeviceTrustPermission? = when (scope.lowercase()) {
            "system" -> SYSTEM_ACTIONS
            "admin" -> ADMINISTRATION
            else -> entries.singleOrNull { it.name.equals(scope, ignoreCase = true) }
        }
    }
}

/**
 * Non-secret metadata for one device authorized to use a host.
 *
 * Credentials are kept behind [com.lumina.domain.repository.DeviceTrustRepository]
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
