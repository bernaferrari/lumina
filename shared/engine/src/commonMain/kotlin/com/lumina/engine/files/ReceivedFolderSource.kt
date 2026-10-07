package com.lumina.engine.files

import com.lumina.engine.protocol.FolderConfirmation

/** Held authentic completed folder, independent of network ownership. */
interface ReceivedFolderSource : ReceivedLocalSource {
    /** Atomic no-replace export; a confirmation warning still means the folder was published. */
    fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave
}

data class ReceivedFolderSave(val savedPath: String, val confirmation: FolderConfirmation)
