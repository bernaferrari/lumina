package com.lumina.ui.platform

import android.content.Context
import com.lumina.ui.preview.HostPreviewAndroid

actual fun initHostPreviewContext(platformContext: Any?) {
    (platformContext as? Context)?.let { HostPreviewAndroid.context = it }
}
