package com.lumina.ui.platform

// A document-provider tree URI is not a native held filesystem parent. No unsupported Save promise.
internal actual fun canExportReceivedFolder(): Boolean = false
internal actual suspend fun chooseReceivedFolderParent(): String? = null
