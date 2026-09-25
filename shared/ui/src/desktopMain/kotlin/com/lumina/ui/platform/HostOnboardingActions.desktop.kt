package com.lumina.ui.platform

actual fun requestHostOnboarding(): Boolean {
    DesktopHostSharingUi.openOnboarding()
    return true
}
