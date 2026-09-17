package com.luminaflex.connectivity.pairing

import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.io.ByteArrayInputStream

internal actual object CertificateFingerprint {
    actual fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { it.toInt().and(0xff).toString(16).padStart(2, '0') }

    actual fun isX509Der(value: ByteArray): Boolean = runCatching {
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(value))
        true
    }.getOrDefault(false)
}
