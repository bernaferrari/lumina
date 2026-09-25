package com.lumina.connectivity.pairing

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFRelease
import platform.Security.SecCertificateCreateWithData

@OptIn(ExperimentalForeignApi::class)
internal actual object CertificateFingerprint {
    actual fun sha256Hex(value: ByteArray): String {
        val digest = ByteArray(32)
        (if (value.isEmpty()) byteArrayOf(0) else value).usePinned { input ->
            digest.usePinned { output -> CC_SHA256(input.addressOf(0), value.size.toUInt(), output.addressOf(0).reinterpret()) }
        }
        return digest.joinToString("") { it.toInt().and(0xff).toString(16).padStart(2, '0') }
    }

    actual fun isX509Der(value: ByteArray): Boolean = value.isNotEmpty() &&
        value.usePinned {
            val data = CFDataCreate(null, it.addressOf(0).reinterpret(), value.size.toLong()) ?: return@usePinned false
            try {
                val certificate = SecCertificateCreateWithData(null, data)
                if (certificate == null) {
                    false
                } else {
                    CFRelease(certificate)
                    true
                }
            } finally {
                CFRelease(data)
            }
        }
}
