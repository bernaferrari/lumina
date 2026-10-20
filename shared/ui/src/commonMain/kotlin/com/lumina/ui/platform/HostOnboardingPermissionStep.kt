package com.lumina.ui.platform

import org.jetbrains.compose.resources.StringResource

data class HostOnboardingPermissionStep(val title: StringResource, val body: StringResource, val actionLabel: StringResource? = null)

expect fun hostOnboardingPermissionStep(): HostOnboardingPermissionStep?
