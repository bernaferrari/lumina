package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory

internal actual fun canExportReceivedFile(): Boolean = false
internal actual fun receivedExportDirectory(): String = "${resolveUploadStagingDirectory()}/received-exports"
internal actual suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome> =
    Result.failure(UnsupportedOperationException("Use Show received files on this computer."))
