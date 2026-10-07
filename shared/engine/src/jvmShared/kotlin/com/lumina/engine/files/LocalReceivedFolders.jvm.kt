package com.lumina.engine.files

import com.lumina.engine.protocol.FolderConfirmation
import com.lumina.engine.rust.NativeCallbackThreads
import com.lumina.engine.rust.ffiJvmCall
import java.util.concurrent.atomic.AtomicBoolean

internal actual fun openLocalReceivedFolder(completionToken: String): ReceivedFolderSource = ffiJvmCall {
    NativeCallbackThreads.ensureConfigured()
    val reader = uniffi.lumina_ffi.openLocalReceivedFolder(completionToken)
    try {
        val length = reader.totalBytes()
        check(length <= Long.MAX_VALUE.toULong()) { "Received folder is too large" }
        val displayName = reader.name()
        object : ReceivedFolderSource {
            private val closed = AtomicBoolean(false)
            override val name = displayName
            override val size = length.toLong()
            override fun validate() = ffiJvmCall { reader.validate() }
            override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave = ffiJvmCall {
                val saved = reader.saveTo(parentPath, folderName)
                ReceivedFolderSave(
                    saved.savedPath,
                    when (saved.confirmation) {
                        uniffi.lumina_ffi.LuminaFolderConfirmation.CONFIRMED -> FolderConfirmation.Confirmed
                        uniffi.lumina_ffi.LuminaFolderConfirmation.PUBLISHED_UNCONFIRMED -> FolderConfirmation.PublishedUnconfirmed
                    },
                )
            }
            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    try {
                        reader.releaseReader()
                    } finally {
                        reader.close()
                    }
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

internal actual fun forgetLocalReceivedFolder(completionToken: String) = ffiJvmCall {
    NativeCallbackThreads.ensureConfigured()
    uniffi.lumina_ffi.forgetLocalReceivedFolder(completionToken)
}
