package com.luminaflex.connectivity.pairing

import java.security.MessageDigest

internal actual object CertificateFingerprint {
    actual fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
}
