package com.lumina.ui.preview

import okio.Path
import okio.Path.Companion.toPath

internal actual fun legacyPreviewDirectory(): Path? =
    System.getProperty("user.home")?.toPath()?.resolve(".lumina/previews")
