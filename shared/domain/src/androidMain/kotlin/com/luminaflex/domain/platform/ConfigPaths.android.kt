package com.luminaflex.domain.platform

import android.content.Context
import java.io.File

private var appContext: Context? = null

fun initConfigStorageContext(context: Context) {
    appContext = context.applicationContext
}

actual fun resolveConfigFilePath(): String {
    val context = appContext ?: return ".luminaflex/config.json"
    return File(context.filesDir, "lumina_config.json").absolutePath
}
