package com.lumina.domain.security

import java.nio.file.Path

/** Where, and whether, the JVM AES-GCM credential fallback may operate on this platform. */
internal expect object PlatformCredentialKey {
    /**
     * Whether a new credential may be sealed with the JVM AES-GCM fallback while
     * the Rust cipher is not registered. Platforms that always ship the Rust
     * cipher answer false and fail closed instead.
     */
    val sealsWithFallback: Boolean

    /** Absolute location of the fallback key, or null when the platform has none. */
    fun file(): Path?
}
