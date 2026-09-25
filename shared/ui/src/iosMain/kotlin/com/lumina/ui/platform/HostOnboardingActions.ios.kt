package com.lumina.ui.platform

actual fun requestHostOnboarding(): Boolean {
    IosHostSharingUi.openOnboarding()
    return true
}
