package com.lumina.engine.security

import com.lumina.domain.security.SecretCipherBackend
import com.lumina.engine.runtime.RuntimeIdentityProvider
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drives the REAL native credential AEAD (ChaCha20-Poly1305 in
 * `liblumina_ffi`) through the production seam the desktop bridge registers in
 * its `init`: [bindSecretCipherBackend]`(this::secretSeal, this::secretOpen)`.
 * On the JVM, [SecretCipherBackend.seal]/[SecretCipherBackend.open] are the
 * exact callbacks `SecretCipher.encrypt`/`decrypt` route through (the facade
 * itself is domain-internal), so these tests prove the native half of the
 * contract: the record layout `nonce(12) || ciphertext+tag(16)`, round-trips
 * across a fresh binding (bridge reconstruction must never orphan previously
 * sealed credentials), and that a blob sealed by the domain's JVM platform
 * cipher (AES-256-GCM) is DECLINED — `null`, never a throw — which is what
 * lets the domain fall back to its platform cipher for pre-engine rows
 * (`SecretCipherBackendTest.decryptFallsBackToPlatformWhenBackendDeclines`).
 *
 * Requires `rust/target/{release,debug}/liblumina_ffi.dylib` (built by
 * ./scripts/build-rust.sh). Where the library is missing each test
 * early-returns with a note instead of failing, so the suite stays green on
 * machines without the Rust toolchain.
 */
@OptIn(ExperimentalEncodingApi::class)
class SecretCipherNativeSeamTest {
    /** The persisted record shape SecretCipher.encrypt produces: `lfc1:` + Base64(blob). */
    private val secretCipherPrefix = "lfc1:"

    private var savedSeal: ((ByteArray) -> ByteArray)? = null
    private var savedOpen: ((ByteArray) -> ByteArray?)? = null

    @BeforeTest
    fun snapshotBackend() {
        savedSeal = SecretCipherBackend.seal
        savedOpen = SecretCipherBackend.open
    }

    @AfterTest
    fun restoreBackend() {
        SecretCipherBackend.seal = savedSeal
        SecretCipherBackend.open = savedOpen
    }

    @Test
    fun nativeSealRoundTripsThroughTheDomainSeamAndAFreshBinding() {
        nativeBridgeOrNull() ?: return
        val plaintext = "vnc-p@ssw0rd!Turn/123".encodeToByteArray()
        val sealed = SecretCipherBackend.seal!!.invoke(plaintext)

        // The on-disk record SecretCipher.encrypt persists: prefix + Base64(blob).
        val record = secretCipherPrefix + Base64.encode(sealed)
        assertTrue(record.startsWith(secretCipherPrefix))
        // ChaCha20-Poly1305 record: nonce(12) || ciphertext || tag(16).
        assertEquals(12 + plaintext.size + 16, sealed.size)

        // A bridge constructed later re-binds the seam (same device key); it must
        // open what the previous binding sealed.
        RustEngineBridge(RuntimeIdentityProvider { null })
        val opened = SecretCipherBackend.open!!.invoke(Base64.decode(record.removePrefix(secretCipherPrefix)))
        assertContentEquals(plaintext, opened)

        // A fresh random nonce per record: sealing the same value twice differs.
        assertNotEquals(sealed.toList(), SecretCipherBackend.seal!!.invoke(plaintext).toList())
    }

    @Test
    fun emptyPlaintextRoundTripsThroughTheNativeSeam() {
        nativeBridgeOrNull() ?: return
        val sealed = SecretCipherBackend.seal!!.invoke(ByteArray(0))
        // Minimal well-formed record: nonce(12) + tag(16), no ciphertext bytes.
        assertEquals(28, sealed.size)
        assertContentEquals(ByteArray(0), SecretCipherBackend.open!!.invoke(sealed))
    }

    @Test
    fun jvmCipherSealedBlobIsDeclinedSoThePlatformFallbackCanOpenIt() {
        nativeBridgeOrNull() ?: return
        // The construction of SecretCipher's JVM platform fallback: AES-256-GCM
        // under its own random key, `IV(12) || ciphertext+tag(16)` — exactly what
        // a credential row sealed before the engine registered the native AEAD
        // looks like. The native open must decline it (null, never throw), which
        // is the precondition for the domain's platform fallback.
        val legacyBlob = jvmPlatformAesGcmSeal("legacy-jvm-credential".encodeToByteArray())
        assertNull(
            SecretCipherBackend.open!!.invoke(legacyBlob),
            "the native AEAD must decline a foreign-cipher blob, not throw or return garbage",
        )

        // Tampering with a native record is declined the same way.
        val tampered = SecretCipherBackend.seal!!.invoke("tamper-probe".encodeToByteArray()).copyOf()
        tampered[tampered.size - 1] = (tampered.last().toInt() xor 0x01).toByte()
        assertNull(SecretCipherBackend.open!!.invoke(tampered))
    }

    /**
     * Loads the native library exactly as desktopMain bootstraps it, constructs
     * the production bridge (whose `init` binds the seam), and touches the AEAD
     * once so a missing library skips the test instead of failing it mid-assert.
     */
    private fun nativeBridgeOrNull(): RustEngineBridge? {
        NativeLibraryLoader.ensureLoaded()
        val bridge = RustEngineBridge(RuntimeIdentityProvider { null })
        return try {
            bridge.secretSeal(DeviceKey.get(), "probe".encodeToByteArray())
            bridge
        } catch (unavailable: Throwable) {
            println(
                "note: liblumina_ffi is unavailable on this machine " +
                    "(${unavailable::class.simpleName}: ${unavailable.message}); " +
                    "skipping SecretCipherNativeSeamTest — build it with ./scripts/build-rust.sh",
            )
            null
        }
    }

    private fun jvmPlatformAesGcmSeal(plaintext: ByteArray): ByteArray {
        val random = SecureRandom()
        val key = ByteArray(32).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plaintext)
    }
}
