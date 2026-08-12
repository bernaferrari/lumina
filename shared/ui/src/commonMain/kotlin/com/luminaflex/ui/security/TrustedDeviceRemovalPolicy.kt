package com.luminaflex.ui.security

/** Copy policy for the security-sensitive trusted-device removal confirmation. */
internal object TrustedDeviceRemovalPolicy {
    fun message(trustedDeviceCount: Int): String = if (trustedDeviceCount <= 1) {
        "Removing the last trusted device allows any device to request a session."
    } else {
        "This device will no longer be allowed to start a session."
    }
}
