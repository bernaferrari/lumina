package com.lumina.ui.platform

actual fun isLocalHostRunning(): Boolean = DesktopHostLauncher.current.isRunning.value
