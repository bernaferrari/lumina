package com.luminaflex.engine.security

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.Foundation.NSProcessInfo

/**
 * iOS actual: derives a stable 32-byte key from a device fingerprint via
 * PBKDF2-HMAC-SHA256 (CommonCrypto), the same primitive the domain fallback AEAD
 * uses on this target. Cached after first use; nothing is persisted.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual object DeviceKey {
    private const val KEY_BYTES = 32
    private const val PBKDF2_ROUNDS = 210_000

    private val key: ByteArray by lazy { derive() }

    actual fun get(): ByteArray = key

    private fun derive(): ByteArray = memScoped {
        val info = NSProcessInfo.processInfo
        val fingerprint = buildString {
            append("luminaflex.engine.device-key/v1")
            append('|').append(info.operatingSystemVersionString)
            append('|').append(info.hostName)
            append('|').append(info.processName)
        }
        val salt = "luminaflex.engine.device-key.salt.v1".encodeToByteArray()
        val derived = ByteArray(KEY_BYTES)
        salt.usePinned { saltPinned ->
            derived.usePinned { derivedPinned ->
                val status = CCKeyDerivationPBKDF(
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
                check(status == 0) { "Engine device-key derivation failed (status=$status)" }
            }
        }
        derived
    }
}
