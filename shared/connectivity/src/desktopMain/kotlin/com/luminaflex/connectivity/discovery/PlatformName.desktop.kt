package com.luminaflex.connectivity.discovery

internal actual fun currentPlatformName(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.contains("mac") -> "macos"
        os.contains("win") -> "windows"
        else -> "linux"
    }
}
