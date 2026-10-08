package com.lumina.engine.security

import java.nio.file.Path
import java.nio.file.Paths

/** Desktop key custody: random local key with owner-only permissions. */
internal actual object DeviceKey {
    private val key: ByteArray by lazy { loadOrCreateDesktopDeviceKey(keyPath()) }

    actual fun get(): ByteArray = key.copyOf()

    private fun keyPath(): Path {
        val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
        return Paths.get(home, ".lumina", "credential.key")
    }
}
