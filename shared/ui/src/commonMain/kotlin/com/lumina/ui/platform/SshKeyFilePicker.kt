package com.lumina.ui.platform

import com.lumina.domain.security.ImportedSshKeys
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.source
import io.github.vinceglb.filekit.startAccessingSecurityScopedResource
import io.github.vinceglb.filekit.stopAccessingSecurityScopedResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.readByteArray

internal suspend fun readSshKeyFile(file: PlatformFile): ByteArray = withContext(Dispatchers.IO) {
    val accessed = file.startAccessingSecurityScopedResource()
    try {
        file.source().buffered().use { input ->
            require(!input.request(ImportedSshKeys.MAX_KEY_BYTES.toLong() + 1))
            input.readByteArray()
        }
    } finally {
        if (accessed) file.stopAccessingSecurityScopedResource()
    }
}
