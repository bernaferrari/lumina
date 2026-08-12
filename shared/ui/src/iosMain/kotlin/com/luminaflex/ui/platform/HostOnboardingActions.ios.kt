package com.luminaflex.ui.platform

actual fun requestHostOnboarding(): Boolean {
    IosHostSharingUi.openOnboarding()
    return true
}
