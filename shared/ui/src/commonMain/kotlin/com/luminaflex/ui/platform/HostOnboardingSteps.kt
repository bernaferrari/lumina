package com.luminaflex.ui.platform

data class HostOnboardingPermissionStep(
    val title: String,
    val body: String,
    val actionLabel: String? = null,
)

expect fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep?