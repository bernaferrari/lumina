package com.lumina.ui.platform

actual fun isLocalHostRunning(): Boolean = IosHostLauncher.isRunning.value
