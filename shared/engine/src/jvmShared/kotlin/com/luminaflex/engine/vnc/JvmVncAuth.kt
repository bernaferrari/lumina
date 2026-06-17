package com.luminaflex.engine.vnc

import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.DESKeySpec

internal actual object VncAuth {
    actual fun encryptChallenge(password: String, challenge: ByteArray): ByteArray {
        require(challenge.size == 16) { "VNC challenge must be 16 bytes" }
        val key = buildVncDesKey(password)
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeyFactory.getInstance("DES").generateSecret(DESKeySpec(key)))
        return cipher.doFinal(challenge)
    }
}