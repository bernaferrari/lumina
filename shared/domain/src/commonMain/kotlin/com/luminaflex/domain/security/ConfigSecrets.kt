package com.luminaflex.domain.security

import com.luminaflex.domain.model.LuminaConfig

/**
 * The credential-bearing fields persisted inside the [LuminaConfig] JSON. These are
 * sealed with [SecretCipher] at the storage boundary so the on-disk config never
 * holds plaintext relay/TURN/viewer-connection secrets — only the in-memory model
 * (handed to callers via `ConfigRepository`) ever holds plaintext.
 */
private object ConfigSecretFields {
    fun seal(value: String?): String? =
        value?.takeIf { it.isNotBlank() && !SecretCipher.isSealed(it) }?.let { SecretCipher.encrypt(it) } ?: value

    /** Unseal a sealed field; legacy plaintext fields are returned unchanged. */
    fun unseal(value: String?): String? = value?.let { SecretCipher.decrypt(it) ?: it }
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
 * Returns a copy with every credential field unsealed for in-memory use. Sealed
 * fields are decrypted; legacy plaintext fields (pre-sealing) pass through unchanged,
 * which is the one-shot config migration — they get sealed on the next write.
 */
internal fun LuminaConfig.unsealedForRuntime(): LuminaConfig = copy(
    connectivity =
    connectivity.copy(
        relayDevicePassword = ConfigSecretFields.unseal(connectivity.relayDevicePassword),
        relayDeviceToken = ConfigSecretFields.unseal(connectivity.relayDeviceToken),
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
