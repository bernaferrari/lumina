package com.lumina.engine.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.posix.free
import platform.posix.realpath

@OptIn(ExperimentalForeignApi::class)
actual fun resolveHostCertPath(configPath: String): String {
    // Pairing pins are staged in the app's caches: keep that exact file, like Android does.
    // Looking it up by name in Documents found nothing, so every paired Mac or PC read as unpaired.
    if (configPath.startsWith("/") && NSFileManager.defaultManager.fileExistsAtPath(configPath)) {
        return configPath
    }
    val fileName = configPath.substringAfterLast('/')
    val targetPath = "${NSHomeDirectory()}/Documents/$fileName"
    if (NSFileManager.defaultManager.fileExistsAtPath(targetPath)) {
        return targetPath
    }

    val bundlePath =
        NSBundle.mainBundle.pathForResource(
            fileName.substringBeforeLast('.'),
            fileName.substringAfterLast('.', ""),
        )
    if (bundlePath != null) {
        NSFileManager.defaultManager.copyItemAtPath(bundlePath, targetPath, null)
        return targetPath
    }

    val projectCert = NSBundle.mainBundle.bundlePath + "/../../../config/$fileName"
    if (NSFileManager.defaultManager.fileExistsAtPath(projectCert)) {
        NSFileManager.defaultManager.copyItemAtPath(projectCert, targetPath, null)
        return targetPath
    }

    return targetPath
}

@OptIn(ExperimentalForeignApi::class)
actual fun resolveIncomingDirectory(): String {
    val path = "${canonicalReceivedAppHome()}/Documents/incoming"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return path
}

@OptIn(ExperimentalForeignApi::class)
actual fun resolveUploadStagingDirectory(): String {
    migrateLegacyUploadStaging()
    val fileManager = NSFileManager.defaultManager
    val path = "${NSHomeDirectory()}/Library/Caches/Lumina/upload-staging"
    fileManager.createDirectoryAtPath(
        path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    NSURL.fileURLWithPath(path).setResourceValue(
        NSNumber(bool = true),
        forKey = NSURLIsExcludedFromBackupKey,
        error = null,
    )
    return path
}

private const val LEGACY_RECORDINGS_ENTRY_NAME = "recordings"

/**
 * One-time move of the pre-Caches staging root (`Documents/upload-staging`)
 * into the Caches-backed location. Recordings are user-visible exports, so the
 * `recordings` entry — and with it the legacy directory — is left in place;
 * only transfer-staging leftovers move.
 */
@OptIn(ExperimentalForeignApi::class)
private fun migrateLegacyUploadStaging() {
    val fileManager = NSFileManager.defaultManager
    val legacyPath = "${NSHomeDirectory()}/Documents/upload-staging"
    if (!fileManager.fileExistsAtPath(legacyPath)) return
    val entries = fileManager
        .contentsOfDirectoryAtPath(legacyPath, error = null)
        ?.filterIsInstance<String>()
        .orEmpty()
    val keepsRecordings = entries.contains(LEGACY_RECORDINGS_ENTRY_NAME)
    val movableEntries = entries.filterNot { it == LEGACY_RECORDINGS_ENTRY_NAME }
    if (movableEntries.isNotEmpty()) {
        val targetPath = "${NSHomeDirectory()}/Library/Caches/Lumina/upload-staging"
        fileManager.createDirectoryAtPath(
            targetPath,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        movableEntries.forEach { entry ->
            val source = "$legacyPath/$entry"
            if (!fileManager.moveItemAtPath(source, "$targetPath/$entry", error = null)) {
                fileManager.removeItemAtPath(source, error = null)
            }
        }
    }
    if (!keepsRecordings) {
        fileManager.removeItemAtPath(legacyPath, error = null)
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun resolveFolderReceiveCache(): String {
    val path = "${NSHomeDirectory()}/Library/Caches/Lumina/folder-receipts"
    check(
        NSFileManager.defaultManager.createDirectoryAtPath(
            path,
            withIntermediateDirectories = true,
            attributes = mapOf(platform.Foundation.NSFilePosixPermissions to NSNumber(int = 448)),
            error = null,
        ),
    ) { "Private receive cache is unavailable" }
    return path
}

@OptIn(ExperimentalForeignApi::class)
private fun canonicalReceivedAppHome(): String {
    // Only the trusted OS home alias is resolved; neither data nor journal leaves are followed.
    val resolved = checkNotNull(realpath(NSHomeDirectory(), null)) { "App storage is unavailable" }
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

internal actual fun resolveReceivedCatalogRoot(): String = "${canonicalReceivedAppHome()}/Library/Lumina-received-catalog"

actual fun thisDeviceName(): String = platform.UIKit.UIDevice.currentDevice.name
