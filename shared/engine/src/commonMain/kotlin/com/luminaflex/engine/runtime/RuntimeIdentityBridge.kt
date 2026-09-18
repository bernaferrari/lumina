package com.luminaflex.engine.runtime

import com.luminaflex.engine.rust.RustEngineBridge

/**
 * Probe and validate the loaded native library before using ABI-dependent APIs.
 *
 * The probe itself is the only native call made here; all mismatch messages and
 * parsing remain owned by [RuntimeIdentityContract] and never echo identity data.
 */
fun RustEngineBridge.validateRuntimeIdentity(expected: RuntimeIdentity): RuntimeCompatibilityResult =
    RuntimeIdentityContract.evaluate(expected, runtimeIdentity())
