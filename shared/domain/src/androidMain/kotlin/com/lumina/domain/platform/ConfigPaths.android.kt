package com.lumina.domain.platform

import android.content.Context
import java.io.File

private var appContext: Context? = null

fun initConfigStorageContext(context: Context) {
    appContext = context.applicationContext
}

/** The app-private files directory, or null before [initConfigStorageContext]. */
internal fun configStorageDirectory(): File? = appContext?.filesDir

// No legacy `.luminaflex` migration exists on Android: this path is an
// app-sandbox file whose name (`files/lumina_config.json`) the LuminaFlex →
// Lumina rename never changed, and the accompanying applicationId change
// (com.luminaflex.app → com.lumina.app) makes an old install a separate app
// with an unreachable sandbox — an Android install-time concern, not a code
// path here. Desktop is the only platform whose on-disk layout moved.
actual fun resolveConfigFilePath(): String {
    val context = appContext ?: return ".lumina/config.json"
    return File(context.filesDir, "lumina_config.json").absolutePath
}

internal fun noBackupStorageDirectory(): File? = appContext?.noBackupFilesDir
