package com.luminaflex.ui.platform

actual fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        HostOnboardingPermissionStep(
            title = "Screen recording permission",
            body =
            "macOS will ask to record your screen when you start sharing. " +
                "Allow it in System Settings → Privacy & Security → Screen Recording if prompted.",
        )
    } else {
        null
    }
}
