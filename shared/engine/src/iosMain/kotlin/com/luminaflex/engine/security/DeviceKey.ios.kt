@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.engine.security

import com.luminaflex.engine.rust.IosFfiInterop
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.Foundation.NSData
import platform.Foundation.NSProcessInfo
import platform.posix.memcpy

/** iOS actual backed by a random, device-only Keychain item. */
internal actual object DeviceKey {
    private const val KEY_BYTES = 32
    private const val PBKDF2_ROUNDS = 210_000

    private val key: ByteArray by lazy {
        val data =
            IosFfiInterop.runResult("deviceSecretKey") { errorPtr ->
                LuminaFfiBridge.shared().deviceSecretKeyAndReturnError(errorPtr)
            }
        require(data.length.toInt() == KEY_BYTES) { "Keychain returned an invalid credential key" }
        data.toByteArray()
    }
    private val legacyKey: ByteArray by lazy { deriveLegacyKey() }

    actual fun get(): ByteArray = key.copyOf()

    actual fun decryptionKeys(): List<ByteArray> = listOf(get(), legacyKey.copyOf()).distinctBy { it.contentHashCode() }

    private fun NSData.toByteArray(): ByteArray = ByteArray(length.toInt()).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length)
        }
    }

    private fun deriveLegacyKey(): ByteArray = memScoped {
        val info = NSProcessInfo.processInfo
        val fingerprint =
            buildString {
                append("luminaflex.engine.device-key/v1")
                append('|').append(info.operatingSystemVersionString)
                append('|').append(info.hostName)
                append('|').append(info.processName)
            }
        val salt = "luminaflex.engine.device-key.salt.v1".encodeToByteArray()
        val derived = ByteArray(KEY_BYTES)
        salt.usePinned { saltPinned ->
            derived.usePinned { derivedPinned ->
                val status =
                    CCKeyDerivationPBKDF(
                        algorithm = kCCPBKDF2,
                        password = fingerprint,
                        passwordLen = fingerprint.length.convert(),
                        salt = saltPinned.addressOf(0).reinterpret(),
                        saltLen = salt.size.convert(),
                        prf = kCCPRFHmacAlgSHA256,
                        rounds = PBKDF2_ROUNDS.convert(),
                        derivedKey = derivedPinned.addressOf(0).reinterpret<UByteVar>(),
                        derivedKeyLen = KEY_BYTES.convert(),
                    )
                check(status == 0) { "Legacy device-key derivation failed (status=$status)" }
            }
        }
        derived
    }
}
