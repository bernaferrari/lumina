package com.lumina.engine.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * One-time notice that saved computers must be paired again.
 *
 * [WrappedDeviceKeyStore] replaces a device key it can no longer unwrap (for example after a
 * backup restore to another phone, or a reset Keystore). Credentials sealed with the old key
 * then fail authentication and disappear from the saved list. A marker file records that this
 * happened so the explanation survives process death, and stays pending until acknowledged.
 */
class CredentialRecoveryNotice internal constructor(
    private val marker: File,
) {
    private val state = MutableStateFlow(marker.isFile)

    /** True while the user has not yet been told that saved computers need pairing again. */
    val pending: StateFlow<Boolean> = state.asStateFlow()

    internal fun record() {
        marker.parentFile?.mkdirs()
        marker.writeText("credential key replaced\n")
        state.value = true
    }

    /** The user has seen the explanation; do not show it again. */
    fun acknowledge() {
        marker.delete()
        state.value = false
    }

    companion object {
        internal const val MARKER_NAME = "credential-key.recovered"

        internal fun inDirectory(directory: File): CredentialRecoveryNotice = CredentialRecoveryNotice(File(directory, MARKER_NAME))
    }
}
