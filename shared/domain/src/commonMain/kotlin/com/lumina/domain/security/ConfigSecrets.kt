package com.lumina.domain.security

import com.lumina.domain.model.LuminaConfig

/**
 * The credential-bearing fields persisted inside the [LuminaConfig] JSON. These are
 * sealed with [SecretCipher] at the storage boundary so the on-disk config never
 * holds plaintext relay/TURN/viewer-connection secrets — only the in-memory model
 * (handed to callers via `ConfigRepository`) ever holds plaintext.
 */
private object ConfigSecretFields {
    fun seal(value: String?): String? =
        value?.takeIf { it.isNotBlank() && !SecretCipher.isSealed(it) }?.let { SecretCipher.encrypt(it) } ?: value

    /** Unseal a current ciphertext; reject nonblank unsealed values. */
    fun unseal(value: String?): String? = when {
        value == null || value.isBlank() -> value
        !SecretCipher.isSealed(value) -> null
        else -> SecretCipher.decrypt(value)
    }
}

/**
 * Returns a copy with every credential field sealed for at-rest storage. Idempotent:
 * values already carrying the cipher prefix are left untouched, so a freshly loaded
 * (and already-sealed) model round-trips safely through a write.
 */
internal fun LuminaConfig.sealedForStorage(): LuminaConfig = copy(
    connectivity =
    connectivity.copy(
        relayDevicePassword = ConfigSecretFields.seal(connectivity.relayDevicePassword),
        relayDeviceToken = ConfigSecretFields.seal(connectivity.relayDeviceToken),
        relayEnrollmentToken = ConfigSecretFields.seal(connectivity.relayEnrollmentToken),
        turnCredential = ConfigSecretFields.seal(connectivity.turnCredential),
        iceServers =
        connectivity.iceServers.map { server ->
            server.copy(credential = ConfigSecretFields.seal(server.credential))
        },
    ),
    viewer =
    viewer.copy(
        relayConnectPassword = ConfigSecretFields.seal(viewer.relayConnectPassword),
    ),
)

/**
 * Returns a copy with every credential field unsealed for in-memory use. Invalid,
 * tampered, or unsealed credential fields are discarded and must be entered again.
 */
internal fun LuminaConfig.unsealedForRuntime(): LuminaConfig = copy(
    connectivity =
    connectivity.copy(
        relayDevicePassword = ConfigSecretFields.unseal(connectivity.relayDevicePassword),
        relayDeviceToken = ConfigSecretFields.unseal(connectivity.relayDeviceToken),
        relayEnrollmentToken = ConfigSecretFields.unseal(connectivity.relayEnrollmentToken),
        turnCredential = ConfigSecretFields.unseal(connectivity.turnCredential),
        iceServers =
        connectivity.iceServers.map { server ->
            server.copy(credential = ConfigSecretFields.unseal(server.credential))
        },
    ),
    viewer =
    viewer.copy(
        relayConnectPassword = ConfigSecretFields.unseal(viewer.relayConnectPassword),
    ),
)
