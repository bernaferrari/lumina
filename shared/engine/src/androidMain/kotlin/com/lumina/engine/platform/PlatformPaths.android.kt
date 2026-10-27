package com.lumina.engine.platform

import android.content.Context
import java.io.File

private var appContext: Context? = null

fun initPlatformContext(context: Context) {
    appContext = context.applicationContext
    // Credential storage seals with the Rust AEAD; make it available before anything saves one.
    com.lumina.engine.security.installNativeCredentialCipher()
}

internal fun requirePlatformContext(): Context = checkNotNull(appContext) {
    "initPlatformContext must run before credential storage is used"
}

actual fun resolveHostCertPath(configPath: String): String {
    // Pairing certificates are staged in the app's cache. Preserve their
    // absolute path instead of searching assets for the same basename.
    val direct = File(configPath)
    if (direct.isAbsolute) {
        require(direct.isFile) { "Host certificate file is missing" }
        return direct.absolutePath
    }
    val context = appContext ?: return configPath
    val fileName = configPath.substringAfterLast('/')
    val target = File(context.filesDir, fileName)
    if (target.exists()) return target.absolutePath

    context.assets.open(fileName).use { input ->
        target.outputStream().use { output -> input.copyTo(output) }
    }
    return target.absolutePath
}

actual fun resolveIncomingDirectory(): String {
    // Resolve only the trusted OS app-base alias; native validates the fixed leaf without following it.
    val base = requirePlatformContext().filesDir.canonicalFile
    return ensureDirectory(File(base, "incoming").absolutePath)
}

actual fun resolveUploadStagingDirectory(): String {
    val context = appContext ?: return ensureDirectory(".lumina/upload-staging")
    return ensureDirectory(File(context.cacheDir, "lumina_upload_staging").absolutePath)
}

actual fun resolveFolderReceiveCache(): String = privateFolderReceiveCache(requirePlatformContext().cacheDir.toPath())

internal actual fun resolveReceivedCatalogRoot(): String =
    File(requirePlatformContext().filesDir.canonicalFile, "received-catalog").absolutePath

actual fun thisDeviceName(): String {
    // The name from Settings > About phone; the model otherwise.
    val named = appContext?.let { android.provider.Settings.Global.getString(it.contentResolver, "device_name") }
    return named?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL.orEmpty().ifBlank { "Android phone" }
}
