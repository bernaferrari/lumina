package com.lumina.ui.security

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_no_longer_connect_automatically
import com.lumina.ui.res.pio_removing_last_trusted_computer
import org.jetbrains.compose.resources.StringResource

/** Copy policy for the security-sensitive trusted-computer removal confirmation. */
internal object TrustedDeviceRemovalPolicy {
    fun message(trustedDeviceCount: Int): StringResource = if (trustedDeviceCount <= 1) {
        Res.string.pio_removing_last_trusted_computer
    } else {
        Res.string.pio_no_longer_connect_automatically
    }
}
