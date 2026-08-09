package com.luminaflex.ui.platform

import android.content.Context
import com.luminaflex.ui.preview.HostPreviewAndroid

actual fun initHostPreviewContext(platformContext: Any?) {
    (platformContext as? Context)?.let { HostPreviewAndroid.context = it }
}
