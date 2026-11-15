package com.lumina.domain.security

internal actual fun importedSshKeyDirectory(): String? = null

internal actual fun prepareImportedSshKeyDirectory(path: String) {
    check(java.io.File(path).let { it.mkdirs() || it.isDirectory })
}
