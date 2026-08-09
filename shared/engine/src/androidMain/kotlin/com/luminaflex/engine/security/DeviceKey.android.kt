package com.luminaflex.engine.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.luminaflex.engine.platform.requirePlatformContext
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/** Android key custody: random data key wrapped by a non-exportable Android Keystore key. */
internal actual object DeviceKey {
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val KEY_ALIAS = "luminaflex-credential-wrapping-key-v1"
    private const val PBKDF2_ROUNDS = 210_000

    private val key: ByteArray by lazy { loadOrCreateKey() }
    private val legacyKey: ByteArray by lazy { deriveLegacyKey() }

    actual fun get(): ByteArray = key.copyOf()

    actual fun decryptionKeys(): List<ByteArray> = listOf(get(), legacyKey.copyOf()).distinctBy { it.contentHashCode() }

    private fun loadOrCreateKey(): ByteArray {
        val file = File(requirePlatformContext().filesDir, "credential-key.enc")
        val wrappingKey = loadOrCreateWrappingKey()
        if (file.isFile) {
            val sealed = file.readBytes()
            require(sealed.size > IV_BYTES) { "Stored credential key is corrupt" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, sealed.copyOfRange(0, IV_BYTES)))
            return cipher.doFinal(sealed.copyOfRange(IV_BYTES, sealed.size)).also {
                require(it.size == KEY_BYTES) { "Stored credential key has the wrong size" }
            }
        }

        val fresh = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
        val sealed = cipher.iv + cipher.doFinal(fresh)
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeBytes(sealed)
        check(temporary.renameTo(file)) { "Unable to persist the wrapped credential key" }
        return fresh
    }

    private fun loadOrCreateWrappingKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
            }.generateKey()
    }

    private fun deriveLegacyKey(): ByteArray {
        val fingerprint =
            buildString {
                append("luminaflex.engine.device-key/v1")
                append('|').append(System.getProperty("os.name").orEmpty())
                append('|').append(System.getProperty("os.arch").orEmpty())
                append('|').append(System.getProperty("user.name").orEmpty())
                append('|').append(System.getProperty("user.home").orEmpty())
            }
        val spec =
            PBEKeySpec(
                fingerprint.toCharArray(),
                "luminaflex.engine.device-key.salt.v1".toByteArray(),
                PBKDF2_ROUNDS,
                KEY_BYTES * 8,
            )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
