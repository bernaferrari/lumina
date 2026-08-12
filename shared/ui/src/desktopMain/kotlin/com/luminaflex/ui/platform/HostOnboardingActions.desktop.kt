package com.luminaflex.ui.platform

actual fun requestHostOnboarding(): Boolean {
    DesktopHostSharingUi.openOnboarding()
    return true
}
