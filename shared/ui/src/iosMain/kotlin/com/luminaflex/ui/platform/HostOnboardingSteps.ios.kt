package com.luminaflex.ui.platform

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep =
    HostOnboardingPermissionStep(
        title = "Screen recording permission",
        body = "iOS will ask to broadcast your screen when you start sharing. Allow screen recording when prompted.",
    )