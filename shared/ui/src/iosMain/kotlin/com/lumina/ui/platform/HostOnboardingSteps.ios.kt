package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_ios_screen_recording_body
import com.lumina.ui.res.pio_screen_recording_permission

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? = HostOnboardingPermissionStep(
    title = Res.string.pio_screen_recording_permission,
    body = Res.string.pio_ios_screen_recording_body,
)
