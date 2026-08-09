package com.luminaflex.plugins

import java.io.File
import java.security.CodeSigner
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.jar.JarFile

/**
 * Pure-JVM [PluginSignatureVerifier] backed by the JDK's signed-JAR machinery.
 *
 * A bundle is [PluginSignatureResult.Trusted] only when:
 *  1. it is a valid JAR,
 *  2. every payload entry (everything outside `META-INF/`) is signed, and
 *  3. every payload entry shares at least one signer whose certificate chain
 *     is anchored in [anchors] (by pinned SHA-256 fingerprint or trusted cert).
 *
 * Any deviation — unsigned entries, tampered content, or an unknown signer —
 * yields [PluginSignatureResult.Untrusted] and the bundle is refused before it
 * is ever classloaded.
 *
 * Tamper resistance relies on [JarFile]'s built-in verification: opened with
 * `verify = true`, reading an entry's bytes validates it against the signed
 * manifest and throws `SecurityException` on mismatch, which is reported as
 * `Untrusted`. Callers MUST drain each entry's stream (as this verifier does)
 * for verification to actually run.
 */
class JarPluginSignatureVerifier(private val anchors: PluginTrustAnchors = PluginTrustAnchors()) : PluginSignatureVerifier {
    private val pinnedFingerprints: Set<String> =
        anchors.pinnedFingerprints.map(::normalizeFingerprint).toSet()

    override fun verify(metadata: PluginMetadata, jarBytes: ByteArray): PluginSignatureResult {
        if (!anchors.requiresSignature) {
            // No trust anchors configured → deny by default rather than execute untrusted code.
            return PluginSignatureResult.Untrusted("no plugin trust anchors configured")
        }

        val tempFile = writeTempJar(metadata.id, jarBytes)
        return tempFile.useAndDelete { file ->
            JarFile(file, true).use { jar ->
                verifyJar(jar)
            }
        }
    }

    private fun verifyJar(jar: JarFile): PluginSignatureResult {
        val entries =
            java.util.Collections
                .list(jar.entries())
                .filter { !it.isDirectory && !it.name.startsWith("META-INF/") }
        if (entries.isEmpty()) {
            return PluginSignatureResult.Untrusted("plugin JAR has no signed payload entries")
        }

        // Drain every payload entry so JarFile verifies it against the signed manifest.
        // A tampered entry raises SecurityException here → treated as untrusted.
        val entrySigners: List<List<CodeSigner>> =
            try {
                entries.map { entry ->
                    jar.getInputStream(entry).use { input ->
                        val buffer = ByteArray(8 * 1024)
                        while (input.read(buffer) >= 0) { }
                    }
                    entry.codeSigners?.toList().orEmpty()
                }
            } catch (e: SecurityException) {
                return PluginSignatureResult.Untrusted("signature verification failed: ${e.message}")
            }

        if (entrySigners.any { it.isEmpty() }) {
            return PluginSignatureResult.Untrusted("plugin JAR is unsigned or not fully signed")
        }

        // Identify the trusted signers present on the (first) payload entry.
        val trustedSigners = entrySigners.first().filter(::isTrustedSigner)
        if (trustedSigners.isEmpty()) {
            return PluginSignatureResult.Untrusted("plugin signer is not in the trust store")
        }

        // Require the SAME trusted signer to cover every payload entry — no
        // mixed-signed bundles where an attacker appends unsigned/other-signed code.
        val allCovered =
            entrySigners.all { signers ->
                signers.any { trustedSigners.any { ts -> sameSigner(ts, it) } }
            }
        if (!allCovered) {
            return PluginSignatureResult.Untrusted("not all JAR entries are signed by a trusted signer")
        }

        return PluginSignatureResult.Trusted
    }

    private fun isTrustedSigner(signer: CodeSigner): Boolean {
        val chain = signer.signerCertPath.certificates
        for (cert in chain) {
            if (cert !is X509Certificate) continue
            val der = cert.encoded
            if (sha256ColonHex(der) in pinnedFingerprints) return true
            if (anchors.trustedCertificates.any { trusted -> trusted.contentEquals(der) }) return true
        }
        return false
    }

    private fun writeTempJar(pluginId: String, jarBytes: ByteArray): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "luminaflex-sigverify").apply { mkdirs() }
        val file = File(dir, "$pluginId-${System.currentTimeMillis()}.jar")
        file.writeBytes(jarBytes)
        return file
    }

    companion object {
        private fun <T> File.useAndDelete(block: (File) -> T): T {
            try {
                return block(this)
            } finally {
                delete()
            }
        }

        private fun sameSigner(a: CodeSigner, b: CodeSigner): Boolean {
            val aCerts = a.signerCertPath.certificates
            val bCerts = b.signerCertPath.certificates
            if (aCerts.size != bCerts.size) return false
            return aCerts.zip(bCerts).all { (x, y) ->
                x is X509Certificate && y is X509Certificate && x.encoded.contentEquals(y.encoded)
            }
        }

        private fun sha256ColonHex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }.chunked(2).joinToString(":")
        }

        /** Normalize a fingerprint to lowercase colon-separated hex, tolerating uppercase / no separators. */
        private fun normalizeFingerprint(fp: String): String = fp
            .lowercase()
            .replace(":", "")
            .replace(" ", "")
            .chunked(2)
            .joinToString(":")
    }
}
