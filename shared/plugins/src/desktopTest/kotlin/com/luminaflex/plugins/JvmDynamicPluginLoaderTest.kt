package com.luminaflex.plugins

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val STORE_PASS = "changeit"
private const val ALIAS = "lumina"

private data class SignedJar(val bytes: ByteArray, val signerFingerprint: String)

private fun buildUnsignedJar(entries: List<Pair<String, ByteArray>>): ByteArray {
    val baos = java.io.ByteArrayOutputStream()
    val manifest = Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }
    JarOutputStream(baos, manifest).use { jos ->
        entries.forEach { (name, data) ->
            jos.putNextEntry(JarEntry(name))
            jos.write(data)
            jos.closeEntry()
        }
    }
    return baos.toByteArray()
}

private fun signerToolsAvailable(): Boolean {
    val bin = Path.of(System.getProperty("java.home"), "bin")
    return bin.resolve("keytool").toFile().exists() && bin.resolve("jarsigner").toFile().exists()
}

private fun runProcess(vararg cmd: String) {
    val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val output = proc.inputStream.readBytes().decodeToString()
    val code = proc.waitFor()
    check(code == 0) { "command failed ($code): ${cmd.joinToString(" ")}\n$output" }
}

private fun buildSignedJar(entries: List<Pair<String, ByteArray>>): SignedJar {
    val tmp =
        File(System.getProperty("java.io.tmpdir"), "luminaflex-sigtest-${System.nanoTime()}")
            .apply { mkdirs() }
    val keystore = File(tmp, "keystore.p12")
    val jarFile = File(tmp, "plugin.jar").apply { writeBytes(buildUnsignedJar(entries)) }
    val bin = Path.of(System.getProperty("java.home"), "bin")

    runProcess(
        bin.resolve("keytool").toString(),
        "-genkeypair",
        "-noprompt",
        "-keystore",
        keystore.absolutePath,
        "-storetype",
        "PKCS12",
        "-storepass",
        STORE_PASS,
        "-keypass",
        STORE_PASS,
        "-alias",
        ALIAS,
        "-dname",
        "CN=lumina-test",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "365",
    )
    runProcess(
        bin.resolve("jarsigner").toString(),
        "-keystore",
        keystore.absolutePath,
        "-storetype",
        "PKCS12",
        "-storepass",
        STORE_PASS,
        "-keypass",
        STORE_PASS,
        jarFile.absolutePath,
        ALIAS,
    )

    val bytes = jarFile.readBytes()
    val ks = KeyStore.getInstance("PKCS12")
    FileInputStream(keystore).use { ks.load(it, STORE_PASS.toCharArray()) }
    val cert = ks.getCertificate(ALIAS) as X509Certificate
    val fingerprint =
        MessageDigest
            .getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }
            .chunked(2)
            .joinToString(":")
    return SignedJar(bytes, fingerprint)
}

class JvmDynamicPluginLoaderTest {
    /** Built once per JVM; null when the JDK signing tools are unavailable. */
    private val signedFixture: SignedJar? by lazy {
        if (!signerToolsAvailable()) {
            null
        } else {
            buildSignedJar(listOf("plugin/Dummy.txt" to "hello".toByteArray()))
        }
    }

    // ---- Verifier: deny-by-default + unsigned refusal ---------------------

    @Test
    fun noAnchors_deniesByDefault() {
        val verifier = JarPluginSignatureVerifier() // empty anchors
        val jar = buildUnsignedJar(listOf("plugin/D.txt" to "x".toByteArray()))
        val result = verifier.verify(meta("no.anchors"), jar)
        assertIs<PluginSignatureResult.Untrusted>(result)
    }

    @Test
    fun unsignedJar_isRefused() {
        val verifier =
            JarPluginSignatureVerifier(
                PluginTrustAnchors(pinnedFingerprints = setOf("ab:cd:ef")),
            )
        val jar = buildUnsignedJar(listOf("plugin/D.txt" to "x".toByteArray()))
        val result = verifier.verify(meta("unsigned"), jar)
        assertIs<PluginSignatureResult.Untrusted>(result)
        assertTrue(result.reason.contains("unsigned"))
    }

    // ---- Verifier: signed + trusted accepted; signed + untrusted refused --

    @Test
    fun signedTrustedJar_isAccepted() {
        val signed = signedFixture ?: return // skip when signing tools absent
        val verifier =
            JarPluginSignatureVerifier(
                PluginTrustAnchors(pinnedFingerprints = setOf(signed.signerFingerprint)),
            )
        val result = verifier.verify(meta("signed.trusted"), signed.bytes)
        assertIs<PluginSignatureResult.Trusted>(result)
    }

    @Test
    fun signedUntrustedJar_isRefused() {
        val signed = signedFixture ?: return
        // Correct signature, wrong (unpinned) trust anchor.
        val verifier =
            JarPluginSignatureVerifier(
                PluginTrustAnchors(pinnedFingerprints = setOf("00:11:22")),
            )
        val result = verifier.verify(meta("signed.untrusted"), signed.bytes)
        assertIs<PluginSignatureResult.Untrusted>(result)
        assertTrue(result.reason.contains("trust store"))
    }

    // ---- Loader: admission gate refuses unsigned bundles -----------------

    @Test
    fun unsignedPlugin_isRefusedByLoader() {
        // Verifier with a real (non-matching) anchor so it demands a signature.
        val verifier = JarPluginSignatureVerifier(PluginTrustAnchors(pinnedFingerprints = setOf("00:11:22")))
        val loader = JvmDynamicPluginLoader(verifier)
        val jarBytes = buildUnsignedJar(listOf("plugin/D.txt" to "x".toByteArray()))
        val bundle = manifestBundle(meta("unsigned.loader"), jarBytes)
        assertFailsWith<SecurityException> {
            runBlocking { loader.load(meta("unsigned.loader"), bundle) }
        }
    }

    @Test
    fun denyAllVerifier_refusesEveryLoad() {
        val loader = JvmDynamicPluginLoader(DenyAllSignatureVerifier)
        val jarBytes = buildUnsignedJar(listOf("plugin/D.txt" to "x".toByteArray()))
        val bundle = manifestBundle(meta("denyall.loader"), jarBytes)
        assertFailsWith<SecurityException> {
            runBlocking { loader.load(meta("denyall.loader"), bundle) }
        }
    }
}
