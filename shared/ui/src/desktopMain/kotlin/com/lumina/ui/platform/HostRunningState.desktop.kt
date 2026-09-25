package com.lumina.ui.platform

actual fun isLocalHostRunning(): Boolean = DesktopHostLauncher.isRunning.value
