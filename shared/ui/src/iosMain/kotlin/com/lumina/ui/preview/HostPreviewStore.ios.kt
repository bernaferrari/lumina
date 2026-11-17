package com.lumina.ui.preview

import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSHomeDirectory

internal actual fun legacyPreviewDirectory(): Path? =
    NSHomeDirectory().toPath().resolve("Documents/lumina/previews")
