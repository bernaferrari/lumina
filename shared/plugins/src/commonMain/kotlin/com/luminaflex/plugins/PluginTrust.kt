@file:Suppress("unused")

package com.luminaflex.plugins

import org.koin.core.annotation.Singleton

/**
 * Outcome of verifying a dynamic plugin bundle's cryptographic signature.
 *
 * This is the single gate that decides whether a third-party JAR is allowed to
 * execute inside the host process. See [PluginSignatureVerifier].
 */
sealed interface PluginSignatureResult {
    /** Bundle is signed and the signing certificate chains to a configured trust anchor. */
    data object Trusted : PluginSignatureResult

    /** Bundle MUST be refused — unsigned, tampered, or signed by an untrusted cert. */
    data class Untrusted(val reason: String) : PluginSignatureResult
}

/**
 * Trust anchors for plugin signatures.
 *
 * A dynamic plugin is accepted only if it is signed AND its signing certificate
 * chains to one of these anchors, either by a pinned SHA-256 fingerprint or by
 * being present in [trustedCertificates]. With no anchors configured the system
 * DENIES every dynamic load by default — a host must opt into trusting specific
 * signers.
 *
 * @property pinnedFingerprints SHA-256 fingerprints of trusted signer
 *           certificates, as lowercase hex (colons optional, e.g. the form
 *           produced by `keytool -printcert`). Matching is against any
 *           certificate in the signer's chain.
 * @property trustedCertificates Trusted DER-encoded X.509 certificates. A
 *           plugin is trusted if any certificate in its signer chain is byte
 *           identical to one of these.
 */
data class PluginTrustAnchors(val pinnedFingerprints: Set<String> = emptySet(), val trustedCertificates: List<ByteArray> = emptyList()) {
    /** True when at least one anchor is configured (i.e. dynamic loads are permitted at all). */
    val requiresSignature: Boolean get() = pinnedFingerprints.isNotEmpty() || trustedCertificates.isNotEmpty()
}

/**
 * Verifies the cryptographic signature of a dynamic plugin bundle.
 *
 * SECURITY MODEL — read carefully:
 *
 * In-process classloading (e.g. JVM [java.net.URLClassLoader]) is **not** a
 * security sandbox. Once a plugin's bytecode runs in the host process it has
 * the host's full privileges; a `SecurityManager` cannot be relied on
 * (deprecated for removal). The only meaningful in-process control is over
 * *which* code is allowed to run in the first place. That decision lives here.
 *
 * Implementations MUST:
 *  1. Refuse any unsigned or tampered bundle.
 *  2. Require the signing certificate to chain to a configured [PluginTrustAnchors].
 *
 * True isolation of untrusted code requires an out-of-process or WASM loader
 * (see [ProcessPluginLoader] / [WasmPluginLoader]); this verifier is the
 * in-process admission control until those exist.
 */
interface PluginSignatureVerifier {
    fun verify(metadata: PluginMetadata, jarBytes: ByteArray): PluginSignatureResult
}

/**
 * Deny-by-default Koin binding for [PluginSignatureVerifier].
 *
 * Refuses every dynamic load. This is the safe baseline across all targets; a
 * host that wants to admit signed third-party plugins overrides this binding
 * with a [PluginSignatureVerifier] configured against real trust anchors
 * (e.g. the JVM `JarPluginSignatureVerifier`). Until then no dynamic plugin
 * can execute.
 */
@Singleton(binds = [PluginSignatureVerifier::class])
class DefaultPluginSignatureVerifier : PluginSignatureVerifier by DenyAllSignatureVerifier

/** A [PluginSignatureVerifier] that refuses everything. Used as the safe default. */
object DenyAllSignatureVerifier : PluginSignatureVerifier {
    override fun verify(metadata: PluginMetadata, jarBytes: ByteArray): PluginSignatureResult =
        PluginSignatureResult.Untrusted("signature verification is disabled (no trust anchors)")
}

/**
 * Deny-by-default record of capabilities a user has explicitly granted.
 *
 * A plugin permission is *effective* only when it is BOTH declared in the
 * plugin manifest AND present here. The manifest alone grants nothing — it is a
 * request, never an entitlement. The host UI populates this after prompting the
 * user; tests may use [InMemoryPluginPermissionGrant] directly.
 */
interface PluginPermissionGrant {
    /** True if the user has explicitly approved *installing* [pluginId]. */
    fun isInstallConfirmed(pluginId: String): Boolean

    /** True if the user has granted [permission] to [pluginId]. */
    fun isPermissionGranted(pluginId: String, permission: PluginPermission): Boolean

    /** Record an explicit install confirmation and capability grants (host UI calls this). */
    fun approve(pluginId: String, permissions: Set<PluginPermission> = emptySet())

    /** Revoke all grants for [pluginId] (call on uninstall). */
    fun revoke(pluginId: String)
}

/** Simple in-memory [PluginPermissionGrant] suitable for tests and default host wiring. */
@Singleton(binds = [PluginPermissionGrant::class])
class InMemoryPluginPermissionGrant : PluginPermissionGrant {
    private val installConfirmed = mutableSetOf<String>()
    private val grants = mutableMapOf<String, MutableSet<PluginPermission>>()

    override fun isInstallConfirmed(pluginId: String): Boolean = pluginId in installConfirmed

    override fun isPermissionGranted(pluginId: String, permission: PluginPermission): Boolean =
        grants[pluginId]?.contains(permission) == true

    override fun approve(pluginId: String, permissions: Set<PluginPermission>) {
        installConfirmed.add(pluginId)
        grants.getOrPut(pluginId) { mutableSetOf() }.addAll(permissions)
    }

    override fun revoke(pluginId: String) {
        installConfirmed.remove(pluginId)
        grants.remove(pluginId)
    }
}

/**
 * Raised when a plugin attempts an operation its effective capabilities do not cover.
 *
 * An operation is permitted only when its required permission is declared in
 * the manifest AND — for sensitive capabilities ([SENSITIVE_PLUGIN_PERMISSIONS])
 * — explicitly user-granted via [PluginPermissionGrant].
 */
open class PluginSecurityException(message: String) : Exception(message)

class PluginCapabilityException(pluginId: String, permission: PluginPermission, reason: String) :
    PluginSecurityException("Plugin '$pluginId' is not permitted to use $permission ($reason)")

/** Capabilities that require an explicit user grant in addition to manifest declaration. */
val SENSITIVE_PLUGIN_PERMISSIONS: Set<PluginPermission> =
    setOf(
        PluginPermission.FILE_ACCESS,
        PluginPermission.NETWORK,
        PluginPermission.INPUT_INJECT,
    )

/**
 * Capability-checking facade around a [PluginApi].
 *
 * Every call is checked deny-by-default: a method whose required permission is
 * not declared by the plugin throws [PluginCapabilityException]; sensitive
 * methods additionally require an explicit user grant. Pass an instance of this
 * (wrapping the real host [PluginApi]) as [PluginContext.api] so a plugin can
 * never reach the underlying host operations for capabilities it was not
 * granted. The facade is the runtime enforcement boundary that backs up the
 * install-time signature/permission gate in [DefaultPluginRegistry].
 *
 * NOTE: this protects the *host API surface*. It does not sandbox arbitrary
 * plugin bytecode — a malicious signed plugin could still attempt reflective or
 * native escapes. Defense against that requires [ProcessPluginLoader] /
 * [WasmPluginLoader].
 */
class CapabilityPluginApi(
    private val delegate: PluginApi,
    private val metadata: PluginMetadata,
    private val grant: PluginPermissionGrant,
) : PluginApi {
    override suspend fun showOverlay(content: String) {
        ensure(PluginPermission.UI_OVERLAY, sensitive = false)
        delegate.showOverlay(content)
    }

    override suspend fun runOcr(region: ScreenRegion): String {
        ensure(PluginPermission.SCREEN_READ, sensitive = false)
        return delegate.runOcr(region)
    }

    override suspend fun summarizeScreen(): String {
        ensure(PluginPermission.SCREEN_READ, sensitive = false)
        return delegate.summarizeScreen()
    }

    override suspend fun executeMacro(steps: List<MacroStep>) {
        ensure(PluginPermission.INPUT_INJECT, sensitive = true)
        delegate.executeMacro(steps)
    }

    override suspend fun readFile(path: String): ByteArray {
        ensure(PluginPermission.FILE_ACCESS, sensitive = true)
        return delegate.readFile(path)
    }

    override suspend fun writeFile(path: String, data: ByteArray) {
        ensure(PluginPermission.FILE_ACCESS, sensitive = true)
        delegate.writeFile(path, data)
    }

    override suspend fun fetchUri(url: String): String {
        ensure(PluginPermission.NETWORK, sensitive = true)
        return delegate.fetchUri(url)
    }

    private fun ensure(permission: PluginPermission, sensitive: Boolean) {
        if (permission !in metadata.permissions) {
            throw PluginCapabilityException(metadata.id, permission, "not declared in manifest")
        }
        if (sensitive && !grant.isPermissionGranted(metadata.id, permission)) {
            throw PluginCapabilityException(metadata.id, permission, "not granted by user")
        }
    }
}
