@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.files

import com.lumina.engine.protocol.FolderConfirmation
import com.lumina.engine.rust.IosFfiInterop
import lumina_ffi.LuminaLocalReceivedFolders
import platform.Foundation.NSDictionary

internal actual fun openLocalReceivedFolder(completionToken: String): ReceivedFolderSource {
    val reader = IosFfiInterop.runResult("openLocalReceivedFolder") { errorPtr ->
        LuminaLocalReceivedFolders.openWithToken(completionToken, errorPtr)
    }
    try {
        val length = reader.size().unsignedLongLongValue
        check(length <= Long.MAX_VALUE.toULong()) { "Received folder is too large" }
        val displayName = reader.name()
        return object : ReceivedFolderSource {
            override val name = displayName
            override val size = length.toLong()
            override fun validate() = IosFfiInterop.runBool("validateReceivedFolder") { errorPtr ->
                reader.validateAndReturnError(errorPtr)
            }
            override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave {
                val saved = IosFfiInterop.runResult("saveReceivedFolder") { errorPtr ->
                    reader.saveToWithParentPath(parentPath, folderName, errorPtr)
                } as NSDictionary
                return ReceivedFolderSave(
                    saved.objectForKey("savedPath") as String,
                    FolderConfirmation.valueOf(saved.objectForKey("confirmation") as String),
                )
            }
            override fun close() = reader.close()
        }
    } catch (failure: Throwable) {
        reader.close()
        throw failure
    }
}

internal actual fun forgetLocalReceivedFolder(completionToken: String) = IosFfiInterop.runBool("forgetLocalReceivedFolder") { errorPtr ->
    LuminaLocalReceivedFolders.forgetWithToken(completionToken, errorPtr)
}
