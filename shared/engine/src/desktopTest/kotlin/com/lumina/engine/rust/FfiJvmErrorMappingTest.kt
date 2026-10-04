package com.lumina.engine.rust

import uniffi.lumina_ffi.LuminaFfiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class FfiJvmErrorMappingTest {
    @Test
    fun generatedTransportFailureRetainsTypedRetryClassification() {
        val nativeError = LuminaFfiException.Transport()
        val wrapped = assertFailsWith<FfiException> {
            ffiJvmCall<Unit> { throw nativeError }
        }

        assertEquals("Transport", wrapped.code)
        assertSame(nativeError, wrapped.cause)
        assertEquals(ConnectionFailureKind.Transient, RustBridgeErrorMapping.classify(wrapped))
    }
}
