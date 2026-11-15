package com.lumina.domain.security

import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal expect fun importedSshKeyDirectory(): String?
internal expect fun prepareImportedSshKeyDirectory(path: String)

/** Portable references keep imported keys usable if the OS moves the app container. */
object ImportedSshKeys {
    private const val prefix = "lumina-ssh-key:"
    private val keyId = Regex("[a-f0-9]{32}")
    const val MAX_KEY_BYTES = 64 * 1024

    val canImport: Boolean get() = importedSshKeyDirectory() != null

    fun isImported(reference: String?): Boolean = id(reference) != null

    private fun id(reference: String?): String? =
        reference?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeIf(keyId::matches)

    @OptIn(ExperimentalUuidApi::class)
    fun importKey(bytes: ByteArray): String {
        require(bytes.isNotEmpty() && bytes.size <= MAX_KEY_BYTES)
        // OpenSSH and PEM private keys are text. Avoid making another copy of
        // the private key itself while checking that the selected file fits.
        val header = bytes.decodeToString(endIndex = minOf(bytes.size, 70)).lineSequence().first()
        require(header.startsWith("-----BEGIN ") && header.endsWith("PRIVATE KEY-----"))
        val root = checkNotNull(importedSshKeyDirectory()).toPath()
        val fs = FileSystem.SYSTEM
        prepareImportedSshKeyDirectory(root.toString())
        val id = Uuid.random().toHexString()
        val file = root / id
        val handle = fs.openReadWrite(file, mustCreate = true)
        try {
            try {
                handle.write(0, bytes, 0, bytes.size)
            } finally {
                handle.close()
            }
        } catch (error: Throwable) {
            runCatching { fs.delete(file) }
            throw error
        }
        return prefix + id
    }

    fun resolve(reference: String?): String? {
        val id = id(reference) ?: return reference
        val root = checkNotNull(importedSshKeyDirectory()) { "Imported SSH key storage is unavailable" }.toPath()
        return (root / id).toString()
    }

    fun remove(reference: String?) {
        val id = id(reference) ?: return
        val root = importedSshKeyDirectory()?.toPath() ?: return
        runCatching { FileSystem.SYSTEM.delete(root / id) }
    }
}
