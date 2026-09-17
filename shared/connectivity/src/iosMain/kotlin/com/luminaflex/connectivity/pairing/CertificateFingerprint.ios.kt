package com.luminaflex.connectivity.pairing

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256

@OptIn(ExperimentalForeignApi::class)
internal actual object CertificateFingerprint {
    actual fun sha256Hex(value: ByteArray): String {
        val digest = ByteArray(32)
        value.usePinned { input -> digest.usePinned { output -> CC_SHA256(input.addressOf(0), value.size.toUInt(), output.addressOf(0)) } }
        return digest.joinToString("") { "%02x".format(it) }
    }
}
