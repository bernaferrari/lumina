package com.luminaflex.engine.vnc

internal expect object VncAuth {
    fun encryptChallenge(password: String, challenge: ByteArray): ByteArray
}

internal fun reverseVncKeyByte(value: Int): Int {
    var v = value
    var result = 0
    repeat(8) {
        result = (result shl 1) or (v and 1)
        v = v shr 1
    }
    return result
}

internal fun buildVncDesKey(password: String): ByteArray {
    val key = ByteArray(8)
    for (i in 0 until 8) {
        val byte = if (i < password.length) password[i].code and 0xFF else 0
        key[i] = reverseVncKeyByte(byte).toByte()
    }
    return key
}