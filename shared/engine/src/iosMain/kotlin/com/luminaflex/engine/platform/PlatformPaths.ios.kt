package com.luminaflex.engine.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory

@OptIn(ExperimentalForeignApi::class)
actual fun resolveHostCertPath(configPath: String): String {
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
    val path = "${NSHomeDirectory()}/Documents/incoming"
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
    val path = "${NSHomeDirectory()}/Documents/upload-staging"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return path
}
