package com.lumina.ui.platform

// Provider-backed folder export needs its own atomic publication adapter.
internal actual fun canExportReceivedFolder(): Boolean = false
internal actual suspend fun chooseReceivedFolderParent(): String? = null
