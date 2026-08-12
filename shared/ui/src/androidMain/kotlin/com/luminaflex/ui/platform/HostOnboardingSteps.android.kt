package com.luminaflex.ui.platform

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? = HostOnboardingPermissionStep(
    title = "Permissions",
    body = "Android will ask for screen capture when sharing starts.",
    actionLabel = "Open Accessibility settings",
)
