package com.luminaflex.eventlog

import android.content.Context
import java.io.File

internal var appContext: Context? = null

fun initEventLogContext(context: Context) {
    appContext = context.applicationContext
}

actual fun resolveInteractionLogPath(): String {
    val context = appContext
    return if (context != null) {
        File(context.filesDir, "interaction-events.jsonl").absolutePath
    } else {
        "interaction-events.jsonl"
    }
}
