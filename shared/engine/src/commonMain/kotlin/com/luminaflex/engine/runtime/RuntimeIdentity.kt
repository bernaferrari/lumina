package com.luminaflex.engine.runtime

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Identity values emitted by one source build of the Kotlin/native runtime.
 *
 * These values are deliberately opaque tokens. Their production (for example,
 * from a Git revision or a generated native ABI hash) belongs to the platform
 * build, not to this common contract.
 */
data class RuntimeIdentity(
    val sourceRevision: String,
    val buildId: String,
    val abiId: String,
)

/** Stable identity envelope shared by the Kotlin and native runtime probes. */
@Serializable
data class RuntimeIdentityWire(
    @SerialName("schema_version") val schemaVersion: Int,
    @SerialName("source_revision") val sourceRevision: String,
    @SerialName("build_id") val buildId: String,
    @SerialName("abi_id") val abiId: String,
)

enum class RuntimeIdentityMismatchReason {
    MALFORMED_IDENTITY,
    UNSUPPORTED_SCHEMA,
    EXPECTED_IDENTITY_UNAVAILABLE,
    IDENTITY_PROBE_FAILED,
    STALE_SOURCE,
    STALE_BUILD,
    ABI_MISMATCH,
}

/**
 * Supplies the app-side identity produced by the same build as the native
 * library. Returning null is intentional: until build metadata is wired into
 * the app, native initialization must fail closed instead of self-comparing.
 */
fun interface RuntimeIdentityProvider {
    fun expectedIdentity(): RuntimeIdentity?

    companion object {
        val unavailable: RuntimeIdentityProvider = RuntimeIdentityProvider { null }
    }
}

sealed interface RuntimeIdentityParseResult {
    data class Valid(val identity: RuntimeIdentity) : RuntimeIdentityParseResult

    data class Invalid(
        val reason: RuntimeIdentityMismatchReason,
        val message: String,
    ) : RuntimeIdentityParseResult
}

sealed interface RuntimeCompatibilityResult {
    data class Compatible(val identity: RuntimeIdentity) : RuntimeCompatibilityResult

    data class Incompatible(
        val reason: RuntimeIdentityMismatchReason,
        val message: String,
    ) : RuntimeCompatibilityResult
}

/**
 * Bounded, deterministic local contract for checking a native runtime before
 * any ABI-dependent calls are made.
 *
 * This object does not discover build metadata and does not perform a
 * cross-language handshake. Platform build logic provides the expected
 * [RuntimeIdentity] and uses the bridge probe at that boundary.
 */
object RuntimeIdentityContract {
    const val CURRENT_SCHEMA_VERSION: Int = 1
    const val MAX_IDENTITY_BYTES: Int = 512
    const val MAX_SOURCE_REVISION_LENGTH: Int = 128
    const val MAX_BUILD_ID_LENGTH: Int = 128
    const val MAX_ABI_ID_LENGTH: Int = 64

    private val json = Json {
        encodeDefaults = true
    }

    /** Encode a validated identity in the stable local envelope. */
    fun encode(identity: RuntimeIdentity): String {
        val invalid = validationError(identity)
        require(invalid == null) { invalid?.message.orEmpty() }

        return json.encodeToString(
            RuntimeIdentityWire(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                sourceRevision = identity.sourceRevision,
                buildId = identity.buildId,
                abiId = identity.abiId,
            ),
        )
    }

    /** Parse and validate an identity without exposing parser/backend details. */
    fun parse(serialized: String): RuntimeIdentityParseResult {
        if (serialized.encodeToByteArray().size > MAX_IDENTITY_BYTES) {
            return invalid(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY)
        }

        val wire = runCatching { json.decodeFromString<RuntimeIdentityWire>(serialized) }
            .getOrElse {
                return invalid(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY)
            }
        if (wire.schemaVersion != CURRENT_SCHEMA_VERSION) {
            return RuntimeIdentityParseResult.Invalid(
                reason = RuntimeIdentityMismatchReason.UNSUPPORTED_SCHEMA,
                message = "The app and native runtime use different identity formats. Update both sides, then reconnect.",
            )
        }

        val identity = RuntimeIdentity(
            sourceRevision = wire.sourceRevision,
            buildId = wire.buildId,
            abiId = wire.abiId,
        )
        val validation = validationError(identity)
        if (validation != null) {
            return RuntimeIdentityParseResult.Invalid(validation.reason, validation.message)
        }
        return RuntimeIdentityParseResult.Valid(identity)
    }

    /**
     * Compare a locally expected identity with an observed runtime identity.
     * The result never includes identity values in a user-facing message.
     */
    fun evaluate(expected: RuntimeIdentity, actual: RuntimeIdentity): RuntimeCompatibilityResult {
        val expectedError = validationError(expected)
        if (expectedError != null) {
            return incompatible(expectedError.reason, expectedError.message)
        }
        val actualError = validationError(actual)
        if (actualError != null) {
            return incompatible(actualError.reason, actualError.message)
        }

        if (actual.sourceRevision != expected.sourceRevision) {
            return incompatible(
                reason = RuntimeIdentityMismatchReason.STALE_SOURCE,
                message = "The native runtime is from a different source revision. Update the app and native runtime, then retry.",
            )
        }
        if (actual.buildId != expected.buildId) {
            return incompatible(
                reason = RuntimeIdentityMismatchReason.STALE_BUILD,
                message = "The native runtime build is out of date. Update the app and native runtime, then retry.",
            )
        }
        if (actual.abiId != expected.abiId) {
            return incompatible(
                reason = RuntimeIdentityMismatchReason.ABI_MISMATCH,
                message = "The native runtime ABI is incompatible. Update the app and native runtime, then reconnect.",
            )
        }
        return RuntimeCompatibilityResult.Compatible(actual)
    }

    /** Parse and compare an observed wire identity in one bounded operation. */
    fun evaluate(expected: RuntimeIdentity, serializedActual: String): RuntimeCompatibilityResult {
        return when (val parsed = parse(serializedActual)) {
            is RuntimeIdentityParseResult.Valid -> evaluate(expected, parsed.identity)
            is RuntimeIdentityParseResult.Invalid -> incompatible(parsed.reason, parsed.message)
        }
    }

    fun unavailable(): RuntimeCompatibilityResult.Incompatible = incompatible(
        reason = RuntimeIdentityMismatchReason.EXPECTED_IDENTITY_UNAVAILABLE,
        message = "The app could not verify the native runtime identity. Update the app or install a matching native runtime, then retry.",
    )

    fun validateExpected(expected: RuntimeIdentity?): RuntimeCompatibilityResult.Incompatible? {
        if (expected == null) return unavailable()
        val validation = validationError(expected) ?: return null
        return incompatible(validation.reason, validation.message)
    }

    fun probeFailed(): RuntimeCompatibilityResult.Incompatible = incompatible(
        reason = RuntimeIdentityMismatchReason.IDENTITY_PROBE_FAILED,
        message = "The native runtime identity could not be read. Reinstall or update the app, then retry.",
    )

    private fun invalid(reason: RuntimeIdentityMismatchReason): RuntimeIdentityParseResult.Invalid =
        RuntimeIdentityParseResult.Invalid(
            reason = reason,
            message = "The native runtime identity is invalid. Reinstall or update the app, then retry.",
        )

    private fun incompatible(
        reason: RuntimeIdentityMismatchReason,
        message: String,
    ): RuntimeCompatibilityResult.Incompatible = RuntimeCompatibilityResult.Incompatible(reason, message)

    private fun validationError(identity: RuntimeIdentity): ValidationError? {
        return when {
            !isIdentityToken(identity.sourceRevision, MAX_SOURCE_REVISION_LENGTH) -> ValidationError(
                RuntimeIdentityMismatchReason.MALFORMED_IDENTITY,
                "The native runtime identity is invalid. Reinstall or update the app, then retry.",
            )
            !isIdentityToken(identity.buildId, MAX_BUILD_ID_LENGTH) -> ValidationError(
                RuntimeIdentityMismatchReason.MALFORMED_IDENTITY,
                "The native runtime identity is invalid. Reinstall or update the app, then retry.",
            )
            !isIdentityToken(identity.abiId, MAX_ABI_ID_LENGTH) -> ValidationError(
                RuntimeIdentityMismatchReason.MALFORMED_IDENTITY,
                "The native runtime identity is invalid. Reinstall or update the app, then retry.",
            )
            else -> null
        }
    }

    private fun isIdentityToken(value: String, maxLength: Int): Boolean =
        value.isNotEmpty() &&
            value.length <= maxLength &&
            value.all { character ->
                character in 'a'..'z' ||
                    character in 'A'..'Z' ||
                    character in '0'..'9' ||
                    character == '.' ||
                    character == '_' ||
                    character == '-'
            }

    private data class ValidationError(
        val reason: RuntimeIdentityMismatchReason,
        val message: String,
    )
}
