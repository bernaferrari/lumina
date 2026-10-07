@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.files

import com.lumina.engine.rust.IosFfiInterop
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaLocalReceivedFiles
import platform.Foundation.NSData
import platform.posix.memcpy

internal actual fun openLocalReceivedFile(completionToken: String): ReceivedFileSource {
    val reader = IosFfiInterop.runResult("openLocalReceivedFile") { errorPtr ->
        LuminaLocalReceivedFiles.openWithToken(completionToken, errorPtr)
    }
    try {
        val length = reader.size().unsignedLongLongValue
        check(length <= Long.MAX_VALUE.toULong()) { "Received file is too large" }
        val displayName = reader.name()
        return object : ReceivedFileSource {
            override val name = displayName
            override val size = length.toLong()
            override fun readChunk(maxBytes: Int): ByteArray {
                require(maxBytes in 1..65_536)
                return IosFfiInterop.runResult("readReceivedFile") { errorPtr ->
                    reader.readChunkWithMaxBytes(maxBytes.toUInt(), errorPtr)
                }.toByteArray()
            }
            override fun validate() = IosFfiInterop.runBool("validateReceivedFile") { errorPtr -> reader.validateAndReturnError(errorPtr) }
            override fun close() = reader.close()
        }
    } catch (failure: Throwable) {
        reader.close()
        throw failure
    }
}

internal actual fun forgetLocalReceivedFile(completionToken: String) = IosFfiInterop.runBool("forgetLocalReceivedFile") { errorPtr ->
    LuminaLocalReceivedFiles.forgetWithToken(completionToken, errorPtr)
}

private fun NSData.toByteArray(): ByteArray {
    val count = length.toInt()
    if (count == 0) return ByteArray(0)
    return ByteArray(count).also { data ->
        data.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, count.toULong()) }
    }
}
