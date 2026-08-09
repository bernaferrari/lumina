package com.luminaflex.ui.platform

actual fun isLocalHostRunning(): Boolean = DesktopHostLauncher.isRunning.value
