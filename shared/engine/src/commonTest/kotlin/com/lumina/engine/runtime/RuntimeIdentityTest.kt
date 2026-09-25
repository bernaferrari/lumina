package com.lumina.engine.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RuntimeIdentityTest {
    @Test
    fun matchingIdentityIsCompatibleAfterWireRoundTrip() {
        val expected = identity()
        val serialized = RuntimeIdentityContract.encode(expected)

        val parsed = assertIs<RuntimeIdentityParseResult.Valid>(RuntimeIdentityContract.parse(serialized))
        assertEquals(expected, parsed.identity)

        val result = assertIs<RuntimeCompatibilityResult.Compatible>(
            RuntimeIdentityContract.evaluate(expected, serialized),
        )
        assertEquals(expected, result.identity)
    }

    @Test
    fun staleBuildIsRejectedWithAnActionableRedactedMessage() {
        val expected = identity(buildId = "build-new")
        val stale = identity(buildId = "build-old")

        val result = assertIs<RuntimeCompatibilityResult.Incompatible>(
            RuntimeIdentityContract.evaluate(expected, stale),
        )

        assertEquals(RuntimeIdentityMismatchReason.STALE_BUILD, result.reason)
        assertTrue(result.message.contains("Update"))
        assertTrue(result.message.contains("retry"))
        assertFalse(result.message.contains("build-new"))
        assertFalse(result.message.contains("build-old"))
    }

    @Test
    fun abiMismatchIsRejectedBeforeAnyRuntimeCall() {
        val expected = identity(abiId = "abi-v2")
        val incompatible = identity(abiId = "abi-v1")

        val result = assertIs<RuntimeCompatibilityResult.Incompatible>(
            RuntimeIdentityContract.evaluate(expected, incompatible),
        )

        assertEquals(RuntimeIdentityMismatchReason.ABI_MISMATCH, result.reason)
        assertTrue(result.message.contains("ABI"))
        assertTrue(result.message.contains("reconnect"))
        assertFalse(result.message.contains("abi-v2"))
        assertFalse(result.message.contains("abi-v1"))
    }

    @Test
    fun malformedIdentityIsRejectedWithoutEchoingPayload() {
        val malformed = """{"schema_version":1,"source_revision":"ok","build_id":"bad value","abi_id":"abi-v1"}"""

        val parsed = assertIs<RuntimeIdentityParseResult.Invalid>(RuntimeIdentityContract.parse(malformed))
        assertEquals(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY, parsed.reason)

        val result = assertIs<RuntimeCompatibilityResult.Incompatible>(
            RuntimeIdentityContract.evaluate(identity(), malformed),
        )
        assertEquals(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY, result.reason)
        assertTrue(result.message.contains("Reinstall"))
        assertFalse(result.message.contains("bad value"))
    }

    @Test
    fun sourceMismatchAndUnsupportedSchemaAreDeterministic() {
        val sourceMismatch = assertIs<RuntimeCompatibilityResult.Incompatible>(
            RuntimeIdentityContract.evaluate(identity(), identity(sourceRevision = "source-old")),
        )
        assertEquals(RuntimeIdentityMismatchReason.STALE_SOURCE, sourceMismatch.reason)

        val unsupportedSchema = """{"schema_version":99,"source_revision":"source-abc123","build_id":"build-20260918","abi_id":"abi-v1"}"""
        val parsed = assertIs<RuntimeIdentityParseResult.Invalid>(RuntimeIdentityContract.parse(unsupportedSchema))
        assertEquals(RuntimeIdentityMismatchReason.UNSUPPORTED_SCHEMA, parsed.reason)
        assertTrue(parsed.message.contains("Update"))
    }

    @Test
    fun identityLimitsAreEnforced() {
        val tooLong = """{"schema_version":1,"source_revision":"${"x".repeat(
            RuntimeIdentityContract.MAX_SOURCE_REVISION_LENGTH + 1,
        )}","build_id":"build-1","abi_id":"abi-v1"}"""

        val result = assertIs<RuntimeIdentityParseResult.Invalid>(RuntimeIdentityContract.parse(tooLong))
        assertEquals(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY, result.reason)
    }

    @Test
    fun unavailableExpectedIdentityFailsClosedBeforeNativeProbe() {
        var probeCalls = 0
        var initializeCalls = 0

        val exception = assertFailsWith<RuntimeIdentityGateException> {
            RuntimeIdentityGate.initialize(
                provider = RuntimeIdentityProvider.unavailable,
                nativeIdentity = {
                    probeCalls += 1
                    RuntimeIdentityContract.encode(identity())
                },
                initializeNative = { initializeCalls += 1 },
            )
        }

        assertEquals(RuntimeIdentityMismatchReason.EXPECTED_IDENTITY_UNAVAILABLE, exception.reason)
        assertEquals(0, probeCalls)
        assertEquals(0, initializeCalls)
    }

    @Test
    fun generatedBuildProviderIsBoundedAndAvailableToTheDefaultBridge() {
        val expected = GeneratedRuntimeIdentity.provider.expectedIdentity()

        assertIs<RuntimeIdentity>(expected)
        assertTrue(expected.sourceRevision.isNotBlank())
        assertTrue(expected.buildId.isNotBlank())
        assertTrue(expected.abiId.isNotBlank())
        assertTrue(RuntimeIdentityContract.validateExpected(expected) == null)
    }

    @Test
    fun mismatchedIdentityFailsClosedBeforeNativeInitialization() {
        var initializeCalls = 0

        val exception = assertFailsWith<RuntimeIdentityGateException> {
            RuntimeIdentityGate.initialize(
                provider = RuntimeIdentityProvider { identity(abiId = "abi-v2") },
                nativeIdentity = { RuntimeIdentityContract.encode(identity(abiId = "abi-v1")) },
                initializeNative = { initializeCalls += 1 },
            )
        }

        assertEquals(RuntimeIdentityMismatchReason.ABI_MISMATCH, exception.reason)
        assertEquals(0, initializeCalls)
    }

    @Test
    fun invalidExpectedIdentityFailsClosedBeforeNativeProbe() {
        var probeCalls = 0
        val exception = assertFailsWith<RuntimeIdentityGateException> {
            RuntimeIdentityGate.initialize(
                provider = RuntimeIdentityProvider { identity(abiId = "abi value") },
                nativeIdentity = {
                    probeCalls += 1
                    RuntimeIdentityContract.encode(identity())
                },
                initializeNative = {},
            )
        }

        assertEquals(RuntimeIdentityMismatchReason.MALFORMED_IDENTITY, exception.reason)
        assertEquals(0, probeCalls)
    }

    @Test
    fun matchingIdentityAllowsInitializationAfterProbe() {
        val events = mutableListOf<String>()

        RuntimeIdentityGate.initialize(
            provider = RuntimeIdentityProvider { identity() },
            nativeIdentity = {
                events += "probe"
                RuntimeIdentityContract.encode(identity())
            },
            initializeNative = {
                events += "initialize"
            },
        )

        assertEquals(listOf("probe", "initialize"), events)
    }

    @Test
    fun bridgeValidationKeepsNativePayloadOutOfRemedies() {
        val expected = identity(abiId = "abi-v2")
        val result = RuntimeIdentityContract.evaluate(
            expected,
            RuntimeIdentityContract.encode(identity(abiId = "abi-v1")),
        )

        val incompatible = assertIs<RuntimeCompatibilityResult.Incompatible>(result)
        assertEquals(RuntimeIdentityMismatchReason.ABI_MISMATCH, incompatible.reason)
        assertFalse(incompatible.message.contains("abi-v2"))
        assertFalse(incompatible.message.contains("abi-v1"))
    }

    private fun identity(
        sourceRevision: String = "source-abc123",
        buildId: String = "build-20260918",
        abiId: String = "abi-v1",
    ): RuntimeIdentity = RuntimeIdentity(sourceRevision, buildId, abiId)
}
