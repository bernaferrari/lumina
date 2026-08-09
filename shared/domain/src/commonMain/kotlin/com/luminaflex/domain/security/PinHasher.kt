package com.luminaflex.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
object PinHasher {
    private const val ALGORITHM = "pbkdf2-sha256"
    private const val ITERATIONS = 210_000
    private const val KEY_BYTES = 32

    fun hash(pin: String): String {
        val normalized = normalize(pin)
        val salt = PinHasherPlatform.randomSalt()
        val derived =
            PinHasherPlatform.pbkdf2Sha256(
                password = normalized.encodeToByteArray(),
                salt = salt,
                iterations = ITERATIONS,
                keyLength = KEY_BYTES,
            )
        return "$ALGORITHM$$ITERATIONS$${encode(salt)}$${encode(derived)}"
    }

    fun verify(pin: String, storedHash: String): Boolean = runCatching {
        val normalized = normalize(pin)
        val parts = storedHash.split('$')
        require(parts.size == 4) { "Invalid PIN hash format" }
        require(parts[0] == ALGORITHM) { "Unsupported PIN hash algorithm: ${parts[0]}" }
        val iterations = parts[1].toInt()
        val salt = decode(parts[2])
        val expected = decode(parts[3])
        val actual =
            PinHasherPlatform.pbkdf2Sha256(
                password = normalized.encodeToByteArray(),
                salt = salt,
                iterations = iterations,
                keyLength = expected.size,
            )
        constantTimeEquals(actual, expected)
    }.getOrDefault(false)

    private fun normalize(pin: String): String {
        val normalized = pin.trim()
        require(normalized.length in 4..12) { "PIN must be 4–12 digits" }
        require(normalized.all { it.isDigit() }) { "PIN must contain only digits" }
        return normalized
    }

    private fun encode(bytes: ByteArray): String = Base64.encode(bytes)

    private fun decode(value: String): ByteArray = Base64.decode(value)

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}

internal expect object PinHasherPlatform {
    fun randomSalt(): ByteArray

    fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray
}
