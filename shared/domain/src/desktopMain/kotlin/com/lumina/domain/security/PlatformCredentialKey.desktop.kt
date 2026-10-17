package com.lumina.domain.security

import java.nio.file.Path
import java.nio.file.Paths

/**
 * Desktop keeps the AES-GCM fallback for domain-only execution (tests, tools)
 * that run without the native engine. Every fallback seal is logged.
 */
internal actual object PlatformCredentialKey {
    actual val sealsWithFallback: Boolean = true

    actual fun file(): Path? = desktopCredentialKeyFile(System.getProperty("user.home"))
}

/** `~/.lumina/credential.key`; never a path relative to the working directory. */
internal fun desktopCredentialKeyFile(home: String?): Path? {
    if (home.isNullOrBlank()) return null
    val root = Paths.get(home)
    if (!root.isAbsolute) return null
    return root.resolve(".lumina").resolve("credential.key")
}
