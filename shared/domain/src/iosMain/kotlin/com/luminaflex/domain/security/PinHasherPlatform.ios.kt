package com.luminaflex.domain.security

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.Security.SecRandomCopyBytes
import platform.Security.kSecRandomDefault

@OptIn(ExperimentalForeignApi::class)
internal actual object PinHasherPlatform {
    actual fun randomSalt(): ByteArray = ByteArray(16).also { salt ->
        salt.usePinned { pinned ->
            val status = SecRandomCopyBytes(kSecRandomDefault, salt.size.convert(), pinned.addressOf(0))
            check(status == 0) { "Failed to generate cryptographic salt (status=$status)" }
        }
    }

    actual fun pbkdf2Sha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
    ): ByteArray = memScoped {
        val derived = ByteArray(keyLength)
        password.usePinned { passwordPinned ->
            salt.usePinned { saltPinned ->
                derived.usePinned { derivedPinned ->
                    val status = CCKeyDerivationPBKDF(
                        algorithm = kCCPBKDF2,
                        password = passwordPinned.addressOf(0).reinterpret(),
                        passwordLen = password.size.convert(),
                        salt = saltPinned.addressOf(0).reinterpret(),
                        saltLen = salt.size.convert(),
                        prf = kCCPRFHmacAlgSHA256,
                        rounds = iterations.convert(),
                        derivedKey = derivedPinned.addressOf(0).reinterpret<UByteVar>(),
                        derivedKeyLen = keyLength.convert(),
                    )
                    check(status == 0) { "PBKDF2 derivation failed (status=$status)" }
                }
            }
        }
        derived
    }
}