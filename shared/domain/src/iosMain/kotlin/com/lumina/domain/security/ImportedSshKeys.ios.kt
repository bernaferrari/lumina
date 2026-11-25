package com.lumina.domain.security

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionComplete
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey

internal actual fun importedSshKeyDirectory(): String? = "${NSHomeDirectory()}/Library/Application Support/Lumina/ssh-keys"

@OptIn(ExperimentalForeignApi::class)
internal actual fun prepareImportedSshKeyDirectory(path: String) {
    val manager = NSFileManager.defaultManager
    val permissions = mapOf<Any?, Any>(NSFileProtectionKey to checkNotNull(NSFileProtectionComplete))
    check(manager.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = permissions, error = null))
    check(
        NSURL.fileURLWithPath(path).setResourceValue(
            NSNumber(bool = true),
            forKey = NSURLIsExcludedFromBackupKey,
            error = null,
        ),
    )
}
