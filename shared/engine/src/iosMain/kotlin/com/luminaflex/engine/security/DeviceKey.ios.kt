@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.engine.security

import com.luminaflex.engine.rust.IosFfiInterop
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import platform.Foundation.NSData
import platform.posix.memcpy

/** iOS actual backed by a random, device-only Keychain item. */
internal actual object DeviceKey {
    private const val KEY_BYTES = 32

    private val key: ByteArray by lazy {
        val data =
            IosFfiInterop.runResult("deviceSecretKey") { errorPtr ->
                LuminaFfiBridge.shared().deviceSecretKeyAndReturnError(errorPtr)
            }
        require(data.length.toInt() == KEY_BYTES) { "Keychain returned an invalid credential key" }
        data.toByteArray()
    }
    actual fun get(): ByteArray = key.copyOf()

    private fun NSData.toByteArray(): ByteArray = ByteArray(length.toInt()).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length)
        }
    }
}
