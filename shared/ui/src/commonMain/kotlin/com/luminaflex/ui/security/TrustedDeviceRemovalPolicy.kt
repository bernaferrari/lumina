package com.luminaflex.ui.security

/** Copy policy for the security-sensitive trusted-computer removal confirmation. */
internal object TrustedDeviceRemovalPolicy {
    fun message(trustedDeviceCount: Int): String = if (trustedDeviceCount <= 1) {
        "Removing the last trusted computer lets this app connect to any computer."
    } else {
        "This app will no longer connect to this computer automatically."
    }
}
