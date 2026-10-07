package com.lumina.engine.files

import com.lumina.engine.rust.NativeCallbackThreads
import com.lumina.engine.rust.ffiJvmCall

internal actual fun openLocalReceivedFile(completionToken: String): ReceivedFileSource = ffiJvmCall {
    NativeCallbackThreads.ensureConfigured()
    val reader = uniffi.lumina_ffi.openLocalReceivedFile(completionToken)
    try {
        val length = reader.size()
        check(length <= Long.MAX_VALUE.toULong()) { "Received file is too large" }
        val displayName = reader.name()
        object : ReceivedFileSource {
            override val name = displayName
            override val size = length.toLong()
            override fun readChunk(maxBytes: Int): ByteArray = ffiJvmCall {
                require(maxBytes in 1..65_536)
                reader.readChunk(maxBytes.toUInt())
            }
            override fun validate() = ffiJvmCall { reader.validate() }
            override fun close() {
                try {
                    reader.releaseReader()
                } finally {
                    reader.close()
                }
            }
        }
    } catch (failure: Throwable) {
        try {
            reader.releaseReader()
        } finally {
            reader.close()
        }
        throw failure
    }
}

internal actual fun forgetLocalReceivedFile(completionToken: String) = ffiJvmCall {
    NativeCallbackThreads.ensureConfigured()
    uniffi.lumina_ffi.forgetLocalReceivedFile(completionToken)
}
