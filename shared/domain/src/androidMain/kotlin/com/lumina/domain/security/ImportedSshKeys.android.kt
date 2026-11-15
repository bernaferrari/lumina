package com.lumina.domain.security

import com.lumina.domain.platform.noBackupStorageDirectory

internal actual fun importedSshKeyDirectory(): String? =
    noBackupStorageDirectory()?.resolve("ssh-keys")?.absolutePath

internal actual fun prepareImportedSshKeyDirectory(path: String) {
    check(java.io.File(path).let { it.mkdirs() || it.isDirectory })
}
