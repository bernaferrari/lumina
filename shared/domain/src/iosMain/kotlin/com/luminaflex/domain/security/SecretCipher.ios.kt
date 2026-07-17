package com.luminaflex.domain.security

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.kCCAlgorithmAES128
import platform.CoreCrypto.kCCBlockSizeAES128
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCKeySizeAES256
import platform.CoreCrypto.kCCOptionPKCS7Padding
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.CoreFoundation.CFTypeRefVar
import platform.Foundation.NSData
import platform.Foundation.NSProcessInfo
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecRandomDefault
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * iOS actual for [SecretCipher].
 *
 * Authenticated encryption via AES-256-CBC (PKCS#7) + HMAC-SHA256 (encrypt-then-MAC).
 * The primary key is a **random 32-byte** value stored in the iOS Keychain
 * (`kSecClassGenericPassword`, this-device-only). Copying the SQLDelight DB alone
 * is insufficient without the Keychain item.
 *
 * Legacy blobs sealed with the older PBKDF2-from-process-fingerprint key still
 * decrypt so vault/config migrations can re-seal under the Keychain key.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 16
    private const val MAC_BYTES = 32
    private const val PBKDF2_ROUNDS = 210_000
    private const val KEYCHAIN_SERVICE = "com.luminaflex.secretcipher"
    private const val KEYCHAIN_ACCOUNT = "credential-key-v1"

    private val key: ByteArray by lazy { loadOrCreateKeychainKey() }
    private val legacyKey: ByteArray by lazy { deriveLegacyPbkdf2Key() }

    actual fun encrypt(plaintext: String): String {
        val backend = SecretCipherBackend.seal
        if (backend != null) {
            val sealed = runCatching { backend(plaintext.encodeToByteArray()) }.getOrNull()
            if (sealed != null) return SECRET_CIPHER_PREFIX + Base64.encode(sealed)
        }
        return sealWithKey(key, plaintext)
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val blob = runCatching { Base64.decode(ciphertext.removePrefix(SECRET_CIPHER_PREFIX)) }
            .getOrNull() ?: return null
        val backend = SecretCipherBackend.open
        if (backend != null) {
            runCatching { backend(blob) }.getOrNull()?.let { return it.decodeToString() }
        }
        platformDecrypt(blob, key)?.let { return it }
        return platformDecrypt(blob, legacyKey)
    }

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX)

    private fun sealWithKey(secret: ByteArray, plaintext: String): String {
        val iv = randomBytes(IV_BYTES)
        val ciphertext = aesCbc(secret, iv, plaintext.encodeToByteArray(), encrypt = true)
        val mac = hmacSha256(secret, iv + ciphertext)
        return SECRET_CIPHER_PREFIX + Base64.encode(iv + mac + ciphertext)
    }

    private fun platformDecrypt(blob: ByteArray, secret: ByteArray): String? = runCatching {
        if (blob.size <= IV_BYTES + MAC_BYTES) return null
        val iv = blob.copyOfRange(0, IV_BYTES)
        val mac = blob.copyOfRange(IV_BYTES, IV_BYTES + MAC_BYTES)
        val ct = blob.copyOfRange(IV_BYTES + MAC_BYTES, blob.size)
        if (!constantTimeEquals(mac, hmacSha256(secret, iv + ct))) return null
        aesCbc(secret, iv, ct, encrypt = false).decodeToString()
    }.getOrNull()

    private fun loadOrCreateKeychainKey(): ByteArray {
        readKeychainKey()?.takeIf { it.size == KEY_BYTES }?.let { return it }
        val fresh = randomBytes(KEY_BYTES)
        return if (writeKeychainKey(fresh)) fresh else deriveLegacyPbkdf2Key()
    }

    private fun readKeychainKey(): ByteArray? = memScoped {
        val query = mapOf<Any?, Any?>(
            kSecClass to kSecClassGenericPassword,
            kSecAttrService to KEYCHAIN_SERVICE,
            kSecAttrAccount to KEYCHAIN_ACCOUNT,
            kSecReturnData to true,
            kSecMatchLimit to kSecMatchLimitOne,
        )
        val result = alloc<CFTypeRefVar>()
        val status = SecItemCopyMatching(query as platform.CoreFoundation.CFDictionaryRef, result.ptr)
        if (status != errSecSuccess) return null
        val data = result.value as? NSData ?: return null
        val length = data.length.toInt()
        if (length <= 0) return null
        val out = ByteArray(length)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), data.bytes, data.length)
        }
        out
    }

    private fun writeKeychainKey(bytes: ByteArray): Boolean {
        val nsData = bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.convert())
        }
        val query = mapOf<Any?, Any?>(
            kSecClass to kSecClassGenericPassword,
            kSecAttrService to KEYCHAIN_SERVICE,
            kSecAttrAccount to KEYCHAIN_ACCOUNT,
            kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData to nsData,
        )
        val status = SecItemAdd(query as platform.CoreFoundation.CFDictionaryRef, null)
        return status == errSecSuccess
    }

    private fun deriveLegacyPbkdf2Key(): ByteArray = memScoped {
        val info = NSProcessInfo.processInfo
        val fingerprint = buildString {
            append("luminaflex-credential-key/v1")
            append('|').append(info.operatingSystemVersionString)
            append('|').append(info.hostName)
            append('|').append(info.processName)
        }
        val salt = "luminaflex.secret.salt.v1".encodeToByteArray()
        val derived = ByteArray(KEY_BYTES)
        salt.usePinned { saltPinned ->
            derived.usePinned { derivedPinned ->
                val status = CCKeyDerivationPBKDF(
                    algorithm = kCCPBKDF2,
                    password = fingerprint,
                    passwordLen = fingerprint.length.convert(),
                    salt = saltPinned.addressOf(0).reinterpret(),
                    saltLen = salt.size.convert(),
                    prf = kCCPRFHmacAlgSHA256,
                    rounds = PBKDF2_ROUNDS.convert(),
                    derivedKey = derivedPinned.addressOf(0).reinterpret<UByteVar>(),
                    derivedKeyLen = KEY_BYTES.convert(),
                )
                check(status == 0) { "Credential key derivation failed (status=$status)" }
            }
        }
        derived
    }

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { bytes ->
        bytes.usePinned { pinned ->
            val status = SecRandomCopyBytes(kSecRandomDefault, count.convert(), pinned.addressOf(0))
            check(status == 0) { "Failed to generate random bytes (status=$status)" }
        }
    }

    private fun aesCbc(key: ByteArray, iv: ByteArray, input: ByteArray, encrypt: Boolean): ByteArray = memScoped {
        val operation = if (encrypt) kCCEncrypt else kCCDecrypt
        val options = if (encrypt) kCCOptionPKCS7Padding else 0u
        val outBuffer = ByteArray(input.size + kCCBlockSizeAES128.toInt())
        val status = key.usePinned { keyPinned ->
            iv.usePinned { ivPinned ->
                input.usePinned { inPinned ->
                    outBuffer.usePinned { outPinned ->
                        CCCrypt(
                            op = operation,
                            alg = kCCAlgorithmAES128,
                            options = options,
                            key = keyPinned.addressOf(0).reinterpret<UByteVar>(),
                            keyLength = kCCKeySizeAES256.convert(),
                            iv = ivPinned.addressOf(0).reinterpret<UByteVar>(),
                            dataIn = inPinned.addressOf(0).reinterpret<UByteVar>(),
                            dataInLength = input.size.convert(),
                            dataOut = outPinned.addressOf(0).reinterpret<UByteVar>(),
                            dataOutAvailable = outBuffer.size.convert(),
                            dataOutMoved = null,
                        )
                    }
                }
            }
        }
        check(status == 0) { "AES-CBC ${if (encrypt) "encrypt" else "decrypt"} failed (status=$status)" }
        val written = if (encrypt) {
            (input.size / 16 + 1) * 16
        } else {
            val pad = outBuffer[input.size - 1].toInt() and 0xFF
            if (pad in 1..16) input.size - pad else input.size
        }
        outBuffer.copyOfRange(0, written)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = ByteArray(MAC_BYTES)
        memScoped {
            key.usePinned { keyPinned ->
                data.usePinned { dataPinned ->
                    mac.usePinned { macPinned ->
                        CCHmac(
                            algorithm = kCCHmacAlgSHA256,
                            key = keyPinned.addressOf(0).reinterpret<UByteVar>(),
                            keyLength = key.size.convert(),
                            data = dataPinned.addressOf(0).reinterpret<UByteVar>(),
                            dataLength = data.size.convert(),
                            macOut = macPinned.addressOf(0).reinterpret<UByteVar>(),
                        )
                    }
                }
            }
        }
        return mac
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}
