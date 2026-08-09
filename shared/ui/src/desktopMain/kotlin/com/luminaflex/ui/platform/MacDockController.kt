package com.luminaflex.ui.platform

internal object MacDockController {
    private val isMacOs: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    fun setDockIconVisible(visible: Boolean) {
        if (!isMacOs) return
        runCatching {
            val appClass = Class.forName("com.apple.eawt.Application")
            val application = appClass.getMethod("getApplication").invoke(null)
            appClass.getMethod("setDockIconVisible", Boolean::class.javaPrimitiveType)
                .invoke(application, visible)
        }
    }
}
