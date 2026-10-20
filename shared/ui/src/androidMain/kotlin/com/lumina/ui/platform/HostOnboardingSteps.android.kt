package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_android_screen_capture_body
import com.lumina.ui.res.pio_open_accessibility_settings
import com.lumina.ui.res.pio_permissions

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? = HostOnboardingPermissionStep(
    title = Res.string.pio_permissions,
    body = Res.string.pio_android_screen_capture_body,
    actionLabel = Res.string.pio_open_accessibility_settings,
)
