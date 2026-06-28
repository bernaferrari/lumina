package com.luminaflex.ui.platform

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? =
    HostOnboardingPermissionStep(
        title = "Permissions",
        body = "Android will ask for screen capture. For remote control, enable the LuminaFlex accessibility service.",
        actionLabel = "Open Accessibility settings",
    )