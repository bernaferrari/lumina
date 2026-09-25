package com.lumina.ui.platform

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        HostOnboardingPermissionStep(
            title = "Screen recording permission",
            body =
            "macOS asks to allow screen recording the first time you share.",
        )
    } else {
        null
    }
}
