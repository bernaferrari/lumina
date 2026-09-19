package com.luminaflex.engine.runtime

import com.luminaflex.engine.rust.RustEngineBridge

class RuntimeIdentityGateException internal constructor(
    val reason: RuntimeIdentityMismatchReason,
    message: String,
) : IllegalStateException(message)

/**
 * Probe and validate the loaded native library before using ABI-dependent APIs.
 *
 * The probe itself is the only native call made here; all mismatch messages and
 * parsing remain owned by [RuntimeIdentityContract] and never echo identity data.
 */
fun RustEngineBridge.validateRuntimeIdentity(expected: RuntimeIdentity): RuntimeCompatibilityResult =
    RuntimeIdentityContract.evaluate(expected, runtimeIdentity())

/**
 * Run the one native identity probe and invoke initialization only after a
 * matching app-side identity has been supplied. The unavailable provider is a
 * deliberate fail-closed seam for builds that do not yet expose metadata to
 * Kotlin.
 */
object RuntimeIdentityGate {
    fun <T> initialize(
        provider: RuntimeIdentityProvider,
        nativeIdentity: () -> String,
        initializeNative: () -> T,
    ): T {
        val expected = runCatching { provider.expectedIdentity() }.getOrNull()
        if (expected == null) throw RuntimeIdentityContract.unavailable().asException()
        RuntimeIdentityContract.validateExpected(expected)?.let { throw it.asException() }
        val actual = try {
            nativeIdentity()
        } catch (_: Exception) {
            throw RuntimeIdentityContract.probeFailed().asException()
        }
        return when (val result = RuntimeIdentityContract.evaluate(expected, actual)) {
            is RuntimeCompatibilityResult.Compatible -> initializeNative()
            is RuntimeCompatibilityResult.Incompatible -> throw result.asException()
        }
    }

    private fun RuntimeCompatibilityResult.Incompatible.asException(): RuntimeIdentityGateException =
        RuntimeIdentityGateException(reason, message)
}
