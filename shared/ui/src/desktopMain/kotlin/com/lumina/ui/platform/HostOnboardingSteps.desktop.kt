package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_macos_screen_recording_body
import com.lumina.ui.res.pio_screen_recording_permission

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        HostOnboardingPermissionStep(
            title = Res.string.pio_screen_recording_permission,
            body = Res.string.pio_macos_screen_recording_body,
        )
    } else {
        null
    }
}
