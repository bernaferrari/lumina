package com.lumina.ui.preview

import okio.Path
import okio.Path.Companion.toPath

internal object HostPreviewAndroid {
    lateinit var context: android.content.Context
}

internal actual fun legacyPreviewDirectory(): Path? =
    runCatching { HostPreviewAndroid.context.filesDir.absolutePath.toPath() / "previews" }.getOrNull()
