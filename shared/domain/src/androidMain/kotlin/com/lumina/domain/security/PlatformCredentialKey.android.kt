package com.lumina.domain.security

import com.lumina.domain.platform.configStorageDirectory
import java.nio.file.Path

/**
 * Android always ships the Rust cipher, so new credentials never fall back to
 * JVM AES-GCM. The key location only serves reading records an older build
 * may have sealed, and lives in the app's private files directory (Android has
 * no usable `user.home`, which previously produced a working-directory path).
 */
internal actual object PlatformCredentialKey {
    actual val sealsWithFallback: Boolean = false

    actual fun file(): Path? = configStorageDirectory()?.toPath()?.resolve("credential.key")
}
