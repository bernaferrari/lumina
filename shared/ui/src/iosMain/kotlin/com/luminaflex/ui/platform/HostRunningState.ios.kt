package com.luminaflex.ui.platform

actual fun isLocalHostRunning(): Boolean = IosHostLauncher.isRunning.value
