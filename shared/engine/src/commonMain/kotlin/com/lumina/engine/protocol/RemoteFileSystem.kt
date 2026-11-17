package com.lumina.engine.protocol

data class RemoteDirShortcut(val id: String, val label: String, val path: String)

data class RemoteFileEntry(val name: String, val path: String, val isDirectory: Boolean, val sizeBytes: Long)

data class FolderTransferCapability(val version: Int, val download: Boolean, val upload: Boolean)

data class RemoteDirectoryListing(
    val currentPath: String,
    val parentPath: String? = null,
    val entries: List<RemoteFileEntry> = emptyList(),
    val shortcuts: List<RemoteDirShortcut> = emptyList(),
    val error: String? = null,
    val folderTransfer: FolderTransferCapability? = null,
    val truncated: Boolean = false,
) {
    val isSuccess: Boolean get() = error.isNullOrBlank()
}
