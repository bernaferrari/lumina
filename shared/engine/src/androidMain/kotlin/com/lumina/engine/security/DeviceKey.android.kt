package com.lumina.engine.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.lumina.engine.platform.requirePlatformContext
import java.io.File
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android key custody: random data key wrapped by a non-exportable Android Keystore key. */
internal actual object DeviceKey {
    private const val IV_BYTES = 12
    private const val KEY_ALIAS = "lumina-credential-wrapping-key-v1"

    private val key: ByteArray by lazy { loadOrCreateKey() }

    actual fun get(): ByteArray = key.copyOf()

    private fun loadOrCreateKey(): ByteArray {
        val file = File(requirePlatformContext().filesDir, "credential-key.enc")
        var wrappingKey = loadOrCreateWrappingKey()
        return WrappedDeviceKeyStore(
            file = file,
            unwrap = { sealed ->
                try {
                    require(sealed.size > IV_BYTES) { "Stored credential key is corrupt" }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, sealed.copyOfRange(0, IV_BYTES)))
                    cipher.doFinal(sealed.copyOfRange(IV_BYTES, sealed.size))
                } catch (error: Exception) {
                    if (error is AEADBadTagException || error is KeyPermanentlyInvalidatedException || error is IllegalArgumentException) {
                        throw UnreadableDeviceKey(error)
                    }
                    throw error
                }
            },
            wrap = { fresh ->
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
                cipher.iv + cipher.doFinal(fresh)
            },
            onRecovery = { error ->
                if (error is KeyPermanentlyInvalidatedException) {
                    KeyStore.getInstance("AndroidKeyStore").apply {
                        load(null)
                        deleteEntry(KEY_ALIAS)
                    }
                    wrappingKey = loadOrCreateWrappingKey()
                }
                android.util.Log.w("Lumina", "Saved credentials cannot be restored on this device. Pair the computers again.")
            },
        ).loadOrCreate()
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
}
